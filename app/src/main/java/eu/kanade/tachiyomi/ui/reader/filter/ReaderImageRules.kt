package eu.kanade.tachiyomi.ui.reader.filter

import android.content.Context
import android.content.res.AssetManager
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Build
import android.util.AtomicFile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.math.abs
import kotlin.math.roundToInt

internal fun JSONObject.watermarkOutline(): List<ImagePoint>? {
    if (!has("watermarkOutline")) return null
    val coordinates = getJSONArray("watermarkOutline")
    require(coordinates.length() in 6..512 && coordinates.length() % 2 == 0)
    return List(coordinates.length() / 2) { i ->
        ImagePoint(coordinates.getDouble(2 * i), coordinates.getDouble(2 * i + 1))
    }
}

/** User-authored rules are independent of sources and never overwrite chapter/download files. */
object ReaderImageRules {
    val revision = MutableStateFlow(0L)
    val automaticRevision = MutableStateFlow(0L)
    private fun automaticGeneration() = "${revision.value}:"
    private val automatic = ReaderAutomaticMatcher(
        isCurrent = { it.startsWith(automaticGeneration()) },
        onChanged = { automaticRevision.value++ },
        evaluate = { bytes ->
            val snapshot = checkedSnapshot()
            val outcome = evaluateChecked(bytes, snapshot)
            if (outcome is ReaderCheckedStore.Outcome.Complete) {
                if (snapshot.revision == revision.value) {
                    checkedStore.write(ReaderCheckedStore.Key(hash(bytes), snapshot.corpus, matcherVersion), outcome)
                }
                ReaderAutomaticMatcher.Result(outcome.decision.rendered, outcome.decision.hidden)
            } else {
                ReaderAutomaticMatcher.Result(complete = false)
            }
        },
    )

    private lateinit var directory: File
    private lateinit var checkedStore: ReaderCheckedStore
    private lateinit var assets: AssetManager
    private val bundled by lazy { ReaderBundledSpam(assets) }

    // A lazy template-evidence tier complements the completed-image cache; never eagerly prepare
    // samples on startup/import/save, and never wait for this disk writer on the display path.
    private lateinit var fingerprints: ReaderRuleFingerprintCache
    private data class WholePixels(val probe: Int, val probeHash: String, val pixelsHash: String)
    private val wholePixelEvidenceCache = LinkedHashMap<String, WholePixels>(128, 0.75f, true)
    internal val matcherVersion = "legacy48-strip64-v8-credit-outlines|${Build.FINGERPRINT}"
    private data class CheckedSnapshot(
        val revision: Long,
        val rules: List<JSONObject>,
        val proofs: Map<String, String>,
        val corpus: String,
    ) {
        val smallHides = rules.filter { it.optBoolean("hide") && it.has("smallPixelDigest") }
            .groupBy({ it.getInt("width") to it.getInt("height") }, { it.getString("smallPixelDigest") })
        val fingerprintKeys by lazy { rules.filterNot { it.has("watermark") }.map(fingerprints::key).toSet() }
    }
    private var checkedSnapshotCache: CheckedSnapshot? = null

    @Synchronized
    private fun checkedSnapshot(): CheckedSnapshot {
        checkedSnapshotCache?.takeIf { it.revision == revision.value }?.let { return it }
        val list = rules().values.map { JSONObject(it.toString()) }
        val proofs = list.associate { rule ->
            val effect = JSONObject()
            for (field in listOf(
                "sha256", "width", "height", "removeTop", "removeBottom", "hide",
                "maskPixelSha256", "maskProbeSha256", "maskProbeOffset", "maskAlgorithm", "maskAnchor",
                "watermark", "watermarkMethod", "watermarkOutline",
            )) {
                if (rule.has(field)) effect.put(field, rule.get(field))
            }
            rule.getString("sha256") to hash(effect.toString().toByteArray())
        } + (bundled.version to bundled.version)
        val corpus = hash(proofs.toSortedMap().entries.joinToString("\n") { "${it.key}:${it.value}" }.toByteArray())
        return CheckedSnapshot(revision.value, list, proofs, corpus).also { checkedSnapshotCache = it }
    }

    // Content providers can serve ADB calls before Application.onCreate installs Injekt.
    @Synchronized
    fun initialize(context: Context) {
        val target = File(context.filesDir, "reader-image-rules")
        if (::directory.isInitialized && directory == target) return
        directory = target.apply { mkdirs() }
        assets = context.assets
        checkedStore = ReaderCheckedStore(File(context.filesDir, "reader-checked-v1"))
        fingerprints =
            ReaderRuleFingerprintCache(File(context.filesDir, "reader-rule-fingerprints-lazy-v1"), 16L * 1024 * 1024)
        ReaderDownloadPrechecks.initialize(context.applicationContext)
        ReaderSpamReports.initialize(context.applicationContext)
    }
    private val index get() = AtomicFile(File(directory, "rules.json"))
    private var loaded: MutableMap<String, JSONObject>? = null
    private val signatures = LinkedHashMap<String, ReaderImageSignature>(128, 0.75f, true)

