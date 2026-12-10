package eu.kanade.tachiyomi.data.library

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.SystemClock
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkQuery
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import eu.kanade.domain.chapter.interactor.SyncChaptersWithSource
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.domain.manga.model.toSManga
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import eu.kanade.tachiyomi.util.shouldContinueDownloadingUnreadChapters
import eu.kanade.tachiyomi.util.shouldDownloadNewChapters
import eu.kanade.tachiyomi.util.storage.getUriCompat
import eu.kanade.tachiyomi.util.system.createFileInCacheDir
import eu.kanade.tachiyomi.util.system.isConnectedToWifi
import eu.kanade.tachiyomi.util.system.isRunning
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import logcat.LogPriority
import tachiyomi.core.i18n.stringResource
import tachiyomi.core.preference.getAndSet
import tachiyomi.core.util.lang.withIOContext
import tachiyomi.core.util.system.logcat
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.NoChaptersException
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.model.LibraryManga
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.library.service.LibraryPreferences.Companion.DEVICE_CHARGING
import tachiyomi.domain.library.service.LibraryPreferences.Companion.DEVICE_NETWORK_NOT_METERED
import tachiyomi.domain.library.service.LibraryPreferences.Companion.DEVICE_ONLY_ON_WIFI
import tachiyomi.domain.library.service.LibraryPreferences.Companion.MANGA_HAS_UNREAD
import tachiyomi.domain.library.service.LibraryPreferences.Companion.MANGA_NON_COMPLETED
import tachiyomi.domain.library.service.LibraryPreferences.Companion.MANGA_NON_READ
import tachiyomi.domain.library.service.LibraryPreferences.Companion.MANGA_OUTSIDE_RELEASE_PERIOD
import tachiyomi.domain.manga.interactor.FetchInterval
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.model.SourceNotInstalledException
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class LibraryUpdateJob(private val context: Context, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams) {

    private val sourceManager: SourceManager = Injekt.get()
    private val downloadPreferences: DownloadPreferences = Injekt.get()
    private val libraryPreferences: LibraryPreferences = Injekt.get()
    private val downloadManager: DownloadManager = Injekt.get()
    private val coverCache: CoverCache = Injekt.get()
    private val getLibraryManga: GetLibraryManga = Injekt.get()
    private val getManga: GetManga = Injekt.get()
    private val updateManga: UpdateManga = Injekt.get()
    private val getCategories: GetCategories = Injekt.get()
    private val syncChaptersWithSource: SyncChaptersWithSource = Injekt.get()
    private val getChaptersByMangaId: GetChaptersByMangaId = Injekt.get()
    private val fetchInterval: FetchInterval = Injekt.get()
    private val recentUpdatesChecker = RecentUpdatesChecker(
        maxCheckpointAge = Duration.ofHours(maxOf(24L, libraryPreferences.autoUpdateInterval().get() * 2L)),
    )
    private val recentUpdatesCheckpointStore = RecentUpdatesCheckpointStore(
        libraryPreferences = libraryPreferences,
        json = Injekt.get<Json>(),
    )

    private val notifier = LibraryUpdateNotifier(context)

    private var mangaToUpdate: List<LibraryManga> = mutableListOf()

    override suspend fun doWork(): Result = withIOContext {
        val automatic = WORK_NAME_AUTO in tags
        val mode = if (WORK_NAME_FULL in tags) LibraryUpdateMode.FULL else LibraryUpdateMode.RECENT
        val restrictions = libraryPreferences.autoUpdateDeviceRestrictions().get()
        if (automatic && DEVICE_ONLY_ON_WIFI in restrictions && !context.isConnectedToWifi()) {
            return@withIOContext Result.retry()
        }
        if (!mode.canRun(isCharging(context)) || !updateLock.tryLock()) {
            return@withIOContext Result.retry()
        }

        val showProgress = !automatic || mode == LibraryUpdateMode.FULL
        try {
            if (showProgress) setForegroundSafely()
            val categoryId = inputData.getLong(KEY_CATEGORY, -1L)
            addMangaToQueue(categoryId, mode)
            val deadline = if (mode == LibraryUpdateMode.RECENT) {
                SystemClock.elapsedRealtime() + RECENT_BUDGET_MILLIS
            } else {
                Long.MAX_VALUE
            }
            logcat(LogPriority.INFO) { "Library update: ${mode.name}, ${mangaToUpdate.size} eligible entries" }
            libraryPreferences.lastUpdatedTimestamp().set(Instant.now().toEpochMilli())
            updateChapterList(mode, deadline, categoryId == -1L, showProgress)
            Result.success()
        } catch (_: ChargingRequiredException) {
            Result.retry()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Library update failed" }
            Result.failure()
        } finally {
            if (showProgress) notifier.cancelProgressNotification()
            updateLock.unlock()
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val notifier = LibraryUpdateNotifier(context)
        return ForegroundInfo(
            Notifications.ID_LIBRARY_PROGRESS,
            notifier.progressNotificationBuilder.build(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            },
        )
    }

    /**
     * Adds list of manga to be updated.
     *
     * @param categoryId the ID of the category to update, or -1 if no category specified.
     */
    private suspend fun addMangaToQueue(categoryId: Long, mode: LibraryUpdateMode) {
        val libraryManga = getLibraryManga.await()

        val listToUpdate = if (categoryId != -1L) {
            libraryManga.filter { it.category == categoryId }
        } else {
            val categoriesToUpdate = libraryPreferences.updateCategories().get().map { it.toLong() }
            val includedManga = if (categoriesToUpdate.isNotEmpty()) {
                libraryManga.filter { it.category in categoriesToUpdate }
            } else {
                libraryManga
            }

            val categoriesToExclude = libraryPreferences.updateCategoriesExclude().get().map { it.toLong() }
            val excludedMangaIds = if (categoriesToExclude.isNotEmpty()) {
                libraryManga.filter { it.category in categoriesToExclude }.map { it.manga.id }
            } else {
                emptyList()
            }

            includedManga
                .filterNot { it.manga.id in excludedMangaIds }
                .distinctBy { it.manga.id }
        }

        val restrictions = libraryPreferences.autoUpdateMangaRestrictions().get()
        val skippedUpdates = mutableListOf<Pair<Manga, String?>>()
        val (_, fetchWindowUpperBound) = fetchInterval.getWindow(ZonedDateTime.now())

        mangaToUpdate = listToUpdate
            .filter {
                when {
                    it.manga.updateStrategy != UpdateStrategy.ALWAYS_UPDATE -> {
                        skippedUpdates.add(
                            it.manga to context.stringResource(MR.strings.skipped_reason_not_always_update),
                        )
                        false
                    }

                    MANGA_NON_COMPLETED in restrictions && it.manga.status.toInt() == SManga.COMPLETED -> {
                        skippedUpdates.add(it.manga to context.stringResource(MR.strings.skipped_reason_completed))
                        false
                    }

                    MANGA_HAS_UNREAD in restrictions && it.unreadCount != 0L -> {
                        skippedUpdates.add(it.manga to context.stringResource(MR.strings.skipped_reason_not_caught_up))
                        false
                    }

                    MANGA_NON_READ in restrictions && it.totalChapters > 0L && !it.hasStarted -> {
                        skippedUpdates.add(it.manga to context.stringResource(MR.strings.skipped_reason_not_started))
                        false
                    }

                    mode == LibraryUpdateMode.FULL &&
                        MANGA_OUTSIDE_RELEASE_PERIOD in restrictions &&
                        it.manga.nextUpdate > fetchWindowUpperBound -> {
                        skippedUpdates.add(
                            it.manga to context.stringResource(MR.strings.skipped_reason_not_in_release_period),
                        )
                        false
                    }

                    else -> true
                }
            }
            .sortedWith(
                compareByDescending<LibraryManga> {
                    // Prefer manga updating today
                    it.manga.nextUpdate <= fetchWindowUpperBound
                }.thenByDescending {
                    // Prefer manga the user has started
                    it.lastRead > 0L
                }.thenByDescending {
                    // Prefer manga that the user has most recently read
                    it.lastRead
                }.thenByDescending {
                    // Default sorting
                    it.manga.title
                },
            )

        if (skippedUpdates.isNotEmpty()) {
            // TODO: surface skipped reasons to user?
            logcat {
                skippedUpdates
                    .groupBy { it.second }
                    .map { (reason, entries) -> "$reason: [${entries.map { it.first.title }.sorted().joinToString()}]" }
                    .joinToString()
            }
        }
    }

    /**
     * Method that updates manga in [mangaToUpdate]. It's called in a background thread, so it's safe
     * to do heavy operations or network calls here.
     * For each manga it calls [updateManga] and updates the notification showing the current
     * progress.
     *
     * @return an observable delivering the progress of each update.
     */
    private suspend fun updateChapterList(
        mode: LibraryUpdateMode,
        deadline: Long,
        wholeLibrary: Boolean,
        showProgress: Boolean,
    ) {
        val isFull = mode == LibraryUpdateMode.FULL
        val semaphore = Semaphore(if (isFull) 5 else 2)
        val progressCount = AtomicInteger(0)
        val updatingManga = CopyOnWriteArrayList<Manga>()
        val newUpdates = CopyOnWriteArrayList<Pair<Manga, Array<Chapter>>>()
        val failedUpdates = CopyOnWriteArrayList<Pair<Manga, String?>>()
        val hasDownloads = AtomicBoolean(false)
        val newUpdatesCount = libraryPreferences.newUpdatesCount()
        val fetchWindow = fetchInterval.getWindow(ZonedDateTime.now())

        if (isFull) notifier.showQueueSizeWarningNotificationIfNeeded(mangaToUpdate)

        coroutineScope {
            mangaToUpdate.groupBy { it.manga.source }.values
                // Mihon b8070cd starts the largest sources first so long queues overlap.
                .sortedByDescending { it.size }
                .map { entries ->
                    async(start = CoroutineStart.UNDISPATCHED) {
                        semaphore.withPermit {
                            ensurePowered(mode)
                            if (SystemClock.elapsedRealtime() >= deadline) return@withPermit
                            val sourceId = entries.first().manga.source
                            val source = sourceManager.get(sourceId) as? CatalogueSource
                            val libraryManga = entries.map { RecentUpdatesLibraryManga(it.manga.id, it.manga.url) }
                            val recent = if (isFull) null else scanRecent(source, sourceId, libraryManga, deadline)
                            if (!isFull && recent?.requiresFullUpdate != false) {
                                logcat(LogPriority.INFO) {
                                    "Library update deferred to charging pass for source $sourceId"
                                }
                                return@withPermit
                            }
                            val selected = if (isFull) {
                                entries
                            } else {
                                val candidateUrls = recent?.mangaUrls.orEmpty()
                                entries.filter { RecentUpdatesChecker.normalizeMangaUrl(it.manga.url) in candidateUrls }
                            }
                            val checkpoint = if (isFull && wholeLibrary && source?.supportsLatest == true) {
                                withTimeoutOrNull(FEED_BUDGET_MILLIS) {
                                    recentUpdatesChecker.baseline { source.getLatestUpdates(it) }
                                }
                            } else {
                                recent?.checkpoint
                            }
                            logcat(LogPriority.INFO) {
                                "Library update for source $sourceId: ${selected.size} of ${entries.size} entries"
                            }

                            var sourceCompleted = true
                            for (entry in selected) {
                                ensureActive()
                                ensurePowered(mode)
                                if (SystemClock.elapsedRealtime() >= deadline) {
                                    sourceCompleted = false
                                    break
                                }
                                val manga = getManga.await(entry.manga.id)?.takeIf { it.favorite } ?: continue
                                val update: suspend () -> Unit = {
                                    try {
                                        var continueDownloads = false
                                        val newChapters = updateManga(
                                            manga,
                                            fetchWindow,
                                            mode,
                                            deadline,
                                        ) { currentManga ->
                                            continueDownloads = getChaptersByMangaId
                                                .await(currentManga.id, applyScanlatorFilter = true)
                                                .shouldContinueDownloadingUnreadChapters(currentManga, downloadManager)
                                        }.sortedByDescending { it.sourceOrder }
                                        if (newChapters.isNotEmpty()) {
                                            val categoryIds = getCategories.await(manga.id).map { it.id }
                                            if (continueDownloads ||
                                                manga.shouldDownloadNewChapters(categoryIds, downloadPreferences)
                                            ) {
                                                // Queue first. Start the downloader when the library update finishes.
                                                downloadManager.downloadChapters(manga, newChapters, autoStart = false)
                                                hasDownloads.set(true)
                                            }
                                            synchronized(newUpdatesCount) {
                                                newUpdatesCount.getAndSet { it + newChapters.size }
                                            }
                                            newUpdates.add(manga to newChapters.toTypedArray())
                                        }
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: ChargingRequiredException) {
                                        throw e
                                    } catch (e: Exception) {
                                        sourceCompleted = false
                                        val errorMessage = when (e) {
                                            is NoChaptersException -> context.stringResource(
                                                MR.strings.no_chapters_error,
                                            )
                                            is SourceNotInstalledException -> context.stringResource(
                                                MR.strings.loader_not_implemented_error,
                                            )
                                            else -> e.message
                                        }
                                        failedUpdates.add(manga to errorMessage)
                                    }
                                }
                                if (showProgress && isFull) {
                                    withUpdateNotification(updatingManga, progressCount, manga, update)
                                } else {
                                    update()
                                }
                            }
                            if (wholeLibrary && sourceCompleted && checkpoint != null) {
                                recentUpdatesCheckpointStore.set(sourceId, checkpoint)
                            }
                        }
                    }
                }
                .awaitAll()
        }

        if (newUpdates.isNotEmpty()) {
            notifier.showUpdateNotifications(newUpdates)
            if (hasDownloads.get()) downloadManager.startDownloads()
        }

        if (failedUpdates.isNotEmpty()) {
            val errorFile = writeErrorFile(failedUpdates)
            notifier.showUpdateErrorNotification(failedUpdates.size, errorFile.getUriCompat(context))
        }
    }

    private suspend fun scanRecent(
        source: CatalogueSource?,
        sourceId: Long,
        libraryManga: List<RecentUpdatesLibraryManga>,
        deadline: Long,
    ): RecentUpdatesScanResult? {
        if (source?.supportsLatest != true) return null
        val budget = minOf(FEED_BUDGET_MILLIS, deadline - SystemClock.elapsedRealtime())
        return withTimeoutOrNull(budget) {
            recentUpdatesChecker.scan(recentUpdatesCheckpointStore.get(sourceId), libraryManga) { page ->
                source.getLatestUpdates(page)
            }
        }
    }

    private suspend fun updateManga(
        manga: Manga,
        fetchWindow: Pair<Long, Long>,
        mode: LibraryUpdateMode,
        deadline: Long,
        beforeAddingChapters: suspend (Manga) -> Unit,
    ): List<Chapter> {
        val source = sourceManager.getOrStub(manga.source)

        if (libraryPreferences.autoUpdateMetadata().get()) {
            val remote = fetch(mode, deadline) { source.getMangaDetails(manga.toSManga()) }
            updateManga.awaitUpdateFromSource(manga, remote, manualFetch = false, coverCache) { oldTitle, newTitle ->
                downloadManager.renameManga(source, oldTitle, newTitle)
            }
        }

        val chapters = fetch(mode, deadline) { source.getChapterList(manga.toSManga()) }

        // Re-read the entry in case the user changed or removed it while the request was running.
        val current = getManga.await(manga.id)?.takeIf { it.favorite } ?: return emptyList()
        return syncChaptersWithSource.await(chapters, current, source, false, fetchWindow) {
            beforeAddingChapters(current)
        }
    }

    private suspend fun <T : Any> fetch(mode: LibraryUpdateMode, deadline: Long, block: suspend () -> T): T {
        ensurePowered(mode)
        val requestLimit = if (mode == LibraryUpdateMode.FULL) 60_000L else 25_000L
        val remaining = deadline - SystemClock.elapsedRealtime()
        return withTimeoutOrNull(minOf(requestLimit, remaining)) { block() }
            ?: throw IOException("Library update request timed out")
    }

    private fun ensurePowered(mode: LibraryUpdateMode) {
        if (mode == LibraryUpdateMode.FULL && !isCharging(context)) throw ChargingRequiredException()
    }

    private class ChargingRequiredException : Exception()

    private suspend fun withUpdateNotification(
        updatingManga: CopyOnWriteArrayList<Manga>,
        completed: AtomicInteger,
        manga: Manga,
        block: suspend () -> Unit,
    ) = coroutineScope {
        ensureActive()

        updatingManga.add(manga)
        notifier.showProgressNotification(
            updatingManga,
            completed.get(),
            mangaToUpdate.size,
        )

        block()

        ensureActive()

        updatingManga.remove(manga)
        completed.getAndIncrement()
        notifier.showProgressNotification(
            updatingManga,
            completed.get(),
            mangaToUpdate.size,
        )
    }

    /**
     * Writes basic file of update errors to cache dir.
     */
    private fun writeErrorFile(errors: List<Pair<Manga, String?>>): File {
        try {
            if (errors.isNotEmpty()) {
                val file = context.createFileInCacheDir("tachiyomi_update_errors.txt")
                file.bufferedWriter().use { out ->
                    out.write(context.stringResource(MR.strings.library_errors_help, ERROR_LOG_HELP_URL) + "\n\n")
                    // Error file format:
                    // ! Error
                    //   # Source
                    //     - Manga
                    errors.groupBy({ it.second }, { it.first }).forEach { (error, mangas) ->
                        out.write("\n! ${error}\n")
                        mangas.groupBy { it.source }.forEach { (srcId, mangas) ->
                            val source = sourceManager.getOrStub(srcId)
                            out.write("  # $source\n")
                            mangas.forEach {
                                out.write("    - ${it.title}\n")
                            }
                        }
                    }
                }
                return file
            }
        } catch (_: Exception) {}
        return File("")
    }

    companion object {
        private const val TAG = "LibraryUpdate"
        private const val WORK_NAME_AUTO = "LibraryUpdate-auto"
        private const val WORK_NAME_MANUAL = "LibraryUpdate-manual"
        private const val WORK_NAME_FULL = "LibraryUpdate-charging"
        private const val RECENT_BUDGET_MILLIS = 90_000L
        private const val FEED_BUDGET_MILLIS = 25_000L
        private val updateLock = Mutex()

        private fun isCharging(context: Context): Boolean =
            context.getSystemService(BatteryManager::class.java)?.isCharging == true

        private const val ERROR_LOG_HELP_URL = "https://tachiyomi.org/docs/guides/troubleshooting/"

        /**
         * Key for category to update.
         */
        private const val KEY_CATEGORY = "category"

        fun cancelAllWorks(context: Context) {
            context.workManager.cancelAllWorkByTag(TAG)
        }

        fun setupTask(
            context: Context,
            prefInterval: Int? = null,
        ) {
            val preferences = Injekt.get<LibraryPreferences>()
            val interval = prefInterval ?: preferences.autoUpdateInterval().get()
            if (interval > 0) {
                val restrictions = preferences.autoUpdateDeviceRestrictions().get()
                val constraints = Constraints(
                    requiredNetworkType = if (DEVICE_NETWORK_NOT_METERED in restrictions) {
                        NetworkType.UNMETERED
                    } else { NetworkType.CONNECTED },
                    requiresCharging = DEVICE_CHARGING in restrictions,
                    requiresBatteryNotLow = true,
                )

                val request = PeriodicWorkRequestBuilder<LibraryUpdateJob>(
                    interval.toLong(),
                    TimeUnit.HOURS,
                    10,
                    TimeUnit.MINUTES,
                )
                    .addTag(TAG)
                    .addTag(WORK_NAME_AUTO)
                    .setConstraints(constraints)
                    .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.MINUTES)
                    .build()

                val workManager = context.workManager
                workManager.enqueueUniquePeriodicWork(WORK_NAME_AUTO, ExistingPeriodicWorkPolicy.UPDATE, request)
                val chargingRequest = PeriodicWorkRequestBuilder<LibraryUpdateJob>(
                    LibraryUpdateMode.chargingIntervalHours(interval),
                    TimeUnit.HOURS,
                )
                    .addTag(TAG)
                    .addTag(WORK_NAME_AUTO)
                    .addTag(WORK_NAME_FULL)
                    .setConstraints(
                        Constraints.Builder()
                            .setRequiresCharging(true)
                            .setRequiresBatteryNotLow(true)
                            .setRequiredNetworkType(constraints.requiredNetworkType)
                            .build(),
                    )
                    .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.MINUTES)
                    .build()
                workManager.enqueueUniquePeriodicWork(
                    WORK_NAME_FULL,
                    ExistingPeriodicWorkPolicy.UPDATE,
                    chargingRequest,
                )
            } else {
                context.workManager.cancelUniqueWork(WORK_NAME_AUTO)
                context.workManager.cancelUniqueWork(WORK_NAME_FULL)
            }
        }

        fun startNow(
            context: Context,
            category: Category? = null,
        ): Boolean {
            val wm = context.workManager
            if (wm.isRunning(TAG)) {
                // Already running either as a scheduled or manual job
                return false
            }

            val inputData = workDataOf(
                KEY_CATEGORY to category?.id,
            )
            val request = OneTimeWorkRequestBuilder<LibraryUpdateJob>()
                .addTag(TAG)
                .addTag(WORK_NAME_MANUAL)
                .setInputData(inputData)
                .apply {
                    if (LibraryUpdateMode.forManualRefresh(isCharging(context)) == LibraryUpdateMode.FULL) {
                        addTag(WORK_NAME_FULL)
                        setConstraints(Constraints.Builder().setRequiresCharging(true).build())
                    }
                }
                .build()
            wm.enqueueUniqueWork(WORK_NAME_MANUAL, ExistingWorkPolicy.KEEP, request)

            return true
        }

        fun stop(context: Context) {
            val wm = context.workManager
            val workQuery = WorkQuery.Builder.fromTags(listOf(TAG))
                .addStates(listOf(WorkInfo.State.RUNNING))
                .build()
            wm.getWorkInfos(workQuery).get()
                // Should only return one work but just in case
                .forEach {
                    wm.cancelWorkById(it.id)

                    // Re-enqueue cancelled scheduled work
                    if (it.tags.contains(WORK_NAME_AUTO)) {
                        setupTask(context)
                    }
                }
        }
    }
}
