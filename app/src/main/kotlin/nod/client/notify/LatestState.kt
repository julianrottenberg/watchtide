package nod.client.notify

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import nod.client.model.AppState

/** Nod's state as the app was just told, and how often a server had been left by then. */
class KnownState(val state: AppState, val cleared: Int)

/**
 * While the app is on the screen it listens to Nod and asks for the state after every change. The service
 * that posts the notifications would do the same a second time. So it stops listening for that while and
 * takes the app's answers from here. Only the newest one is kept, and none after the app has left.
 */
internal class LatestState {
    private val lock = Any()
    private val watched = MutableStateFlow(false)
    private val newest = MutableStateFlow<KnownState?>(null)

    /** Whether the app is on the screen and keeps itself up to date. */
    val watching: StateFlow<Boolean> get() = watched
    val answers: StateFlow<KnownState?> get() = newest

    fun watch(on: Boolean) = synchronized(lock) {
        if (!on) newest.value = null
        watched.value = on
    }

    /** [cleared] is from before the request, so the answer of a server that was left meanwhile is known as such. */
    fun put(state: AppState, cleared: Int) = synchronized(lock) {
        if (watched.value) newest.value = KnownState(state, cleared)
    }

    companion object {
        val shared = LatestState()
    }
}
