package io.stashapp.android.core.ui.window

import android.app.Activity
import android.content.pm.ActivityInfo
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

val LocalWindowPolicy =
    staticCompositionLocalOf<WindowPolicy> {
        error("No WindowPolicy provided — wrap content in ProvideWindowPolicy")
    }

/** Creates the [WindowPolicy] for [activity] and makes it available to the content below. */
@Composable
fun ProvideWindowPolicy(
    activity: Activity,
    content: @Composable () -> Unit,
) {
    val policy = remember(activity) { WindowPolicy { activity.applyWindowState(it) } }
    CompositionLocalProvider(LocalWindowPolicy provides policy, content = content)
}

/** Holds [request] against the window for as long as the caller stays composed. */
@Composable
fun WindowRequestEffect(request: WindowRequest) {
    val policy = LocalWindowPolicy.current
    val key = remember { Any() }
    SideEffect { policy.put(key, request) }
    DisposableEffect(policy, key) { onDispose { policy.remove(key) } }
}

private fun Activity.applyWindowState(state: WindowState) {
    requestedOrientation =
        when (state.orientation) {
            Orientation.Unspecified -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            Orientation.Landscape -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            Orientation.LockedToCurrent -> ActivityInfo.SCREEN_ORIENTATION_LOCKED
        }
    if (state.keepScreenOn) {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    } else {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    WindowCompat.getInsetsController(window, window.decorView).apply {
        if (state.immersive) {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        } else {
            show(WindowInsetsCompat.Type.systemBars())
        }
    }
}
