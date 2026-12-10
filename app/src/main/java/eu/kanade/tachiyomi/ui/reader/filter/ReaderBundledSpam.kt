package eu.kanade.tachiyomi.ui.reader.filter

import android.content.res.AssetManager
import android.graphics.Rect
import android.util.Base64
import org.json.JSONArray

/** Reviewed rules for the exact reader input, including any transformation already made by the source. */
internal class ReaderBundledSpam(assets: AssetManager) {
    val version: String
    private val rules: Map<String, Rule>

    init {
        val raw = assets.open("reviewed-reader-spam.json").use { it.readBytes() }
        version = ReaderCheckedStore.digest(raw)
        val entries = JSONArray(raw.toString(Charsets.UTF_8))
        rules = (0 until entries.length()).associate { index ->
            val rule = entries.getJSONObject(index)
            val watermark = rule.optJSONArray("watermark")?.let {
                Rect(it.getInt(0), it.getInt(1), it.getInt(2), it.getInt(3))
            }
            rule.getString("sha256") to Rule(
                rule.getInt("removeTop"),
                rule.getInt("removeBottom"),
                rule.getBoolean("hide"),
                watermark,
                rule.watermarkOutline(),
            )
        }
    }

    operator fun get(digest: String): Rule? = rules[digest]

    data class Rule(
        val top: Int,
        val bottom: Int,
        val hide: Boolean,
        val watermark: Rect?,
        val outline: List<ImagePoint>?,
    ) {
        fun decision(bytes: ByteArray): ReaderCheckedStore.Decision {
            if (hide) return ReaderCheckedStore.Decision(true, hiddenPage)
            val rendered = ReaderImageMask(bytes).use { image ->
                watermark?.let { image.renderWatermark(it, outline = outline) } ?: image.render(top, bottom)
            }
            return ReaderCheckedStore.Decision(rendered = rendered)
        }
    }

    companion object {
        val hiddenPage: ByteArray = Base64.decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNgYAAAAAMAASsJTYQAAAAASUVORK5CYII=",
            Base64.DEFAULT,
        )
    }
}
