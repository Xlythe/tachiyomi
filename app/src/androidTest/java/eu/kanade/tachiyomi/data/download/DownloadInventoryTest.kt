package eu.kanade.tachiyomi.data.download

import android.content.Context
import android.content.ContextWrapper
import androidx.core.net.toUri
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tachiyomi.core.preference.AndroidPreferenceStore
import tachiyomi.core.storage.FolderProvider
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.library.model.LibraryManga
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.storage.service.StoragePreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.UUID

class DownloadInventoryTest {
    @Test
    fun openSeriesAndLiveRemovalsDoNotWaitForTheLibraryScan() = runBlocking {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "download-inventory-${UUID.randomUUID()}"
        val fixture = File(target.cacheDir, name).apply { mkdir() }
        val context = object : ContextWrapper(target) {
            override fun getCacheDir() = fixture
        }
        val folders = object : FolderProvider {
            override fun directory() = fixture
            override fun path() = fixture.toUri().toString()
        }
        val preferences = StoragePreferences(
            folders,
            AndroidPreferenceStore(context, target.getSharedPreferences(name, Context.MODE_PRIVATE)),
        )
        val storage = StorageManager(context, preferences)
        val provider = DownloadProvider(context, storage)
        val source = StubSource(id = -4311L, lang = "en", name = "Download inventory test")
        val sources = object : SourceManager {
            override val catalogueSources = flowOf(emptyList<CatalogueSource>())
            override fun get(sourceKey: Long) = source.takeIf { it.id == sourceKey }
            override fun getOrStub(sourceKey: Long) = requireNotNull(get(sourceKey))
            override fun getOnlineSources() = emptyList<HttpSource>()
            override fun getCatalogueSources() = emptyList<CatalogueSource>()
            override fun getStubSources() = listOf(source)
        }
        val active = Manga.create().copy(id = 1, source = source.id, title = "Open series")
        val later = Manga.create().copy(id = 2, source = source.id, title = "Other series")
        val activeFolder = provider.getMangaDir(active.title, source)
        checkNotNull(activeFolder.createDirectory("Chapter 1"))
        checkNotNull(activeFolder.createFile("Chapter 2.cbz"))
        checkNotNull(activeFolder.createDirectory("Unfinished" + Downloader.TMP_DIR_SUFFIX))
        val laterFolder = provider.getMangaDir(later.title, source)
        checkNotNull(laterFolder.createDirectory("Chapter 1"))

        val backgroundStarted = CompletableDeferred<Unit>()
        val releaseBackground = CompletableDeferred<Unit>()
        val repository = object : MangaRepository by Injekt.get<MangaRepository>() {
            override suspend fun getLibraryManga(): List<LibraryManga> {
                backgroundStarted.complete(Unit)
                releaseBackground.await()
                return listOf(LibraryManga(later, 0, 1, 0, 0, 1, 1, 1))
            }
        }
        val cache = DownloadCache(
            context,
            provider,
            sources,
            storageManager = storage,
            getLibraryManga = GetLibraryManga(repository),
        )
        try {
            withTimeout(15_000) {
                assertEquals(0, cache.getDownloadCount(later))
                backgroundStarted.await()
                cache.isInitializing.first { it }
                checkNotNull(cache.prioritizeManga(active)).join()
                assertEquals(2, cache.getDownloadCount(active))
                assertEquals(0, cache.getDownloadCount(later))
                assertTrue(cache.isChapterDownloaded("Chapter 2", null, active.title, active.source, skipCache = false))

                // Simulate a provider still listing a chapter the app has already removed from its inventory.
                cache.removeChapter(Chapter.create().copy(name = "Chapter 2"), active)
                cache.addChapter("Chapter 2", laterFolder, later)
                releaseBackground.complete(Unit)
                cache.isInitializing.first { !it }
                assertEquals(2, cache.getDownloadCount(later))
                assertEquals(1, cache.getDownloadCount(active))
                assertFalse(
                    cache.isChapterDownloaded("Chapter 2", null, active.title, active.source, skipCache = false),
                )
                assertTrue(cache.isChapterDownloaded("Chapter 1", null, later.title, later.source, skipCache = false))
            }
        } finally {
            releaseBackground.complete(Unit)
        }
    }
}
