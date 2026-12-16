package coredevices.coreapp.automation

import io.rebble.libpebblecommon.connection.LibPebble
import io.rebble.libpebblecommon.connection.PebbleDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Watches snapshot for synchronous callers (binder calls, libpebble3 hooks). Null until known watches have loaded. */
class BridgeWatches(private val libPebble: LibPebble, private val scope: CoroutineScope) {
    // Created on first use; Eagerly because plain .value reads do not count as subscribers.
    val current: StateFlow<List<PebbleDevice>?> by lazy {
        libPebble.watches.stateIn(scope, SharingStarted.Eagerly, null)
    }
}

/** For suspending callers: the known watches, or empty if they have not loaded within [timeout]. */
suspend fun LibPebble.loadedWatches(timeout: Duration = 2.seconds): List<PebbleDevice> =
    withTimeoutOrNull(timeout) { watches.first() }.orEmpty()
