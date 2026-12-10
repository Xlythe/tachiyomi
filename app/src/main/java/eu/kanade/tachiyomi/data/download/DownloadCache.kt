package eu.kanade.tachiyomi.data.download

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.AtomicFile
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.ui.reader.filter.ReaderDownloadIndexPage
import eu.kanade.tachiyomi.ui.reader.filter.ReaderDownloadIndexPrechecks
import eu.kanade.tachiyomi.ui.reader.filter.ReaderDownloadPrechecks
import eu.kanade.tachiyomi.ui.reader.filter.ReaderDownloadTraversal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.protobuf.ProtoBuf
import logcat.LogPriority
import tachiyomi.core.util.system.logcat
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.Locale
import java.util.NavigableSet
import java.util.TreeSet
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** In-memory download metadata, refreshed from storage without blocking its readers. */
class DownloadCache(
    private val context: Context,
    private val provider: DownloadProvider = Injekt.get(),
    private val sourceManager: SourceManager = Injekt.get(),
    private val extensionManager: ExtensionManager = Injekt.get(),
    private val storageManager: StorageManager = Injekt.get(),
    private val getLibraryManga: GetLibraryManga = Injekt.get(),
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val scanDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val foregroundDispatcher = Dispatchers.IO.limitedParallelism(2)

    private val gate = Any()

    @Volatile
    private var inventory = RootDirectory(storageManager.getDownloadsDirectory())

    private var generation = 0L

    @Volatile
    private var nextRenewal = 0L
    private var complete = false

    @Volatile
    private var renewal: Renewal? = null
    private val checked = mutableSetOf<Series>()
    private val foregroundChecks = mutableMapOf<Series, ForegroundCheck>()

    private val renewInterval = 1.hours.inWholeMilliseconds
    private val _changes = MutableSharedFlow<Unit>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST).apply {
        tryEmit(Unit)
    }
    val changes = _changes.asSharedFlow()

    private val _isInitializing = MutableStateFlow(false)
    val isInitializing = _isInitializing
        .debounce(1000L)
        .stateIn(scope, SharingStarted.WhileSubscribed(), false)

    private val diskCache = AtomicFile(File(context.cacheDir, "dl_index_cache_v3"))
    private val diskWrites = Channel<Unit>(Channel.CONFLATED)
    private val diskLoaded = scope.launch {
        try {
            val saved = diskCache.openRead().use { ProtoBuf.decodeFromByteArray<RootDirectory>(it.readBytes()) }
            synchronized(gate) {
                if (generation == 0L && inventory.dir?.uri == saved.dir?.uri) {
                    inventory = saved
                    _changes.tryEmit(Unit)
                }
            }
        } catch (_: java.io.FileNotFoundException) {
            // No persisted inventory yet.
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to read the download inventory" }
        }
    }

    init {
        storageManager.changes.onEach { invalidateCache() }.launchIn(scope)
        diskWrites.receiveAsFlow().debounce(1000L).onEach {
            val snapshot = synchronized(gate) { inventory.takeIf { complete } } ?: return@onEach
            try {
                val bytes = ProtoBuf.encodeToByteArray(snapshot)
                val output = diskCache.startWrite()
                try {
                    output.write(bytes)
                    diskCache.finishWrite(output)
                } catch (e: Exception) {
                    diskCache.failWrite(output)
                    throw e
                }
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Failed to save the download inventory" }
            }
        }.launchIn(scope)
    }

    fun isChapterDownloaded(
        chapterName: String,
        chapterScanlator: String?,
        mangaTitle: String,
        sourceId: Long,
        skipCache: Boolean,
    ): Boolean {
        if (skipCache) {
            val source = sourceManager.getOrStub(sourceId)
            return provider.findChapterDir(chapterName, chapterScanlator, mangaTitle, source) != null
        }
        renewCache()
        val directory = inventory.manga(Series(sourceId, provider.getMangaDirName(mangaTitle))) ?: return false
        return provider.getValidChapterDirNames(chapterName, chapterScanlator).any { it in directory.chapterDirs }
    }

    fun getTotalDownloadCount(): Int {
        renewCache()
        return inventory.sourceDirs.values.sumOf { source -> source.mangaDirs.values.sumOf { it.chapterDirs.size } }
    }

    fun getDownloadCount(manga: Manga): Int {
        renewCache()
        return inventory.manga(series(manga))?.chapterDirs?.size ?: 0
    }

    fun getDownloadCounts(manga: Iterable<Manga>): Map<Long, Int> {
        renewCache()
        val snapshot = inventory
        return manga.associate { it.id to (snapshot.manga(series(it))?.chapterDirs?.size ?: 0) }
    }

    /** The open series gets its own storage check even while another series is being scanned. */
    fun prioritizeManga(manga: Manga): Job? {
        renewCache()
        val key = series(manga)
        return synchronized(gate) {
            if (key in checked || (complete && renewal == null)) return@synchronized null
            foregroundChecks[key]?.let { return@synchronized it.job }
            val expectedGeneration = generation
            val check = ForegroundCheck()
            val job = scope.launch(foregroundDispatcher, start = CoroutineStart.LAZY) {
                try {
                    diskLoaded.join()
                    repeat(2) {
                        val (snapshot, version) = synchronized(gate) { inventory to check.revision }
                        val result = inspectSeries(snapshot, key) ?: return@launch
                        synchronized(gate) {
                            if (generation != expectedGeneration) return@launch
                            if (check.revision == version) {
                                val run = renewal
                                if (run != null && (key in run.overrides || key.source in run.removedSources)) {
                                    return@launch
                                }
                                val edits = run?.chapterEdits?.get(key).orEmpty()
                                val recorded = inventory.manga(key)?.takeIf { true in edits.values }
                                val directory = (result.manga ?: recorded)?.withEdits(edits)
                                inventory = inventory.withSeries(key, result.source, directory)
                                run?.overrides?.add(key)
                                checked += key
                                _changes.tryEmit(Unit)
                                return@launch
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logcat(LogPriority.WARN, e) { "Failed to check downloads for the opened series" }
                }
            }
            check.job = job
            foregroundChecks[key] = check
            job.invokeOnCompletion {
                synchronized(gate) {
                    if (foregroundChecks[key] === check) foregroundChecks.remove(key)
                }
            }
            job.start()
            job
        }
    }

    suspend fun addChapter(chapterDirName: String, mangaUniFile: UniFile, manga: Manga) {
        diskLoaded.join()
        val key = series(manga)
        val containingSource = mangaUniFile.parentFile
        val downloadRoot = containingSource?.parentFile
        synchronized(gate) {
            if (downloadRoot != null && downloadRoot.uri != inventory.dir?.uri) return
            val source = inventory.sourceDirs[key.source]?.dir ?: containingSource ?: return
            val names = inventory.manga(key)?.chapterDirs.orEmpty() + chapterDirName
            renewal?.chapterEdits?.getOrPut(key) { mutableMapOf() }?.set(chapterDirName, true)
            writeSeries(key, source, MangaDirectory(mangaUniFile, names))
        }
    }

    suspend fun removeChapter(chapter: Chapter, manga: Manga) = removeChapters(listOf(chapter), manga)

    suspend fun removeChapters(chapters: List<Chapter>, manga: Manga) {
        diskLoaded.join()
        val key = series(manga)
        val names = chapters.flatMap { provider.getValidChapterDirNames(it.name, it.scanlator) }.toSet()
        synchronized(gate) {
            val directory = inventory.manga(key)
            renewal?.chapterEdits?.getOrPut(key) { mutableMapOf() }?.let { edits ->
                names.forEach { edits[it] = false }
            }
            writeSeries(key, null, directory?.copy(chapterDirs = directory.chapterDirs - names))
        }
    }

    suspend fun removeManga(manga: Manga) {
        diskLoaded.join()
        synchronized(gate) {
            val key = series(manga)
            renewal?.overrides?.add(key)
            writeSeries(key, null, null)
        }
    }

    suspend fun removeSource(source: Source) {
        diskLoaded.join()
        synchronized(gate) {
            foregroundChecks.forEach { (key, check) -> if (key.source == source.id) check.revision++ }
            checked.removeAll { it.source == source.id }
            renewal?.removedSources?.add(source.id)
            inventory = inventory.copy(sourceDirs = inventory.sourceDirs - source.id)
            notifyChanges()
        }
    }

    private fun writeSeries(key: Series, source: UniFile?, manga: MangaDirectory?) {
        foregroundChecks[key]?.let { it.revision++ }
        inventory = inventory.withSeries(key, source, manga)
        notifyChanges()
    }

    fun invalidateCache() {
        scope.launch {
            val directory = storageManager.getDownloadsDirectory()
            synchronized(gate) {
                generation++
                if (inventory.dir?.uri != directory?.uri) inventory = RootDirectory(directory)
                renewal?.job?.cancel()
                renewal = null
                foregroundChecks.values.toList().forEach { it.job.cancel() }
                foregroundChecks.clear()
                checked.clear()
                complete = false
                nextRenewal = 0L
                ReaderDownloadIndexPrechecks.indexUnavailable()
                _changes.tryEmit(Unit)
            }
            renewCache()
        }
    }

    private fun renewCache() {
        if (renewal != null || SystemClock.elapsedRealtime() < nextRenewal) return
        synchronized(gate) {
            if (renewal != null || SystemClock.elapsedRealtime() < nextRenewal) return
            val run = Renewal()
            renewal = run
            checked.clear()
            val job = scope.launch(scanDispatcher, start = CoroutineStart.LAZY) {
                var succeeded = false
                try {
                    diskLoaded.join()
                    synchronized(gate) {
                        if (renewal !== run) return@launch
                        ReaderDownloadIndexPrechecks.indexUnavailable()
                    }
                    succeeded = scanInventory(run)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logcat(LogPriority.ERROR, e) { "Failed to refresh downloads" }
                } finally {
                    synchronized(gate) {
                        if (renewal === run) {
                            renewal = null
                            complete = succeeded
                            nextRenewal = SystemClock.elapsedRealtime() +
                                if (succeeded) renewInterval else 15.seconds.inWholeMilliseconds
                            _isInitializing.value = false
                            notifyChanges()
                        }
                    }
                }
            }
            run.job = job
            _isInitializing.value = true
            job.start()
        }
    }

    private suspend fun scanInventory(run: Renewal): Boolean {
        if (!extensionManager.isInitialized) {
            withTimeoutOrNull(30.seconds) {
                while (!extensionManager.isInitialized) delay(250)
            }
        }
        val sourcesReady = extensionManager.isInitialized
        val sources = (sourceManager.getOnlineSources() + sourceManager.getStubSources()).groupBy(
            keySelector = { provider.getSourceDirName(it).lowercase(Locale.ROOT) },
            valueTransform = { it.id },
        )
        val root = inventory.dir ?: return false
        val sourceEntries = root.downloadEntries(context) ?: return false
        val directories = mutableListOf<SeriesDirectory>()
        val foundSources = mutableMapOf<Long, SourceDirectory>()
        val foundManga = mutableMapOf<Long, MutableMap<String, MangaDirectory>>()
        var readable = true
        for (entry in sourceEntries) {
            coroutineContext.ensureActive()
            if (!entry.isDirectory) continue
            val sourceIds = sources[entry.name.lowercase(Locale.ROOT)] ?: continue
            val sourceDir = UniFile.fromUri(context, entry.uri)
            val children = sourceDir?.downloadEntries(context)
            if (sourceDir == null || children == null) {
                readable = false
                continue
            }
            for (id in sourceIds) {
                foundSources[id] = SourceDirectory(sourceDir)
                foundManga[id] = mutableMapOf()
            }
            for (child in children) {
                if (child.isDirectory) directories += SeriesDirectory(sourceIds, sourceDir, child)
            }
        }

        val ranks = if (directories.size > 1) recentSeries() else emptyMap()
        val ordered = directories.sortedByDescending { directory ->
            directory.sourceIds.maxOf { ranks[Series(it, directory.entry.name)] ?: 0L }
        }
        var nextUiUpdate = 0L
        for ((index, directory) in ordered.withIndex()) {
            coroutineContext.ensureActive()
            val entry = directory.entry
            val manga = UniFile.fromUri(context, entry.uri)?.let { readSeries(it, schedulePrechecks = true) }
            if (manga == null) {
                readable = false
                continue
            }
            for (id in directory.sourceIds) foundManga.getValue(id)[entry.name] = manga

            // Recent series are seen immediately. Publish the remaining inventory in one update.
            if (index < 32) {
                synchronized(gate) {
                    if (renewal !== run) return false
                    for (id in directory.sourceIds) {
                        val key = Series(id, entry.name)
                        if (key in run.overrides || id in run.removedSources) continue
                        val edits = run.chapterEdits[key].orEmpty()
                        inventory = inventory.withSeries(key, directory.sourceDir, manga.withEdits(edits))
                        checked += key
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (now >= nextUiUpdate || index == 31) {
                        nextUiUpdate = now + 200L
                        _changes.tryEmit(Unit)
                    }
                }
            }
        }

        val scanned = foundSources.mapValues { (id, source) -> source.copy(mangaDirs = foundManga.getValue(id)) }
        val succeeded = sourcesReady && readable
        synchronized(gate) {
            if (renewal !== run) return false
            val current = inventory
            var merged = if (succeeded) {
                RootDirectory(root, scanned)
            } else {
                val partial = scanned.mapValues { (id, source) ->
                    source.copy(mangaDirs = current.sourceDirs[id]?.mangaDirs.orEmpty() + source.mangaDirs)
                }
                current.copy(sourceDirs = current.sourceDirs + partial)
            }
            for (id in run.removedSources) {
                merged = merged.copy(sourceDirs = merged.sourceDirs - id)
                current.sourceDirs[id]?.let { merged = merged.copy(sourceDirs = merged.sourceDirs + (id to it)) }
            }
            for (key in run.overrides) {
                merged = merged.withSeries(key, current.sourceDirs[key.source]?.dir, current.manga(key))
            }
            for ((key, edits) in run.chapterEdits) {
                if (key in run.overrides || key.source in run.removedSources) continue
                val manga = merged.manga(key) ?: current.manga(key) ?: continue
                merged = merged.withSeries(key, current.sourceDirs[key.source]?.dir, manga.withEdits(edits))
            }
            inventory = merged
            if (succeeded) ReaderDownloadIndexPrechecks.installIndex(root.uri.toString(), ::precheckIndexPage)
        }
        return succeeded
    }

    private suspend fun recentSeries(): Map<Series, Long> {
        return try {
            getLibraryManga.await().associate {
                val lastUpdate = it.latestUpload.takeIf { date -> date > 0 } ?: it.chapterFetchedAt
                series(it.manga) to maxOf(it.lastRead, lastUpdate)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Could not prioritize recent downloads" }
            emptyMap()
        }
    }

    private fun inspectSeries(snapshot: RootDirectory, key: Series): SeriesCheck? {
        val sourceDir = snapshot.sourceDirs[key.source]?.dir ?: run {
            val root = snapshot.dir ?: return null
            val source = sourceManager.getOrStub(key.source)
            val sourceName = provider.getSourceDirName(source)
            val children = root.downloadEntries(context) ?: return null
            children.firstOrNull { it.isDirectory && it.name.equals(sourceName, ignoreCase = true) }
                ?.let { UniFile.fromUri(context, it.uri) } ?: return SeriesCheck(null, null)
        }
        val children = sourceDir.downloadEntries(context) ?: return null
        val entry = children.firstOrNull { it.isDirectory && it.name == key.name }
            ?: return SeriesCheck(sourceDir, null)
        val folder = UniFile.fromUri(context, entry.uri) ?: return null
        return SeriesCheck(sourceDir, readSeries(folder) ?: return null)
    }

    private fun readSeries(folder: UniFile, schedulePrechecks: Boolean = false): MangaDirectory? {
        val entries = folder.downloadEntries(context) ?: return null
        val chapters = entries.mapNotNullTo(mutableSetOf()) { entry ->
            when {
                entry.name.endsWith(Downloader.TMP_DIR_SUFFIX) -> null
                entry.isDirectory -> {
                    if (schedulePrechecks) ReaderDownloadPrechecks.rememberExisting(entry.uri, true)
                    entry.name
                }
                entry.isFile && entry.name.substringAfterLast('.') == "cbz" -> {
                    if (schedulePrechecks) ReaderDownloadPrechecks.rememberExisting(entry.uri, false)
                    entry.name.substringBeforeLast('.')
                }
                else -> null
            }
        }
        return MangaDirectory(folder, chapters)
    }

    /** Stable hierarchical cursor. The snapshot can be traversed while a new one is built. */
    private suspend fun precheckIndexPage(
        after: ReaderDownloadTraversal.Key?,
        limit: Int,
    ): List<ReaderDownloadTraversal.Chapter> {
        val snapshot = inventory
        return ReaderDownloadIndexPage.page(
            snapshot.sourceDirs.keys,
            mangas = { snapshot.sourceDirs.getValue(it).mangaDirs.keys },
            uri = { source, manga ->
                snapshot.sourceDirs.getValue(source).mangaDirs.getValue(manga).dir?.uri?.toString()
            },
            chapters = { source, manga ->
                snapshot.sourceDirs.getValue(source).mangaDirs.getValue(manga).orderedChapters
            },
            after,
            limit,
        )
    }

    private fun series(manga: Manga) = Series(manga.source, provider.getMangaDirName(manga.title))

    private fun notifyChanges() {
        _changes.tryEmit(Unit)
        if (complete) diskWrites.trySend(Unit)
    }

    private data class Series(val source: Long, val name: String)
    private data class SeriesDirectory(
        val sourceIds: List<Long>,
        val sourceDir: UniFile,
        val entry: DownloadDirectoryEntry,
    )
    private data class SeriesCheck(val source: UniFile?, val manga: MangaDirectory?)

    private class ForegroundCheck {
        lateinit var job: Job
        var revision = 0L
    }

    private class Renewal {
        var job: Job? = null
        val overrides = mutableSetOf<Series>()
        val removedSources = mutableSetOf<Long>()
        val chapterEdits = mutableMapOf<Series, MutableMap<String, Boolean>>()
    }

    @Serializable
    private data class RootDirectory(
        @Serializable(with = UniFileAsStringSerializer::class)
        val dir: UniFile?,
        val sourceDirs: Map<Long, SourceDirectory> = emptyMap(),
    ) {
        fun manga(key: Series) = sourceDirs[key.source]?.mangaDirs?.get(key.name)

        fun withSeries(key: Series, dir: UniFile?, manga: MangaDirectory?): RootDirectory {
            val source = sourceDirs[key.source] ?: if (manga == null) return this else SourceDirectory(dir)
            val mangas = if (manga != null) source.mangaDirs + (key.name to manga) else source.mangaDirs - key.name
            return copy(sourceDirs = sourceDirs + (key.source to source.copy(mangaDirs = mangas)))
        }
    }

    @Serializable
    private data class SourceDirectory(
        @Serializable(with = UniFileAsStringSerializer::class)
        val dir: UniFile?,
        val mangaDirs: Map<String, MangaDirectory> = emptyMap(),
    )

    @Serializable
    private data class MangaDirectory(
        @Serializable(with = UniFileAsStringSerializer::class)
        val dir: UniFile?,
        val chapterDirs: Set<String> = emptySet(),
    ) {
        val orderedChapters: NavigableSet<String> by lazy { TreeSet(chapterDirs) }

        fun withEdits(edits: Map<String, Boolean>): MangaDirectory {
            if (edits.isEmpty()) return this
            val names = chapterDirs.toMutableSet()
            edits.forEach { (name, added) -> if (added) names.add(name) else names.remove(name) }
            return copy(chapterDirs = names)
        }
    }
}

private object UniFileAsStringSerializer : KSerializer<UniFile?> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("UniFile", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: UniFile?) {
        if (value == null) encoder.encodeNull() else encoder.encodeString(value.uri.toString())
    }

    override fun deserialize(decoder: Decoder): UniFile? {
        return if (decoder.decodeNotNullMark()) {
            UniFile.fromUri(Injekt.get<Application>(), Uri.parse(decoder.decodeString()))
        } else {
            decoder.decodeNull()
        }
    }
}
