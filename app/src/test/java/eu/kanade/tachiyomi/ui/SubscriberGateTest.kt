package eu.kanade.tachiyomi.ui

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Test
import tachiyomi.core.util.lang.SubscriberGate
import tachiyomi.core.util.lang.pausedWhileHidden

class SubscriberGateTest {
    @Test
    fun `hidden tab defers database reads until it is visible again`(): Unit = runBlocking {
        val gate = SubscriberGate()
        val invalidations = MutableStateFlow(0)
        val results = Channel<Int>(Channel.UNLIMITED)
        val subscription = launch(gate) {
            invalidations.pausedWhileHidden().collect { results.send(invalidations.value) }
        }

        try {
            yield()
            results.tryReceive().isFailure shouldBe true

            gate.setVisible(true)
            withTimeout(1_000) { results.receive() } shouldBe 0

            gate.setVisible(false)
            invalidations.value = 1
            yield()
            invalidations.value = 2
            yield()
            results.tryReceive().isFailure shouldBe true

            gate.setVisible(true)
            withTimeout(1_000) { results.receive() } shouldBe 2
        } finally {
            subscription.cancel()
        }
    }

    @Test
    fun `flows outside a tab preserve every emission`(): Unit = runBlocking {
        flowOf(1, 1, 2).pausedWhileHidden().toList() shouldBe listOf(1, 1, 2)
    }
}
