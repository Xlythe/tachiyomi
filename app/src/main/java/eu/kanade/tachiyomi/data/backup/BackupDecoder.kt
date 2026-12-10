package eu.kanade.tachiyomi.data.backup

import android.content.Context
import android.net.Uri
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.protobuf.ProtoBuf
import okio.buffer
import okio.gzip
import okio.source
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException

class BackupDecoder(
    private val context: Context,
    private val parser: ProtoBuf = Injekt.get(),
) {

    fun inspect(uri: Uri, onEntry: (BackupManga) -> Unit = {}): Metadata = read(uri) { reader ->
        var count = 0
        while (reader.nextEntry()) {
            onEntry(reader.readEntry())
            count++
        }
        Metadata(count, reader.readMetadata())
    }

    fun entries(uri: Uri, include: (Int) -> Boolean = { true }): Flow<BackupManga> = flow {
        read(uri) { reader ->
            var index = 0
            while (reader.nextEntry()) {
                if (include(index++)) emit(reader.readEntry()) else reader.skipEntry()
            }
        }
    }

    private inline fun <T> read(uri: Uri, block: (BackupReader) -> T): T {
        val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Unable to open backup")
        return input.use { inputStream ->
            val source = inputStream.source().buffer()
            val type = source.peek().readShort().toInt()
            val backupSource = if (type == 0x1f8b) source.gzip().buffer() else source
            backupSource.use { block(BackupReader(it, parser)) }
        }
    }

    data class Metadata(val entryCount: Int, val backup: Backup)
}