    @Synchronized
    private fun rules(): MutableMap<String, JSONObject> {
        loaded?.let { return it }
        val entries = if (index.baseFile.exists() || File(directory, "rules.json.bak").exists()) {
            JSONArray(index.openRead().use { it.reader().readText() })
        } else {
            JSONArray()
        }
        return mutableMapOf<String, JSONObject>().also { result ->
            for (i in 0 until entries.length()) {
                val rule = entries.getJSONObject(i)
                result[rule.getString("sha256")] = rule
            }
            loaded = result
        }
    }

    fun hash(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        return buildString(64) {
            for (byte in MessageDigest.getInstance("SHA-256").digest(bytes)) {
                val value = byte.toInt() and 255
                append(digits[value ushr 4])
                append(digits[value and 15])
            }
        }
    }

    @Synchronized
    fun find(hash: String): JSONObject? = rules()[hash]?.let { JSONObject(it.toString()) }

    @Synchronized
    fun export(): String = JSONArray(rules().values.toList()).toString(2)

    /** Portable, local-only corpus. No generated replacements or executable paths are imported. */
    @Synchronized
    fun exportArchive(output: OutputStream) {
        ZipOutputStream(output).use { zip ->
            fun entry(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
            entry("format.json", "{\"format\":\"tachiyomi-reader-image-rules\",\"version\":1}".toByteArray())
            entry("rules.json", export().toByteArray())
            for (hash in rules().keys) entry("$hash.original", original(hash).readBytes())
        }
    }

    @Synchronized
    fun importArchive(input: InputStream): Int {
        val staging = File(directory, "import-${UUID.randomUUID()}").apply { check(mkdir()) }
        return try {
            importStagedArchive(input, staging)
        } finally {
            staging.listFiles()?.forEach { it.delete() }
            staging.delete()
        }
    }

    private fun importStagedArchive(input: InputStream, staging: File): Int {
        val entries = mutableMapOf<String, File>()
        var total = 0L
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                require(
                    entry.name == "rules.json" || entry.name == "format.json" ||
                        entry.name.matches(Regex("[0-9a-f]{64}\\.original")),
                ) {
                    "Unsupported archive entry"
                }
                require(
                    !entries.containsKey(entry.name) && entries.size < 1002,
                ) { "Duplicate or excessive archive entries" }
                val file = File(staging, entry.name)
                var size = 0L
                val buffer = ByteArray(8192)
                file.outputStream().use { output ->
                    while (true) {
                        val count = zip.read(buffer)
                        if (count < 0) break
                        total += count
                        size += count
                        require(total <= 512L * 1024 * 1024 && size <= 32 * 1024 * 1024) { "Archive too large" }
                        output.write(buffer, 0, count)
                    }
                }
                entries[entry.name] = file
            }
        }
        val format = JSONObject(requireNotNull(entries["format.json"]).readText())
        require(format.getString("format") == "tachiyomi-reader-image-rules" && format.getInt("version") == 1) {
            "Unsupported corpus format"
        }
        val records = JSONArray(requireNotNull(entries["rules.json"]).readText())
        require(records.length() <= 1000) { "Too many rules" }
        val updated = rules().toMutableMap()
        val created = mutableListOf<File>()
        var imported = 0
        try {
            for (i in 0 until records.length()) {
                val record = records.getJSONObject(i)
                require(record.getInt("schemaVersion") == 1) { "Unsupported rule version" }
                val digest = record.getString("sha256")
                require(digest.matches(Regex("[0-9a-f]{64}")))
                val raw = requireNotNull(entries["$digest.original"]) { "Missing original image" }.readBytes()
                require(hash(raw) == digest) { "Original image checksum mismatch" }
                // Import is additive: keep existing local choices on a duplicate image.
                if (updated.containsKey(digest)) continue
                val rule = JSONObject(record.toString())
                val top = rule.getInt("removeTop")
                val bottom = rule.getInt("removeBottom")
                val replacement = File(directory, "$digest-${UUID.randomUUID()}.png")
                val rendered = ReaderImageMask(raw).use { image ->
                    require(image.width.toLong() * image.height <= 40_000_000) { "Image too large" }
                    require(top >= 0 && top < bottom && bottom <= image.height)
                    rule.put("width", image.width).put("height", image.height)
                    rule.put("hide", !rule.has("watermark") && top == 0 && bottom == image.height)
                    listOf(
                        "maskProbeOffset",
                        "maskProbeSha256",
                        "maskPixelSha256",
                        "maskAlgorithm",
                        "maskAnchor",
                        "smallPixelDigest",
                    ).forEach {
                        rule.remove(it)
                    }
                    if (rule.has("watermark")) {
                        val area = rule.getJSONArray("watermark")
                        val method = rule.getString("watermarkMethod")
                        val legacy = method == "ellipse-horizontal-interpolation-v1"
                        val outline = rule.watermarkOutline()
                        require(
                            area.length() == 4 && if (outline == null) {
                                legacy || method == "ellipse-push-pull-v2"
                            } else {
                                method == "polygon-push-pull-v3"
                            },
                        )
                        image.renderWatermark(
                            Rect(area.getInt(0), area.getInt(1), area.getInt(2), area.getInt(3)),
                            legacy = legacy,
                            outline = outline,
                        )
                    } else {
                        if (rule.getBoolean("hide") && image.width.toLong() * image.height <= 65_536) {
                            rule.put("smallPixelDigest", image.hashBand(0, image.height))
                        }
                        if (!rule.getBoolean("hide")) {
                            val probe = image.probeOffset(top, bottom)
                            rule.put("maskProbeOffset", probe)
                            rule.put("maskProbeSha256", image.hashBand(top + probe, top + probe + 1))
                            rule.put("maskPixelSha256", image.hashBand(top, bottom))
                            rule.put("maskAlgorithm", "sha256-argb8888-big-endian-v1")
                            rule.put(
                                "maskAnchor",
                                if (top == 0) "top" else if (bottom == image.height) "bottom" else "offset",
                            )
                        }
                        image.render(top, bottom)
                    }
                }
                rule.put("replacementFile", replacement.name)
                created += replacement
                replacement.writeBytes(rendered)
                val original = original(digest)
                if (!original.exists()) {
                    created += original
                }
                writeOriginal(digest, raw)
                updated[digest] = rule
                imported++
            }
            // Publish once: an interrupted or invalid import never installs a partial index.
            if (imported > 0) {
                persist(updated)
                signatures.clear()
                revision.value++
            }
        } catch (error: Throwable) {
            created.forEach { it.delete() }
            throw error
        }
        return imported
    }

    fun original(hash: String): File {
        require(hash.matches(Regex("[0-9a-f]{64}")))
        return File(directory, "$hash.original")
    }

    private fun writeOriginal(digest: String, bytes: ByteArray) {
        val file = original(digest)
        // An interrupted first write can leave an orphan without an index record. Verify before reuse.
        if (file.exists() && runCatching { hash(file.readBytes()) }.getOrNull() == digest) return
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            output.write(bytes)
            atomic.finishWrite(output)
        } catch (error: Throwable) {
            atomic.failWrite(output)
            throw error
        }
    }

    private fun persist(updated: Map<String, JSONObject>) {
        val output = index.startWrite()
        try {
            output.write(JSONArray(updated.values.toList()).toString(2).toByteArray())
            index.finishWrite(output)
            loaded = updated.toMutableMap()
        } catch (error: Throwable) {
            index.failWrite(output)
            throw error
        }
    }

    @Synchronized
    internal fun save(
        bytes: ByteArray,
        top: Int,
        bottom: Int,
        metadata: JSONObject,
        replacingHash: String? = null,
        watermark: Rect? = null,
        watermarkOutline: List<ImagePoint>? = null,
    ) {
        require(watermark != null || watermarkOutline == null)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "Unsupported image" }
        require(top >= 0 && bottom <= bounds.outHeight && top < bottom)
        val hide = watermark == null && top == 0 && bottom == bounds.outHeight
        val hash = hash(bytes)
        val previous = rules()[replacingHash ?: hash]
        val replacement = File(directory, "$hash-${UUID.randomUUID()}.png")
        val rule = JSONObject(metadata.toString()).apply {
            put("schemaVersion", 1)
            put("algorithm", "sha256-encoded-image-v1")
            put("sha256", hash)
            put("width", bounds.outWidth)
            put("height", bounds.outHeight)
            put("removeTop", top)
            put("removeBottom", bottom)
            put("hide", hide)
            if (watermark != null) {
                put("watermark", JSONArray(listOf(watermark.left, watermark.top, watermark.right, watermark.bottom)))
                put("watermarkMethod", if (watermarkOutline == null) "ellipse-push-pull-v2" else "polygon-push-pull-v3")
                watermarkOutline?.let { points ->
                    put("watermarkOutline", JSONArray().apply { points.forEach { put(it.x).put(it.y) } })
                }
            }
            put("replacementFile", replacement.name)
            put("createdAt", rules()[hash]?.optLong("createdAt") ?: System.currentTimeMillis())
            put("updatedAt", System.currentTimeMillis())
        }
        // Build the replacement before publishing the rule, so a failed crop cannot hide a page.
        val rendered = ReaderImageMask(bytes).use { image ->
            if (watermark != null) return@use image.renderWatermark(watermark, outline = watermarkOutline)
            if (hide && image.width.toLong() * image.height <= 65_536) {
                rule.put("smallPixelDigest", image.hashBand(0, image.height))
            }
            if (!hide) {
                val probe = image.probeOffset(top, bottom)
                rule.put("maskProbeOffset", probe)
                rule.put("maskProbeSha256", image.hashBand(top + probe, top + probe + 1))
                rule.put("maskPixelSha256", image.hashBand(top, bottom))
                rule.put("maskAlgorithm", "sha256-argb8888-big-endian-v1")
                rule.put("maskAnchor", if (top == 0) "top" else if (bottom == image.height) "bottom" else "offset")
            }
            image.render(top, bottom)
        }
        replacement.writeBytes(rendered)
        try {
            writeOriginal(hash, bytes)
            persist((rules() - (replacingHash ?: hash)) + (hash to rule))
        } catch (error: Throwable) {
            replacement.delete()
            throw error
        }
        previous?.let { File(directory, it.getString("replacementFile")).delete() }
        if (replacingHash != null && replacingHash != hash) original(replacingHash).delete()
        revision.value++
        signatures.clear()
    }

    @Synchronized
    fun remove(hash: String): Boolean {
        val previous = rules()[hash] ?: return false
        persist(rules() - hash)
        original(hash).delete()
        File(directory, previous.getString("replacementFile")).delete()
        revision.value++
        signatures.clear()
        return true
    }

    /** Persisted and exact decisions are checked before display; no native comparison runs here. */
    fun openForDisplay(onMatch: (Boolean) -> Unit = {}, original: () -> InputStream): InputStream =
        openForDisplayWithReview(onMatch, original, null)

    internal fun openForDisplayWithReview(
        onMatch: (Boolean) -> Unit,
        original: () -> InputStream,
        onOriginal: ((ByteArray, String) -> InputStream?)?,
        downloaded: Boolean = false,
        preparedCleanHash: String? = null,
    ): InputStream {
        val bytes = original().use { it.readBytes() }
        val digest = hash(bytes)
        onOriginal?.invoke(bytes, digest)?.let { return it }
        repeat(2) {
            val snapshot: CheckedSnapshot
            val memoryKey: String
            synchronized(this) {
                val rule = rules()[digest]
                val replacement = rule?.let { File(directory, it.getString("replacementFile")) }
                if (rule != null && replacement?.isFile == true) {
                    val stream = replacement.inputStream()
                    onMatch(rule.optBoolean("hide"))
                    return stream
                }
                if (bundled[digest]?.hide == true) {
                    onMatch(true)
                    return ReaderBundledSpam.hiddenPage.inputStream()
                }
                if (digest == preparedCleanHash) {
                    onMatch(false)
                    return bytes.inputStream()
                }
                snapshot = checkedSnapshot()
                memoryKey = automaticGeneration() + digest
                val ready = automatic.ready(memoryKey)
                if (ready != null) {
                    onMatch(ready.hidden)
                    return (ready.rendered ?: bytes).inputStream()
                }
            }
            val disk = checkedStore.read(
                ReaderCheckedStore.Key(digest, snapshot.corpus, matcherVersion),
                snapshot.proofs,
            ) ?: listOf(
                "legacy48-strip64-v7-contained-local-edits",
                "legacy48-strip64-v3-thin192-v1",
                "legacy48-strip64-v2-complete",
            ).firstNotNullOfOrNull { old ->
                retainPreviousPositive(
                    checkedStore.read(
                        ReaderCheckedStore.Key(digest, snapshot.corpus, "$old|${Build.FINGERPRINT}"), snapshot.proofs,
                    ),
                )
            }
            // Never run the full matcher or its disk writer on a viewer thread. A small
            // exact duplicate can be resolved with a single bounded pixel digest.
            if (downloaded && disk == null && snapshot.smallHides.isNotEmpty() &&
                smallDuplicate(bytes, snapshot.smallHides) && snapshot.revision == revision.value
            ) {
                onMatch(true)
                return ReaderBundledSpam.hiddenPage.inputStream()
            }
            synchronized(this) {
                if (snapshot.revision == revision.value) {
                    if (disk != null) {
                        val result = ReaderAutomaticMatcher.Result(disk.decision.rendered, disk.decision.hidden)
                        if (!disk.needsRecheck) {
                            automatic.remember(memoryKey, result)
                        } else {
                            automatic.enqueue(memoryKey, bytes)
                        }
                        onMatch(result.hidden)
                        return (result.rendered ?: bytes).inputStream()
                    }
                    onMatch(false)
                    if (downloaded || bundled[digest] != null || snapshot.rules.any { !it.has("watermark") }) {
                        automatic.enqueue(memoryKey, bytes)
                    }
                    return bytes.inputStream()
                }
            }
        }
        // Rapid concurrent edits are unknown, never a persisted clean verdict.
        return bytes.inputStream()
    }

    private fun smallDuplicate(bytes: ByteArray, hides: Map<Pair<Int, Int>, List<String>>): Boolean {
        if (bytes.size > 512 * 1024) return false
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth.toLong() * bounds.outHeight !in 1..65_536L) return false
        val candidates = hides[bounds.outWidth to bounds.outHeight] ?: return false
        return runCatching { ReaderImageMask(bytes).use { it.hashBand(0, it.height) in candidates } }
            .getOrDefault(false)
    }

    internal fun precheckVersion(): String = hash(
        ("layout1|" + checkedSnapshot().corpus + "|" + matcherVersion).toByteArray(),
    )

    /** Called only with complete final download bytes; shares in-flight work with the visible reader. */
    suspend fun precheckDownloaded(bytes: ByteArray): Boolean {
        currentCoroutineContext().ensureActive()
        if (bytes.isEmpty() || bytes.size > 16 * 1024 * 1024) return false
        val snapshot = checkedSnapshot()
        val digest = hash(bytes)
        val exact = snapshot.rules.firstOrNull { it.getString("sha256") == digest }
        if (exact != null && File(directory, exact.getString("replacementFile")).isFile) return true
        if (bundled[digest]?.hide == true) return true
        val key = ReaderCheckedStore.Key(digest, snapshot.corpus, matcherVersion)
        checkedStore.read(key, snapshot.proofs)?.takeUnless { it.needsRecheck }?.let { return true }
        val memoryKey = "${snapshot.revision}:$digest"
        automatic.enqueue(memoryKey, bytes, foreground = false)
        while (automatic.isBusy(memoryKey)) {
            currentCoroutineContext().ensureActive()
            delay(25)
        }
        return snapshot.revision == revision.value && checkedStore.read(key, snapshot.proofs)?.needsRecheck == false
    }

    internal suspend fun prepareLayout(bytes: ByteArray, fresh: Boolean): ReaderDownloadLayout.Page? {
        currentCoroutineContext().ensureActive()
        val digest = hash(bytes)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) return null
        val exact = find(digest)
        val replacement = exact?.let { File(directory, it.getString("replacementFile")) }
        val hidden: Boolean
        var clean = false
        if (replacement?.isFile == true) {
            hidden = exact.optBoolean("hide")
            if (!hidden) BitmapFactory.decodeFile(replacement.path, bounds)
        } else if (bundled[digest]?.hide == true) {
            hidden = true
        } else {
            val snapshot = checkedSnapshot()
            val key = ReaderCheckedStore.Key(digest, snapshot.corpus, matcherVersion)
            val cached = checkedStore.read(key, snapshot.proofs)?.takeUnless { it.needsRecheck }
            val decision = when {
                cached != null -> cached.decision
                fresh -> {
                    // This runs on the download worker. A busy reader queue must not skip the chapter.
                    val outcome = evaluateChecked(bytes, snapshot) as? ReaderCheckedStore.Outcome.Complete ?: return null
                    if (snapshot.revision != revision.value) return null
                    // The chapter layout itself stores clean verdicts. Only transformed pixels need a separate file.
                    if (outcome.decision.matched) checkedStore.write(key, outcome)
                    outcome.decision
                }
                else -> {
                    if (!precheckDownloaded(bytes)) return null
                    checkedStore.read(key, snapshot.proofs)?.takeUnless { it.needsRecheck }?.decision ?: return null
                }
            }
            hidden = decision.hidden
            val rendered = decision.rendered
            clean = rendered == null
            if (!hidden && rendered != null) BitmapFactory.decodeByteArray(rendered, 0, rendered.size, bounds)
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        return ReaderDownloadLayout.Page(digest, width, height, bounds.outWidth, bounds.outHeight, hidden, clean)
    }

    private fun creditDecision(image: ReaderImageMask): ReaderCheckedStore.Outcome {
        val outline = image.creditOutline() ?: return ReaderCheckedStore.Outcome.Complete(ReaderCheckedStore.Decision())
        val box = watermarkBounds(outline)
        val area = Rect(box.left.toInt(), box.top.toInt(), box.right.toInt(), box.bottom.toInt())
        val rendered = image.renderWatermark(area, outline = outline)
        if (rendered.size > 16 * 1024 * 1024) return ReaderCheckedStore.Outcome.Incomplete
        return ReaderCheckedStore.Outcome.Complete(
            ReaderCheckedStore.Decision(rendered = rendered),
            mapOf(bundled.version to bundled.version),
        )
    }

    private fun evaluateChecked(bytes: ByteArray, snapshot: CheckedSnapshot): ReaderCheckedStore.Outcome = try {
        val digest = hash(bytes)
        val reviewed = bundled[digest]
        if (reviewed != null && snapshot.rules.none { it.getString("sha256") == digest }) {
            ReaderCheckedStore.Outcome.Complete(reviewed.decision(bytes), mapOf(bundled.version to bundled.version))
        } else if (snapshot.rules.none { !it.has("watermark") }) {
            // No applicable templates does not make a corrupt/truncated download a completed check.
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            require(bounds.outWidth > 0 && bounds.outHeight > 0)
            val options = BitmapFactory.Options().apply {
                inSampleSize = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / inSampleSize > 1024) inSampleSize *= 2
            }
            requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)).recycle()
            ReaderImageMask(bytes).use { image -> creditDecision(image) }
        } else {
            ReaderImageMask(bytes).use { image ->
                require(image.canDecodeRegions || image.width.toLong() * image.height <= 4_000_000) {
                    "Optional matching requires bounded decoding"
                }
                val exact = snapshot.rules.firstOrNull { it.getString("sha256") == digest && !it.has("watermark") }
                val evaluated = matchingBands(image, exact, snapshot.rules)
                if (!evaluated.complete) {
                    ReaderCheckedStore.Outcome.Incomplete
                } else if (evaluated.matches.isEmpty()) {
                    creditDecision(image)
                } else {
                    val bands = ReaderImageSignature.merge(
                        evaluated.matches.map {
                            it.getInt("removeTop") until it.getInt("removeBottom")
                        },
                    )
                    val rendered = image.render(bands)
                    if (rendered.size > 16 * 1024 * 1024) {
                        ReaderCheckedStore.Outcome.Incomplete
                    } else {
                        ReaderCheckedStore.Outcome.Complete(
                            ReaderCheckedStore.Decision(
                                bands.size == 1 && bands[0].first == 0 && bands[0].last == image.height - 1,
                                rendered,
                            ),
                            evaluated.matches.map { it.getString("sha256") }.distinct().associateWith {
                                requireNotNull(snapshot.proofs[it])
                            },
                        )
                    }
                }
            }
        }
    } catch (_: Exception) { ReaderCheckedStore.Outcome.Failed }

    @Synchronized
    private fun snapshot() = rules().values.map { JSONObject(it.toString()) }

    /** Optional evaluation; expensive decoding stays outside the shared rules monitor. */
    fun open(onMatch: (Boolean) -> Unit = {}, original: () -> InputStream): InputStream {
        val candidates = snapshot()
        if (candidates.isEmpty()) {
            onMatch(false)
            return original()
        }
        val bytes = original().use { it.readBytes() }
        val hash = hash(bytes)
        val rule = candidates.firstOrNull { it.getString("sha256") == hash }
        val replacement = rule?.let { File(directory, it.getString("replacementFile")) }?.takeIf { it.exists() }
        if (replacement != null && rule != null && (rule.optBoolean("hide") || rule.has("watermark"))) {
            onMatch(rule.optBoolean("hide"))
            return replacement.inputStream()
        }
        if (candidates.any { !it.has("watermark") }) {
            try {
                ReaderImageMask(bytes).use { image ->
                    val matches = matchingBands(image, rule?.takeUnless { it.has("watermark") }, candidates).matches
                    if (matches.isNotEmpty()) {
                        val bands = ReaderImageSignature.merge(
                            matches.map { it.getInt("removeTop") until it.getInt("removeBottom") },
                        )
                        val rendered = image.render(bands)
                        onMatch(bands.size == 1 && bands[0].first == 0 && bands[0].last == image.height - 1)
                        return rendered.inputStream()
                    }
                }
            } catch (_: Exception) {
                // Optional filtering must not prevent unsupported images reaching the reader.
            }
        }
        onMatch(false)
        return bytes.inputStream()
    }

    fun selection(bytes: ByteArray): JSONObject? {
        find(hash(bytes))?.let { return it }
        val candidates = snapshot()
        return ReaderImageMask(bytes).use { matchingBands(it, null, candidates).matches.firstOrNull() }
    }

    private fun sampleSignature(candidate: JSONObject): ReaderImageSignature? = runCatching {
        val key = candidate.toString()
        synchronized(this) { signatures[key]?.let { return@runCatching it } }
        val sample = fingerprint(candidate).signature
        synchronized(this) {
            if (rules()[candidate.getString("sha256")]?.toString() == key) {
                signatures[key] = sample
                while (signatures.values.sumOf { it.pixels.size.toLong() * 4 } > 16L * 1024 * 1024) {
                    signatures.remove(signatures.keys.first())
                }
            }
        }
        sample
    }.getOrNull()

    private fun wholePixelEvidence(candidate: JSONObject): WholePixels? = runCatching {
        val key = fingerprints.key(candidate)
        synchronized(this) { wholePixelEvidenceCache[key]?.let { return it } }
        val entry = fingerprint(candidate)
        val result = WholePixels(entry.probe, entry.probeHash, entry.pixelsHash)
        synchronized(this) {
            if (rules()[candidate.getString("sha256")]?.toString() == candidate.toString()) {
                wholePixelEvidenceCache[key] = result
                while (wholePixelEvidenceCache.size > 128) wholePixelEvidenceCache.remove(
                    wholePixelEvidenceCache.keys.first(),
                )
            }
        }
        result
    }.getOrNull()

    private fun fingerprint(candidate: JSONObject): ReaderRuleFingerprintCache.Entry {
        fingerprints.read(candidate)?.let { return it }
        val prepared = fingerprints.prepare(candidate, original(candidate.getString("sha256")).readBytes())
        fingerprints.prune(checkedSnapshot().fingerprintKeys)
        return prepared
    }

    private fun detailedSample(candidate: JSONObject): ReaderImageSignature? {
        val key = "thin192:" + candidate.toString()
        synchronized(this) { signatures[key]?.let { return it } }
        val sample = ReaderImageMask(original(candidate.getString("sha256")).readBytes()).use {
            it.detailedSignature(candidate.getInt("removeTop"), candidate.getInt("removeBottom"))
        } ?: return null
        synchronized(this) {
            if (rules()[candidate.getString("sha256")]?.toString() == candidate.toString()) {
                signatures[key] = sample
                while (signatures.values.sumOf { it.pixels.size.toLong() * 4 } > 16L * 1024 * 1024) {
                    signatures.remove(signatures.keys.first())
                }
            }
        }
        return sample
    }

    private data class BandEvaluation(val matches: List<JSONObject>, val complete: Boolean)

    private fun matchingBands(
        image: ReaderImageMask,
        exact: JSONObject?,
        candidates: List<JSONObject>,
    ): BandEvaluation {
        val matches = mutableListOf<JSONObject>()
        var complete = true
        if (exact != null) matches += JSONObject(exact.toString())
        // An explicit whole-page hide already covers every pixel; other templates cannot add a removal.
        if (exact?.optBoolean("hide") == true) return BandEvaluation(matches, complete = true)
        val exactRules =
            candidates.filter {
                !it.has("watermark") &&
                    (
                        it.has("maskPixelSha256") ||
                            it.optBoolean("hide")
                        )
            }
        val hashes = mutableMapOf<Pair<Int, Int>, String>()
        for (candidate in exactRules) {
            if (matches.any { it.getString("sha256") == candidate.getString("sha256") }) continue
            if (candidate.getInt("width") != image.width) continue
            val bandHeight = candidate.getInt("removeBottom") - candidate.getInt("removeTop")
            if (bandHeight > image.height) continue
            val whole = candidate.optBoolean("hide")
            val evidence = if (whole && !candidate.has("maskPixelSha256")) wholePixelEvidence(candidate) else null
            if (whole && !candidate.has("maskPixelSha256") && evidence == null) {
                complete = false
                continue
            }
            val probeOffset = evidence?.probe ?: candidate.getInt("maskProbeOffset")
            val probeExpected = evidence?.probeHash ?: candidate.getString("maskProbeSha256")
            val pixelsExpected = evidence?.pixelsHash ?: candidate.getString("maskPixelSha256")
            val starts = if (whole) {
                listOf(0, image.height - bandHeight).distinct()
            } else {
                listOf(
                    when (candidate.getString("maskAnchor")) {
                        "top" -> 0
                        "bottom" -> image.height - bandHeight
                        else -> candidate.getInt("removeTop")
                    },
                )
            }
            for (start in starts) {
                val end = start + bandHeight
                if (start < 0 || end > image.height || probeOffset !in 0 until bandHeight) continue
                val probe = start + probeOffset
                if (hashes.getOrPut(probe to probe + 1) { image.hashBand(probe, probe + 1) } != probeExpected) continue
                if (hashes.getOrPut(start to end) { image.hashBand(start, end) } != pixelsExpected) continue
                matches += JSONObject(candidate.toString()).apply {
                    put("removeTop", start)
                    put("removeBottom", end)
                }
            }
        }
        // Old rules participate without migration: derive signatures from the preserved originals.
        val target = image.signature()
        val smoothedTarget by lazy { target.smoothed() }
        val edges by lazy { image.contrastEdges().map { (it * image.height).roundToInt() } }
        val splitStarts by lazy {
            (ReaderImageSignature.contrastEdges(target.pixels, target.width).flatMap { listOf(it - 1, it, it + 1) } + 0)
                .distinct()
        }
        for (candidate in candidates.filter { !it.has("watermark") }) {
            if (matches.any { it.getString("sha256") == candidate.getString("sha256") }) continue
            val bandHeight = candidate.getInt("removeBottom") - candidate.getInt("removeTop")
            val normalizedHeight = (bandHeight * 48f / candidate.getInt("width")).roundToInt()
            val anchor = candidate.optString("maskAnchor")
            val whole = candidate.optBoolean("hide")
            if (normalizedHeight in 3..11 && (whole || anchor in setOf("top", "bottom"))) {
                // This class cannot pass the legacy12-row minimum. Increase evidence resolution,
                // not error tolerance, and never search arbitrary interior artwork for a thin band.
                val sampleWidth = candidate.getInt("width")
                val scaledHeight = (bandHeight * image.width.toFloat() / sampleWidth).roundToInt()
                // For a thin PNG at the original scale, the exact pixel check already
                // distinguishes tiny changes that disappear in the reduced signature.
                if (whole && (scaledHeight != image.height || image.isPng && sampleWidth == image.width)) continue
                val detailed = detailedSample(candidate) ?: continue
                val start = if (whole || anchor == "top") 0 else image.height - scaledHeight
                val end = start + scaledHeight
                if (start < 0 || end > image.height || start >= end) continue
                val targetBand = image.detailedSignature(start, end, detailed.height) ?: continue
                if (!targetBand.agrees(detailed, 0, 0, detailed.height)) continue
                val normalizedRows = (image.height * 192f / image.width).roundToInt().coerceAtLeast(1)
                val top = ReaderImageSignature.refineBoundary(start, image.height, normalizedRows, edges) ?: continue
                val bottom = ReaderImageSignature.refineBoundary(end, image.height, normalizedRows, edges) ?: continue
                if (!ReaderImageSignature.verifiedRemoval(top, bottom, start, end)) continue
                matches += JSONObject(candidate.toString()).apply {
                    put("removeTop", top)
                    put("removeBottom", bottom)
                }
                continue
            }
            val sample = sampleSignature(candidate)
            if (sample == null) {
                complete = false
                continue
            }
            val bands = mutableListOf<IntRange>()
            val scale = image.width.toFloat() / candidate.getInt("width")
            val start = (candidate.getInt("removeTop") * scale * target.height / image.height).roundToInt()
            if (whole && target.height == sample.height &&
                abs(image.height - bandHeight * scale) <= maxOf(1f, image.height * 0.005f) &&
                (target.agrees(sample, 0, 0, sample.height) ||
                    target.agrees(sample, 0, 0, sample.height, allowLocalEdits = true) ||
                    smoothedTarget.agrees(sample.smoothed(), 0, 0, sample.height))
            ) {
                bands += 0 until target.height
            } else if (anchor == "offset" && target.agrees(sample, start, 0, sample.height)) {
                bands += start until start + sample.height
            } else {
                // A full sample can be a standalone spam page or span adjacent page boundaries.
                bands += target.edgeMatches(sample)
            }
            for (band in bands) {
                val estimatedTop = (band.first.toFloat() * image.height / target.height).roundToInt()
                val estimatedBottom = ((band.last + 1f) * image.height / target.height).roundToInt()
                val top = if (estimatedTop == 0) {
                    0
                } else {
                    ReaderImageSignature.refineBoundary(estimatedTop, image.height, target.height, edges) ?: continue
                }
                val bottom = if (estimatedBottom == image.height) {
                    image.height
                } else {
                    ReaderImageSignature.refineBoundary(estimatedBottom, image.height, target.height, edges) ?: continue
                }
                if (top >= bottom) continue
                if (band.count() < (sample.height * 0.35f).roundToInt() &&
                    !ReaderImageSignature.verifiedRemoval(top, bottom, estimatedTop, estimatedBottom)
                ) continue
                matches += JSONObject(candidate.toString()).apply {
                    put("removeTop", top)
                    put("removeBottom", bottom)
                }
            }
            if (matches.none { it.getString("sha256") == candidate.getString("sha256") } &&
                target.height != sample.height
            ) {
                val starts = if (target.height < sample.height) emptyList() else splitStarts
                for (band in target.containedMatches(sample, starts)) {
                    val start = (band.first.toFloat() * image.height / target.height).roundToInt()
                    val end = ((band.last + 1f) * image.height / target.height).roundToInt()
                    val top = if (start == 0) 0 else {
                        ReaderImageSignature.refineBoundary(start, image.height, target.height, edges) ?: continue
                    }
                    val bottom = if (end == image.height) image.height else {
                        ReaderImageSignature.refineBoundary(end, image.height, target.height, edges) ?: continue
                    }
                    if (!ReaderImageSignature.verifiedRemoval(top, bottom, start, end)) continue
                    matches += JSONObject(candidate.toString()).apply {
                        put("removeTop", top)
                        put("removeBottom", bottom)
                    }
                }
            }
        }
        return BandEvaluation(matches, complete)
    }
}
