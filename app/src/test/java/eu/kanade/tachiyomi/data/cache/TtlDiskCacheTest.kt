package eu.kanade.tachiyomi.data.cache

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class TtlDiskCacheTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `reopens persisted entries and removes expired ones`(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        try {
            var now = 1_000L
            cache(scope) { now }.put("image") { it.write(byteArrayOf(4, 2)) }

            val reopened = cache(scope) { now }
            reopened.get("image")?.readBytes()?.toList() shouldBe listOf<Byte>(4, 2)
            now += 1_000
            reopened.get("image") shouldBe null
            reopened.totalSize() shouldBe 0L
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `failed replacements leave the complete file in place`(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        try {
            val cache = cache(scope) { 1_000L }
            cache.put("image") { it.write(4) }
            val failure = runCatching {
                cache.put("image") {
                    it.write(2)
                    throw IOException("interrupted write")
                }
            }.exceptionOrNull()

            (failure is IOException) shouldBe true
            cache.get("image")?.readBytes()?.toList() shouldBe listOf<Byte>(4)
        } finally {
            scope.cancel()
        }
    }

    private fun cache(scope: CoroutineScope, now: () -> Long) = TtlDiskCache(
        directory = File(directory, "entries"),
        indexFile = File(directory, "index"),
        ttl = 1.seconds,
        scope = scope,
        saveDelay = Duration.ZERO,
        maxSize = 1_024,
        now = now,
    )
}
