package eu.kanade.tachiyomi.ui.reader.filter

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.downloadEntries
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.zip.ZipFile

/** One worker, one <=16 MiB image at a time; bounded durable metadata for 128 known chapters. */
internal object ReaderDownloadPrechecks {
    private val gate = Any()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val schedule = ReaderDownloadSchedule()
    private var worker: Job? = null
    private val downloadLock = Mutex()

    fun layout(uri: String, version: String) = ReaderDownloadLayout(
        File(context.cacheDir, "reader-download-layouts"), uri, version,
    )

    fun requestMissingLayout(uri: Uri, directory: Boolean) {
        scope.launch {
            val version = ReaderImageRules.precheckVersion()
            synchronized(gate) {
                val existing = schedule.snapshot().firstOrNull { it.uri == uri.toString() }
                if (existing == null || existing.checkedVersion == version) enqueue(uri, directory)
            }
        }
    }

    /** Finish the bounded page checks on the download worker before advertising the chapter. */
    suspend fun prepareDownload(uri: Uri, directory: Boolean) {
        val item = ReaderDownloadSchedule.Entry(uri.toString(), directory, UUID.randomUUID().toString())
        var prepared = false
        try {
            downloadLock.withLock {
                item.rulesVersion = ReaderImageRules.precheckVersion()
                prepared = process(item, fresh = true)
                if (prepared) {
                    synchronized(gate) {
                        schedule.committed(item.uri, item.directory, item.generation, item.rulesVersion)
                        persistLocked()
                        startLocked()
                    }
                }
            }
        } finally {
            if (!prepared) enqueue(uri, directory)
        }
    }
    private lateinit var context: Context
    private lateinit var index: AtomicFile
    private var indexHealthy = true

    fun initialize(app: Context) = synchronized(gate) {
        if (::context.isInitialized) return@synchronized
        context = app.applicationContext
        index = AtomicFile(File(context.filesDir, "reader-download-prechecks-v2.json"))
        // Migrate pending v1 work without modifying its original index or losing its cursor.
        val legacy = AtomicFile(File(context.filesDir, "reader-download-prechecks-v1.json"))
        val source = if (exists(index)) index else legacy
        runCatching {
            if (exists(source)) {
                require(maxOf(source.baseFile.length(), File(source.baseFile.path + ".bak").length()) <= 1024 * 1024)
                val data = JSONObject(source.openRead().use { it.reader().readText() })
                val version = data.getInt("version")
                require(version == 1 || version == 2)
                val array = data.getJSONArray("jobs")
                require(array.length() <= if (version == 1) 8 else 128)
                val restored = (0 until array.length()).map { i ->
                    val row = array.getJSONObject(i)
                    val uri = row.getString("uri")
                    require(validUri(uri))
                    val rulesVersion = row.optString("rulesVersion", "")
                    val checkedVersion = row.optString("checkedVersion", "")
                    require(
                        listOf(rulesVersion, checkedVersion).all { it.isEmpty() || it.matches(Regex("[0-9a-f]{64}")) },
                    )
                    ReaderDownloadSchedule.Entry(
                        uri,
                        row.getBoolean("directory"),
                        UUID.randomUUID().toString(),
                        cursor = row.getInt("cursor").coerceIn(0, 10000),
                        rulesVersion = rulesVersion,
                        checkedVersion = checkedVersion,
                    )
                }
                schedule.restore(restored)
            }
        }.onFailure {
            // Preserve malformed/unsupported state for diagnosis; do not overwrite it with an empty history.
            indexHealthy = false
        }
        ReaderDownloadIndexPrechecks.initialize(context)
        // Conflate bursts of edits off the UI thread. Work checks the actual current version per page.
        scope.launch {
            ReaderImageRules.revision.collectLatest {
                delay(250)
                synchronized(gate) {
                    wake.trySend(Unit)
                    startLocked()
                }
                ReaderDownloadIndexPrechecks.rulesChanged()
            }
        }
        startLocked()
    }

