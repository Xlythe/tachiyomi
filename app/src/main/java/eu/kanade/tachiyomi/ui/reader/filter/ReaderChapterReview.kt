package eu.kanade.tachiyomi.ui.reader.filter

import android.content.Context
import android.graphics.BitmapFactory
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import org.json.JSONObject
import java.io.File

/** Separate from rule revisions: review choices never invalidate the image matcher corpus/cache. */
internal object ReaderChapterReviews {
    val revision = MutableStateFlow(0L)
    private var store: ReaderChapterReviewStore? = null

    @Synchronized fun store(context: Context): ReaderChapterReviewStore = store ?: ReaderChapterReviewStore(
        File(context.filesDir, "reader-chapter-review-v1/overrides.bin"),
    ).also { store = it }
    fun changed() { revision.update { it + 1 } }
}

/** Header-only, cancellable chapter evidence; opening a visible page never waits for this job. */
internal class ReaderChapterReview(
    val pages: List<ReaderPage>,
    private val chapterKey: String,
    private val store: ReaderChapterReviewStore,
) {
    private data class Fact(
        val size: ReaderChapterSizePolicy.Size,
        val hash: String? = null,
        val label: ReaderChapterSizePolicy.Label = ReaderChapterSizePolicy.Label.UNKNOWN,
        val choice: ReaderChapterReviewStore.Choice? = null,
    )
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val facts = mutableMapOf<Int, Fact>()
    private val sampled = if (pages.size <= 512) {
        pages.map { it.index }.toSet()
    } else {
        (0..511).map { pages[(it * pages.lastIndex.toLong() / 511L).toInt()].index }.toSet()
    }
    val revision = MutableStateFlow(0L)

    @Volatile var assessment = ReaderChapterSizePolicy.Assessment(null, emptyMap(), 0, pages.size)
        private set

    @Volatile var error: String? = null
        private set

    @Volatile var visibilityRevision = 0L
        private set

    @Volatile private var closed = false

    /** Seed the whole chapter in one pass before publishing it to either viewer. */
    fun prepare(layout: List<ReaderDownloadLayout.Page>, rulesRevision: Long): Boolean {
        if (layout.size != pages.size || rulesRevision != ReaderImageRules.revision.value) return false
        val restored = try {
            layout.map { info ->
                val choice = store.get(chapterKey, info.hash)
                val label = label(choice, ReaderImageRules.find(info.hash))
                Fact(ReaderChapterSizePolicy.Size(info.width, info.height), info.hash, label, choice)
            }
        } catch (_: Exception) {
            return false
        }
        if (rulesRevision != ReaderImageRules.revision.value) return false
        pages.forEachIndexed { index, page ->
            val info = layout[index]
            val fact = restored[index]
            facts[page.index] = fact
            page.displayDimensions = if (fact.choice == ReaderChapterReviewStore.Choice.KEEP) {
                info.width to info.height
            } else {
                info.displayWidth to info.displayHeight
            }
            page.preparedRevision = rulesRevision
            page.preparedCleanHash = info.hash.takeIf { info.clean }
            page.applyRuleVisibility(info.hidden, rulesRevision)
        }
        recompute()
        return true
    }

    private fun label(choice: ReaderChapterReviewStore.Choice?, saved: JSONObject?) = when {
        choice == ReaderChapterReviewStore.Choice.KEEP -> ReaderChapterSizePolicy.Label.STORY
        choice == ReaderChapterReviewStore.Choice.HIDE || saved?.optBoolean("hide") == true ->
            ReaderChapterSizePolicy.Label.SPAM
        saved != null -> ReaderChapterSizePolicy.Label.STORY
        else -> ReaderChapterSizePolicy.Label.UNKNOWN
    }

    fun start() {
        scope.launch {
            for (page in pages) {
                ensureActive()
                if (page.index !in sampled || page.status != Page.State.READY) continue
                val source = page.originalStream ?: continue
                val bounds = try {
                    runInterruptible {
                        source().use { input ->
                            BitmapFactory.Options().apply {
                                inJustDecodeBounds = true
                                BitmapFactory.decodeStream(input, null, this)
                            }
                        }
                    }
                } catch (e: Throwable) {
                    if (e is CancellationException) throw e
                    null
                }
                ensureActive()
                if (bounds != null && bounds.outWidth > 0 && bounds.outHeight > 0) {
                    synchronized(this@ReaderChapterReview) {
                        if (!closed && page.originalStream === source) {
                            facts.putIfAbsent(
                                page.index,
                                Fact(ReaderChapterSizePolicy.Size(bounds.outWidth, bounds.outHeight)),
                            )
                            if (facts.size % 8 == 0) recompute()
                        }
                    }
                }
            }
            synchronized(this@ReaderChapterReview) { if (!closed) recompute() }
        }
    }

    fun available(page: ReaderPage, source: () -> java.io.InputStream) {
        if (closed || page.index !in sampled) return
        scope.launch {
            val bounds = try {
                runInterruptible {
                    source().use { input ->
                        BitmapFactory.Options().apply {
                            inJustDecodeBounds = true
                            BitmapFactory.decodeStream(input, null, this)
                        }
                    }
                }
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                null
            }
            ensureActive()
            if (bounds != null && bounds.outWidth > 0 && bounds.outHeight > 0) {
                synchronized(this@ReaderChapterReview) {
                    if (!closed && page.originalStream === source) {
                        facts.putIfAbsent(
                            page.index,
                            Fact(ReaderChapterSizePolicy.Size(bounds.outWidth, bounds.outHeight)),
                        )
                        recompute()
                    }
                }
            }
        }
    }

    // Old downloads may be far ahead of the library precheck cursor. Follow the reader,
    // discarding stale scroll positions and keeping only one extra source in flight.
    private val lookAhead by lazy {
        val requests = Channel<Int>(Channel.CONFLATED)
        scope.launch {
            var through = -1
            var previous = -1
            var version = -1L
            for (index in requests) {
                val current = ReaderImageRules.revision.value
                if (index < previous || current != version) through = -1
                previous = index
                version = current
                for (position in maxOf(index + 1, through + 1)..minOf(index + 4, pages.lastIndex)) {
                    ensureActive()
                    val next = pages[position]
                    if (next.preparedRevision == current && next.preparedCleanHash != null) continue
                    val source = next.originalStream ?: continue
                    try {
                        val data = source().use { ReaderDownloadPrechecks.boundedBytes(it) } ?: continue
                        if (ReaderImageRules.revision.value != current) break
                        if (!ReaderImageRules.precheckDownloaded(data)) break
                        through = position
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        break
                    }
                }
            }
        }
        requests
    }

    fun forDisplay(page: ReaderPage, bytes: ByteArray, hash: String, source: () -> java.io.InputStream): Boolean {
        if (closed || page.originalStream !== source) return false
        val current = ReaderImageRules.revision.value
        if (page.downloaded && page.index < pages.lastIndex &&
            (page.preparedRevision != current || pages.getOrNull(page.index + 1)?.preparedCleanHash == null)
        ) {
            lookAhead.trySend(page.index)
        }
        if (page.preparedRevision == current) {
            val known = synchronized(this) { facts[page.index] }
            if (known?.hash == hash) return known.choice != null || page.chapterSizeReason != null
        }
        return original(page, bytes, hash, source)
    }

    /** Called with the same digest already computed by the display path, before any replacement renders. */
    fun original(
        page: ReaderPage,
        bytes: ByteArray,
        hash: String,
        source: (() -> java.io.InputStream)? = page.originalStream,
    ): Boolean {
        if (closed || page.originalStream !== source) return false
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
        return observe(page, ReaderChapterSizePolicy.Size(bounds.outWidth, bounds.outHeight), hash, source)
    }

    fun observe(
        page: ReaderPage,
        size: ReaderChapterSizePolicy.Size,
        hash: String,
        source: (() -> java.io.InputStream)?,
    ): Boolean {
        if (closed || page.originalStream !== source) return false
        val choice = try {
            store.get(chapterKey, hash)
        } catch (e: Exception) {
            error = "Stored chapter choices are unavailable: " + e.message
            // Never re-hide a possible explicit restore because its storage is unreadable.
            synchronized(this) {
                if (closed || page.originalStream !== source) return false
                page.applyChapterVisibility(ReaderChapterReviewStore.Choice.KEEP, null)
                revision.update { it + 1 }
            }
            return true
        }
        error = null
        val label = label(choice, ReaderImageRules.find(hash))
        synchronized(this) {
            if (closed || page.originalStream !== source) return false
            val value = Fact(size, hash, label, choice)
            if (facts[page.index] != value) {
                facts[page.index] = value
                recompute()
            }
        }
        return choice != null || page.chapterSizeReason != null
    }

    @Synchronized fun hash(page: ReaderPage): String? = facts[page.index]?.hash

    @Synchronized fun choice(page: ReaderPage): ReaderChapterReviewStore.Choice? = facts[page.index]?.choice

    @Synchronized fun size(page: ReaderPage): ReaderChapterSizePolicy.Size? = facts[page.index]?.size

    @Synchronized fun candidate(page: ReaderPage) = assessment.exclusions[page.index]

    fun choose(page: ReaderPage, choice: ReaderChapterReviewStore.Choice?) {
        val hash = requireNotNull(hash(page)) { "Wait for the original page preview before changing its choice" }
        store.set(chapterKey, hash, choice)
        synchronized(this) {
            if (closed) return
            for ((index, fact) in facts.toMap()) if (fact.hash == hash) {
                val label = label(choice, ReaderImageRules.find(hash))
                facts[index] = fact.copy(choice = choice, label = label)
            }
            error = null
            recompute()
        }
    }

    fun restoreOriginal(page: ReaderPage, bytes: ByteArray) {
        val hash = ReaderImageRules.hash(bytes)
        store.set(chapterKey, hash, ReaderChapterReviewStore.Choice.KEEP)
        original(page, bytes, hash)
    }

    fun rulesVisibilityChanged() { revision.update { it + 1 } }

    fun savedRule(page: ReaderPage, bytes: ByteArray) {
        val hash = ReaderImageRules.hash(bytes)
        store.set(chapterKey, hash, null)
        original(page, bytes, hash)
    }

    @Synchronized fun invalidate(page: ReaderPage) {
        if (facts.remove(page.index) != null && !closed) recompute()
    }

    private fun recompute() {
        val evidence = pages.filter { it.index in sampled || it.index in facts }.map { page ->
            val fact = facts[page.index]
            ReaderChapterSizePolicy.Page(page.index, fact?.size, fact?.label ?: ReaderChapterSizePolicy.Label.UNKNOWN)
        }
        assessment = ReaderChapterSizePolicy.evaluate(evidence)
        var refresh = false
        for (page in pages) {
            val fact = facts[page.index]
            // Metadata-only probes cannot override a saved KEEP until content identity is known.
            val reason = assessment.exclusions[page.index].takeIf { fact?.hash != null }
            if (page.applyChapterVisibility(fact?.choice, reason)) refresh = true
        }
        revision.update { it + 1 }
        if (refresh) {
            visibilityRevision++
            ReaderChapterReviews.changed()
        }
    }

    fun close() {
        closed = true
        scope.cancel()
    }
}
