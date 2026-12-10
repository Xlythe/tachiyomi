package eu.kanade.tachiyomi.data.backup.restore

import android.content.Context
import android.net.Uri
import eu.kanade.tachiyomi.data.backup.BackupDecoder
import eu.kanade.tachiyomi.data.backup.BackupNotifier
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BackupSourcePreferences
import eu.kanade.tachiyomi.data.backup.restore.restorers.CategoriesRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.PreferenceRestorer
import eu.kanade.tachiyomi.util.system.createFileInCacheDir
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.chunked
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tachiyomi.core.i18n.stringResource
import tachiyomi.i18n.MR
import java.io.File
import java.text.SimpleDateFormat
import java.util.BitSet
import java.util.Date
import java.util.Locale

class BackupRestorer(
    private val context: Context,
    private val notifier: BackupNotifier,
    private val isSync: Boolean,

    private val categoriesRestorer: CategoriesRestorer = CategoriesRestorer(),
    private val preferenceRestorer: PreferenceRestorer = PreferenceRestorer(context),
    private val mangaRestorer: MangaRestorer = MangaRestorer(),
) {

    private var restoreAmount = 0
    private var restoreProgress = 0
    private val progressLock = Mutex()
    private val errors = mutableListOf<Pair<Date, String>>()

    /**
     * Mapping of source ID to source name from backup data
     */
    private var sourceMapping: Map<Long, String> = emptyMap()

    suspend fun restore(uri: Uri, options: RestoreOptions) {
        val startTime = System.currentTimeMillis()

        restoreFromFile(uri, options)

        val time = System.currentTimeMillis() - startTime

        val logFile = writeErrorLog()

        notifier.showRestoreComplete(
            time,
            errors.size,
            logFile.parent,
            logFile.name,
            isSync,
        )
    }

    private suspend fun restoreFromFile(uri: Uri, options: RestoreOptions) {
        val decoder = BackupDecoder(context)
        val isExisting = if (options.library) mangaRestorer.getExistingMatcher() else null
        val existingIndices = BitSet()
        var index = 0
        val (entryCount, backup) = decoder.inspect(uri) { entry ->
            if (isExisting?.invoke(entry) == true) existingIndices.set(index)
            index++
        }

        // Store source mapping for error messages
        val backupMaps = backup.backupSources + backup.backupBrokenSources.map { it.toBackupSource() }
        sourceMapping = backupMaps.associate { it.sourceId to it.name }

        if (options.library) {
            restoreAmount += entryCount + 1 // +1 for categories
        }
        if (options.appSettings) {
            restoreAmount += 1
        }
        if (options.sourceSettings) {
            restoreAmount += 1
        }

        coroutineScope {
            val categories = if (options.library) {
                restoreCategories(backup.backupCategories)
            } else {
                null
            }
            if (options.appSettings) {
                restoreAppPreferences(backup.backupPreferences)
            }
            if (options.sourceSettings) {
                restoreSourcePreferences(backup.backupSourcePreferences)
            }
            if (options.library) {
                categories?.join()
                restoreManga(decoder, uri, existingIndices, backup.backupCategories)
            }

            // TODO: optionally trigger online library + tracker update
        }
    }

    private fun CoroutineScope.restoreCategories(backupCategories: List<BackupCategory>) = launch {
        ensureActive()
        categoriesRestorer.restoreCategories(backupCategories)

        reportProgress(context.stringResource(MR.strings.categories))
    }

    private fun CoroutineScope.restoreManga(
        decoder: BackupDecoder,
        uri: Uri,
        existingIndices: BitSet,
        backupCategories: List<BackupCategory>,
    ) = launch {
        flow {
            emitAll(decoder.entries(uri) { !existingIndices[it] })
            if (!existingIndices.isEmpty) emitAll(decoder.entries(uri, existingIndices::get))
        }.chunked(32).collect { entries ->
            ensureActive()
            try {
                mangaRestorer.restoreBatch(entries, backupCategories)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // If a batch is rolled back, isolate the failing entries and restore the rest.
                for (entry in entries) {
                    ensureActive()
                    try {
                        mangaRestorer.restoreManga(entry, backupCategories)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val sourceName = sourceMapping[entry.source] ?: entry.source.toString()
                        errors.add(Date() to "${entry.title} [$sourceName]: ${e.message}")
                    }
                }
            }
            reportProgress(entries.last().title, entries.size)
        }
    }

    private suspend fun reportProgress(title: String, count: Int = 1) {
        progressLock.withLock {
            restoreProgress += count
            notifier.showRestoreProgress(title, restoreProgress, restoreAmount, isSync)
        }
    }

    private fun CoroutineScope.restoreAppPreferences(preferences: List<BackupPreference>) = launch {
        ensureActive()
        preferenceRestorer.restoreAppPreferences(preferences)

        reportProgress(context.stringResource(MR.strings.app_settings))
    }

    private fun CoroutineScope.restoreSourcePreferences(preferences: List<BackupSourcePreferences>) = launch {
        ensureActive()
        preferenceRestorer.restoreSourcePreferences(preferences)

        reportProgress(context.stringResource(MR.strings.source_settings))
    }

    private fun writeErrorLog(): File {
        try {
            if (errors.isNotEmpty()) {
                val file = context.createFileInCacheDir("tachiyomi_restore.txt")
                val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault())

                file.bufferedWriter().use { out ->
                    errors.forEach { (date, message) ->
                        out.write("[${sdf.format(date)}] $message\n")
                    }
                }
                return file
            }
        } catch (e: Exception) {
            // Empty
        }
        return File("")
    }
}