    private fun exists(file: AtomicFile) = file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()
    private fun validUri(value: String) = value.toByteArray().size <= 4096 && value.none { it < ' ' } &&
        Uri.parse(value).scheme in setOf("file", "content")

    fun enqueue(uri: Uri, directory: Boolean) = synchronized(gate) {
        val value = uri.toString()
        if (!::context.isInitialized || !validUri(value)) return@synchronized
        schedule.committed(value, directory, UUID.randomUUID().toString())
        persistLocked()
        wake.trySend(Unit)
        startLocked()
    }

    /** Called by the existing background download inventory; no image reads or new tree scans. */
    fun rememberExisting(uri: Uri, directory: Boolean) = synchronized(gate) {
        val value = uri.toString()
        if (!::context.isInitialized || !validUri(value)) return@synchronized
        if (schedule.discovered(value, directory, UUID.randomUUID().toString())) {
            wake.trySend(Unit)
            startLocked()
        }
    }

    /** Forget only scheduling metadata for a removed chapter; original bytes/rules/decisions are untouched. */
    fun forget(uri: Uri) = synchronized(gate) {
        schedule.forget(uri.toString())
        persistLocked()
        wake.trySend(Unit)
    }

    fun traversalTicket(uri: Uri, directory: Boolean): ReaderDownloadSchedule.Entry = synchronized(gate) {
        require(validUri(uri.toString()))
        val ticket = schedule.traversalTicket(uri.toString(), directory, UUID.randomUUID().toString())
        persistLocked()
        wake.trySend(Unit)
        startLocked()
        ticket
    }
    fun traversalProgress(ticket: ReaderDownloadSchedule.Entry, version: String) = synchronized(gate) {
        schedule.progress(ticket, version)
    }
    fun releaseTraversalTicket(uri: String) = synchronized(gate) { schedule.releaseTraversalTicket(uri) }

    private fun persistLocked() = runCatching {
        if (!indexHealthy) return@runCatching
        val rows = JSONArray(
            schedule.snapshot().map { item ->
                JSONObject().put("uri", item.uri).put("directory", item.directory)
                    .put("cursor", item.cursor).put("rulesVersion", item.rulesVersion)
                    .put("checkedVersion", item.checkedVersion)
            },
        )
        val bytes = JSONObject().put("version", 2).put("jobs", rows).toString().toByteArray()
        require(bytes.size <= 1024 * 1024)
        val output = index.startWrite()
        try {
            output.write(bytes)
            index.finishWrite(output)
        } catch (
            error: Throwable,
        ) {
            index.failWrite(output)
            throw error
        }
    }

