package tachiyomi.core.util.lang

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Keeps the last screen state while coalescing invalidations until the tab is visible again. */
class SubscriberGate : AbstractCoroutineContextElement(SubscriberGate) {
    companion object Key : CoroutineContext.Key<SubscriberGate>

    private val visible = MutableStateFlow(false)

    fun setVisible(isVisible: Boolean) {
        visible.value = isVisible
    }

    internal suspend fun awaitVisible() {
        visible.first { it }
    }
}

fun <T> Flow<T>.pausedWhileHidden(): Flow<T> = flow {
    val gate = currentCoroutineContext()[SubscriberGate]
    if (gate == null) {
        emitAll(this@pausedWhileHidden)
    } else {
        this@pausedWhileHidden.conflate().collect {
            gate.awaitVisible()
            emit(it)
        }
    }
}
