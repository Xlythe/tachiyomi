package eu.kanade.tachiyomi.data.cache

import android.content.Context
import android.graphics.BitmapFactory
import android.text.format.Formatter
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.util.storage.DiskUtil
import eu.kanade.tachiyomi.util.storage.saveTo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import logcat.LogPriority
import okhttp3.Response
import tachiyomi.core.util.system.logcat
import tachiyomi.domain.chapter.model.Chapter
import java.io.File
import java.io.IOException
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

class ChapterCache(
    private val context: Context,
    private val json: Json,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val root = File(context.cacheDir, "chapter_cache")
    private val indexes = File(context.noBackupFilesDir, "chapter_cache")
    private val pageLists = TtlDiskCache(
        File(root, "pages"),
        File(indexes, "pages.index"),
        1.hours,
        scope,
        maxSize = 5 * MIB,
    )
    private val images = TtlDiskCache(
        File(root, "images"),
        File(indexes, "images.index"),
        1.days,
        scope,
        maxSize = 95 * MIB,
    )
    private val fingerprintFile = File(context.filesDir, "chapter_cache_extension_fingerprint")

    @Volatile
    private var namespace: String? = null

    init {
        scope.launch {
            File(context.cacheDir, "chapter_disk_cache").deleteRecursively()
            pageLists.warmUp()
            images.warmUp()
        }
    }

    suspend fun readableSize(): String = Formatter.formatFileSize(context, pageLists.totalSize() + images.totalSize())

    suspend fun getPageListFromCache(chapter: Chapter): List<Page>? {
        val key = cacheKey("${chapter.mangaId}:${chapter.url}")
        val input = pageLists.open(key) ?: return null
        return try {
            withContext(Dispatchers.IO) {
                json.decodeFromString(input.bufferedReader().use { it.readText() })
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Failed to read page list from cache" }
            pageLists.remove(key)
            null
        }
    }

    suspend fun putPageListToCache(chapter: Chapter, pages: List<Page>) {
        try {
            val bytes = json.encodeToString(pages).toByteArray()
            pageLists.put(cacheKey("${chapter.mangaId}:${chapter.url}")) { it.write(bytes) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Failed to cache page list" }
        }
    }

    suspend fun isImageInCache(imageUrl: String): Boolean = images.get(cacheKey(imageUrl)) != null

    suspend fun getImageFile(imageUrl: String): File? = images.get(cacheKey(imageUrl))

    @Throws(IOException::class)
    suspend fun putImageToCache(
        imageUrl: String,
        response: Response,
        onHeader: ((width: Int, height: Int) -> Unit)? = null,
    ): File = response.use {
        val source = response.body.source()
        images.put(cacheKey(imageUrl)) { output ->
            if (onHeader != null) {
                source.request(512)
                val headerSize = minOf(source.buffer.size, 64 * 1024L)
                if (headerSize > 0) {
                    val header = source.peek().use { it.readByteArray(headerSize) }
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(header, 0, header.size, bounds)
                    if (bounds.outWidth > 0 && bounds.outHeight > 0) onHeader(bounds.outWidth, bounds.outHeight)
                }
            }
            source.saveTo(output)
        }
    }

    suspend fun clear(): Int = pageLists.clear() + images.clear()

    /**
     * Use a fresh namespace when extensions change their page lists or image URLs.
     * The previous entries expire without affecting readers using the new extension.
     */
    @Synchronized
    fun invalidateIfExtensionFingerprintChanged(fingerprint: String): Boolean {
        val updated = DiskUtil.hashKeyForDisk(fingerprint)
        if (cacheNamespace() == updated) return false
        namespace = updated
        runCatching { fingerprintFile.writeText(fingerprint) }
            .onFailure { error -> logcat(LogPriority.WARN, error) { "Failed to store the chapter cache fingerprint" } }
        return true
    }

    private fun cacheKey(value: String): String = "${cacheNamespace()}:$value"

    private fun cacheNamespace(): String = namespace ?: synchronized(this) {
        namespace ?: DiskUtil.hashKeyForDisk(runCatching { fingerprintFile.readText() }.getOrDefault(""))
            .also { namespace = it }
    }

    private companion object {
        const val MIB = 1024L * 1024
    }
}
