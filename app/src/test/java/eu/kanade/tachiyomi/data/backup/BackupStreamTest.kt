package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupSerializer
import io.kotest.matchers.shouldBe
import kotlinx.serialization.protobuf.ProtoBuf
import okio.Buffer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException

class BackupStreamTest {
    private val parser = ProtoBuf
    private val manga = BackupManga(source = 12, url = "/manga", title = "Example")
    private val metadata = Backup(backupCategories = listOf(BackupCategory(name = "Reading", order = 0)))

    @Test
    fun `streamed backup matches legacy wire format`() {
        val buffer = Buffer()
        BackupWriter(buffer, parser).apply {
            writeEntry(manga)
            writeMetadata(metadata)
        }
        val bytes = buffer.readByteArray()
        val legacy = metadata.copy(backupManga = listOf(manga))
        bytes.toList() shouldBe encode(legacy)
        encode(parser.decodeFromByteArray(BackupSerializer, bytes)) shouldBe encode(legacy)
    }

    @Test
    fun `reads metadata preceding a legacy entry`() {
        val input = Buffer()
            .write(parser.encodeToByteArray(BackupSerializer, metadata))
            .write(parser.encodeToByteArray(BackupSerializer, Backup(backupManga = listOf(manga))))
        val reader = BackupReader(input, parser)

        reader.nextEntry() shouldBe true
        reader.readEntry() shouldBe manga
        reader.nextEntry() shouldBe false
        encode(reader.readMetadata()) shouldBe encode(metadata)
    }

    @Test
    fun `rejects a truncated entry`() {
        val input = Buffer().writeByte(0x0A).writeByte(0x10).writeByte(0x01)
        val reader = BackupReader(input, parser)
        reader.nextEntry() shouldBe true

        assertThrows<IOException> { reader.readEntry() }
    }

    private fun encode(backup: Backup): List<Byte> = parser.encodeToByteArray(BackupSerializer, backup).toList()
}
