package eu.kanade.tachiyomi.ui.reader.filter

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry

/** One small, disposable layout per download. Never store page pixels or user choices here. */
internal class ReaderDownloadLayout(directory: File, uri: String, private val version: String) {
    data class Page(
        val hash: String,
        val width: Int,
        val height: Int,
        val displayWidth: Int,
        val displayHeight: Int,
        val hidden: Boolean,
        val clean: Boolean,
    )

    private val file = File(directory, digest(uri))

    fun read(): Map<String, Page> = try {
        DataInputStream(file.inputStream().buffered()).use { input ->
            require(input.readUTF() == version)
            val count = input.readInt()
            require(count in 1..10000)
            buildMap<String, Page> {
                repeat(count) {
                    val key = input.readUTF()
                    val page = Page(
                        input.readUTF(), input.readInt(), input.readInt(), input.readInt(), input.readInt(),
                        input.readBoolean(), input.readBoolean(),
                    )
                    require(key.length == 64 && page.hash.length == 64)
                    require(page.width > 0 && page.height > 0 && page.displayWidth > 0 && page.displayHeight > 0)
                    put(key, page)
                }
                require(size == count && input.read() == -1)
            }
        }
    } catch (_: Exception) {
        emptyMap()
    }

    fun write(pages: Map<String, Page>) {
        require(pages.size in 1..10000)
        val parent = requireNotNull(file.parentFile)
        parent.mkdirs()
        val temp = File.createTempFile("layout", ".tmp", parent)
        try {
            DataOutputStream(temp.outputStream().buffered()).use { output ->
                output.writeUTF(version)
                output.writeInt(pages.size)
                for ((key, page) in pages) {
                    output.writeUTF(key)
                    output.writeUTF(page.hash)
                    output.writeInt(page.width)
                    output.writeInt(page.height)
                    output.writeInt(page.displayWidth)
                    output.writeInt(page.displayHeight)
                    output.writeBoolean(page.hidden)
                    output.writeBoolean(page.clean)
                }
            }
            check(temp.renameTo(file))
        } finally {
            temp.delete()
        }
    }

    companion object {
        fun archiveKey(entry: ZipEntry) = digest("${entry.size}:${entry.crc}:${entry.name}")

        fun directoryKey(name: String, length: Long, modified: Long): String? =
            if (length > 0 && modified > 0) digest("$length:$modified:$name") else null

        private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray()).toHexString()
    }
}
