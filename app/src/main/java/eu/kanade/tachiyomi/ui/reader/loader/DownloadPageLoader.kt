package eu.kanade.tachiyomi.ui.reader.loader

import android.app.Application
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.filter.ReaderDownloadLayout
import eu.kanade.tachiyomi.ui.reader.filter.ReaderDownloadPrechecks
import eu.kanade.tachiyomi.ui.reader.filter.ReaderImageRules
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import tachiyomi.core.storage.UniFileTempFileManager
import uy.kohesive.injekt.injectLazy

/**
 * Loader used to load a chapter from the downloaded chapters.
 */
internal class DownloadPageLoader(
    private val chapterPath: UniFile,
    private val downloadManager: DownloadManager,
    private val tempFileManager: UniFileTempFileManager,
) : PageLoader() {

    private val context: Application by injectLazy()

    private var zipPageLoader: ZipPageLoader? = null

    override var isLocal: Boolean = true

    private val keys = mutableListOf<String?>()
    var prepared: List<ReaderDownloadLayout.Page>? = null
        private set
    var preparedRevision = -1L
        private set

    override suspend fun getPages(): List<ReaderPage> {
        keys.clear()
        val archive = chapterPath.isFile
        val pages = if (archive) getPagesFromArchive(chapterPath) else getPagesFromDirectory()
        pages.forEach { it.downloaded = true }
        preparedRevision = ReaderImageRules.revision.value
        val layout = ReaderDownloadPrechecks.layout(chapterPath.uri.toString(), ReaderImageRules.precheckVersion())
        val cached = layout.read()
        prepared = keys.mapNotNull { cached[it] }.takeIf { it.size == pages.size }
        if (prepared == null && keys.none { it == null }) {
            ReaderDownloadPrechecks.requestMissingLayout(chapterPath.uri, !archive)
        }
        return pages
    }

    override fun recycle() {
        super.recycle()
        zipPageLoader?.recycle()
    }

    private suspend fun getPagesFromArchive(file: UniFile): List<ReaderPage> {
        val loader = ZipPageLoader(tempFileManager.createTempFile(file)) { keys += it }
        zipPageLoader = loader
        return loader.getPages()
    }

    private fun getPagesFromDirectory(): List<ReaderPage> {
        val pages = downloadManager.buildPageList(chapterPath)
        return pages.mapIndexed { index, file ->
            keys += ReaderDownloadLayout.directoryKey(file.name, file.length, file.modified)
            ReaderPage(index) {
                requireNotNull(context.contentResolver.openInputStream(file.uri))
            }.apply {
                status = Page.State.READY
            }
        }
    }

    override suspend fun loadPage(page: ReaderPage) {
        zipPageLoader?.loadPage(page)
    }
}
