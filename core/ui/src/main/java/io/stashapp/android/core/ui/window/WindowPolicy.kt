package io.stashapp.android.core.ui.window

/** How a screen wants the display oriented while it is showing. */
enum class Orientation {
    /** No preference: follow the system / manifest. */
    Unspecified,

    /** Sensor-driven landscape (either side). */
    Landscape,

    /** Hold whatever orientation the device is in right now. */
    LockedToCurrent,
}

/**
 * What one screen asks of the window while it is composed. Screens declare this via
 * [WindowRequestEffect]; they never read or restore window state themselves.
 */
data class WindowRequest(
    val orientation: Orientation = Orientation.Unspecified,
    val keepScreenOn: Boolean = false,
    val immersive: Boolean = false,
)

/** The resolved window state the [WindowPolicy] hands to its adapter. */
data class WindowState(
    val orientation: Orientation,
    val keepScreenOn: Boolean,
    val immersive: Boolean,
) {
    companion object {
        val Default = from(WindowRequest())

        fun from(request: WindowRequest) = WindowState(request.orientation, request.keepScreenOn, request.immersive)
    }
}

/**
 * Sole owner of window-wide state (orientation, keep-screen-on, system bars).
 *
 * Screens register a [WindowRequest] under their own key and remove only that key.
 * The newest live request wins; with none, the window returns to [WindowState.Default].
 * State is never derived from "what it was before", so overlapping screens (e.g. two
 * players during a navigation crossfade) cannot leave the window stuck.
 */
class WindowPolicy(
    private val apply: (WindowState) -> Unit,
) {
    // Insertion-ordered; re-putting an existing key keeps its original priority.
    private val requests = LinkedHashMap<Any, WindowRequest>()
    private var current: WindowState? = null

    init {
        resolve()
    }

    fun put(
        key: Any,
        request: WindowRequest,
    ) {
        requests[key] = request
        resolve()
    }

    fun remove(key: Any) {
        requests.remove(key)
        resolve()
    }

    private fun resolve() {
        val next = requests.values.lastOrNull()?.let(WindowState::from) ?: WindowState.Default
        if (next != current) {
            current = next
            apply(next)
        }
    }
}