    private fun startLocked() {
        if (worker?.isActive == true || schedule.snapshot().isEmpty()) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var finishedNormally = false
            var lastVersion = ""
            try {
                while (true) {
                    // Never take the rules monitor while holding the scheduler gate.
                    val version = ReaderImageRules.precheckVersion()
                    lastVersion = version
                    val next = synchronized(gate) {
                        schedule.next(version, System.currentTimeMillis()).also { if (it != null) persistLocked() }
                    }
                    if (next == null) {
                        val finished = synchronized(gate) {
                            !schedule.hasPending(version)
                        }
                        if (finished) {
                            finishedNormally = true
                            break
                        }
                        withTimeoutOrNull(10_000) { wake.receive() }
                        continue
                    }
                    val completed = try { process(next) } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        false
                    }
                    val latest = ReaderImageRules.precheckVersion()
                    synchronized(gate) {
                        if (completed) {
                            schedule.complete(next, latest)
                        } else if (latest == next.rulesVersion) schedule.failed(next, System.currentTimeMillis())
                        persistLocked()
                    }
                }
            } finally {
                synchronized(gate) {
                    worker = null
                    persistLocked()
                    // Preserve a rule-change/commit wake arriving after the final empty check.
                    // Comparing only lastVersion would lose a new rule when every old job was complete.
                    if (finishedNormally &&
                        (schedule.hasPending(lastVersion) || wake.tryReceive().isSuccess)
                    ) {
                        startLocked()
                    }
                }
            }
        }
        worker = job
        job.start()
    }

    private fun stillQueued(item: ReaderDownloadSchedule.Entry) = synchronized(gate) { schedule.current(item) }
    private fun advance(item: ReaderDownloadSchedule.Entry, next: Int) = synchronized(gate) {
        if (schedule.advance(item, next) && next % 16 == 0) persistLocked()
    }

    private suspend fun process(item: ReaderDownloadSchedule.Entry, fresh: Boolean = false): Boolean {
        val version = item.rulesVersion
        val root = UniFile.fromUri(context, Uri.parse(item.uri)) ?: return false
        val layout = layout(item.uri, version)
        val previous = if (fresh) emptyMap() else layout.read()
        val pages = linkedMapOf<String, ReaderDownloadLayout.Page>()
        fun current() = (fresh || stillQueued(item)) && ReaderImageRules.precheckVersion() == version

        suspend fun checkPage(index: Int, key: String?, open: () -> InputStream): Boolean {
            if (!current()) return false
            val cached = key?.let(previous::get)
            val page = cached ?: run {
                val bytes = open().use { boundedBytes(it) } ?: return false
                ReaderImageRules.prepareLayout(bytes, fresh) ?: return false
            }
            if (!current()) return false
            if (key != null) pages[key] = page
            if (!fresh && index >= item.cursor) {
                if (pages.isNotEmpty() && pages.size % 16 == 0 && cached == null) layout.write(pages)
                advance(item, index + 1)
            }
            return true
        }

        val incomplete: Boolean
        if (item.directory) {
            val listed = root.downloadEntries(context, includeFileTypes = true) ?: return false
            incomplete = listed.any { it.name.endsWith(".tmp", true) }
            val files = listed.filter { !it.isDirectory && eligible(it.name) }.sortedBy { it.name }
            if (files.isEmpty() || files.size > 10000) return false
            for ((index, file) in files.withIndex()) {
                val key = ReaderDownloadLayout.directoryKey(file.name, file.length, file.modified)
                val checked = checkPage(index, key) {
                    requireNotNull(context.contentResolver.openInputStream(file.uri))
                }
                if (!checked) return false
            }
        } else {
            val descriptor = context.contentResolver.openFileDescriptor(Uri.parse(item.uri), "r") ?: return false
            descriptor.use { fd ->
                ZipFile(File("/proc/self/fd/${fd.fd}"), StandardCharsets.ISO_8859_1).use { zip ->
                    val entries = zip.entries().asSequence().take(10001).toList()
                    if (entries.size > 10000 || entries.none { !it.isDirectory && eligible(it.name) }) return false
                    incomplete = entries.any { it.name.endsWith(".tmp", true) }
                    for ((index, entry) in entries.withIndex()) {
                        if (entry.isDirectory || !eligible(entry.name)) continue
                        if (entry.size !in 1..16L * 1024 * 1024) return false
                        if (!checkPage(index, ReaderDownloadLayout.archiveKey(entry)) { zip.getInputStream(entry) }) {
                            return false
                        }
                    }
                }
            }
        }
        if (!current()) return false
        if (pages.isNotEmpty()) layout.write(pages)
        if (incomplete && !fresh) advance(item, 0)
        return !incomplete
    }

    private fun eligible(name: String): Boolean = !name.endsWith(".tmp", true) &&
        name.substringAfterLast('.', "").lowercase() in setOf("jpg", "jpeg", "png", "webp", "gif", "avif", "jxl")

    internal fun boundedBytes(input: InputStream): ByteArray? {
        val result = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return result.toByteArray().takeIf { it.isNotEmpty() }
            if (result.size() + count > 16 * 1024 * 1024) return null
            result.write(buffer, 0, count)
        }
    }
}
