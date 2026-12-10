package eu.kanade.tachiyomi.ui.reader.filter

import android.graphics.BitmapFactory
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.zip.ZipFile

class ReaderBundledSpamTest {
    @Test
    fun reviewedOriginalsRenderTheRecordedRemoval() {
        val path = InstrumentationRegistry.getArguments().getString("reviewedSpamArchive")
        assumeTrue("Requires an export of the reviewed originals", path != null)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bundled = ReaderBundledSpam(context.assets)
        val records = context.assets.open("reviewed-reader-spam.json").bufferedReader().use { JSONArray(it.readText()) }
        ZipFile(requireNotNull(path)).use { archive ->
            for (index in 0 until records.length()) {
                val record = records.getJSONObject(index)
                val hash = record.getString("sha256")
                val original = archive.getInputStream(archive.getEntry("$hash.original")).use { it.readBytes() }
                assertEquals(hash, ReaderCheckedStore.digest(original))
                assertNull(bundled[ReaderCheckedStore.digest(original + byteArrayOf(0))])

                val decision = requireNotNull(bundled[hash]).decision(original)
                val bytes = requireNotNull(decision.rendered)
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                val height = when {
                    record.getBoolean("hide") -> 1
                    record.has("watermark") -> record.getInt("height")
                    else -> record.getInt("height") - record.getInt("removeBottom") + record.getInt("removeTop")
                }
                assertEquals(hash, record.getBoolean("hide"), decision.hidden)
                assertEquals(hash, height, bounds.outHeight)
            }
        }
    }
}
