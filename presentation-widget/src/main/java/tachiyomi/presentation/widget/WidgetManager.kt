package tachiyomi.presentation.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import androidx.glance.appwidget.updateAll
import androidx.lifecycle.LifecycleCoroutineScope
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import logcat.LogPriority
import tachiyomi.core.util.system.logcat
import tachiyomi.domain.updates.interactor.GetUpdates

class WidgetManager(
    private val getUpdates: GetUpdates,
    private val securityPreferences: SecurityPreferences,
) {

    @OptIn(ExperimentalCoroutinesApi::class)
    fun Context.init(scope: LifecycleCoroutineScope) {
        val manager = AppWidgetManager.getInstance(this)
        val widgets = listOf(
            UpdatesGridGlanceReceiver::class.java to UpdatesGridGlanceWidget(),
            UpdatesGridCoverScreenGlanceReceiver::class.java to UpdatesGridCoverScreenGlanceWidget(),
        )
        widgetChanges
            .map {
                widgets.filter { (receiver, _) -> manager.getAppWidgetIds(ComponentName(this, receiver)).isNotEmpty() }
            }
            .distinctUntilChanged()
            .flatMapLatest { placed ->
                if (placed.isEmpty()) {
                    emptyFlow()
                } else {
                    combine(
                        getUpdates.subscribe(
                            read = false,
                            after = BaseUpdatesGridGlanceWidget.DateLimit.toEpochMilli(),
                        ),
                        securityPreferences.useAuthenticator().changes(),
                        transform = { updates, locked -> updates to locked },
                    )
                        .distinctUntilChanged()
                        .onEach {
                            placed.forEach { (_, widget) ->
                                try {
                                    widget.updateAll(this)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    logcat(LogPriority.ERROR, e) { "Failed to update widget" }
                                }
                            }
                        }
                }
            }
            .flowOn(Dispatchers.IO)
            .launchIn(scope)
    }

    companion object {
        private val widgetChanges = MutableSharedFlow<Unit>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
            .also { it.tryEmit(Unit) }

        internal fun onPlacementChanged() {
            widgetChanges.tryEmit(Unit)
        }
    }
}
