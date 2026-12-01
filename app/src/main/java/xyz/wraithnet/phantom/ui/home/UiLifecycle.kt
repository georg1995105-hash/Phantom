package xyz.wraithnet.phantom.ui.home

import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.TextUnit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import android.os.SystemClock
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import xyz.wraithnet.phantom.data.ServerProfile
import java.util.Locale

/** Full provider JSON can be large; only a small fallback label is derived on Main. */
@Composable
internal fun rememberProtocolLabel(server: ServerProfile?, observedTransport: String? = null): String {
    if (server == null) return ""
    var label by remember(server.raw, server.scheme) { mutableStateOf(server.scheme.uppercase(Locale.ROOT)) }
    LaunchedEffect(server.raw, server.scheme) {
        label = withContext(Dispatchers.Default) { protocolLabel(server) }
    }
    val json = server.scheme.equals("xray", true) || server.scheme.equals("json", true)
    return if (json && !observedTransport.isNullOrBlank()) observedTransport else label
}

/** Visibility only gates passive presentation work, never a VPN or a user transaction. */
@Composable
internal fun rememberUiVisible(): Boolean {
    val view = LocalView.current
    var visible by remember(view) { mutableStateOf(false) }
    DisposableEffect(view) {
        val lifecycle = view.findViewTreeLifecycleOwner()?.lifecycle
        fun update() { visible = lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) == true }
        val observer = LifecycleEventObserver { _, _ -> update() }
        lifecycle?.addObserver(observer)
        update()
        onDispose { lifecycle?.removeObserver(observer) }
    }
    return visible
}

/** The ticking state is read only here; the entire server list need not recompose each second. */
@Composable
internal fun ConnectionTimer(connectedSinceElapsed: Long, fallbackSeconds: Long, fontSize: TextUnit,
    color: Color, fontFamily: FontFamily = FontFamily.Default) {
    val visible = rememberUiVisible()
    var seconds by remember(connectedSinceElapsed, fallbackSeconds) { mutableLongStateOf(fallbackSeconds) }
    LaunchedEffect(visible, connectedSinceElapsed) {
        if (!visible || connectedSinceElapsed <= 0L) return@LaunchedEffect
        while (true) {
            seconds = (SystemClock.elapsedRealtime() - connectedSinceElapsed).coerceAtLeast(0L) / 1000L
            delay(1000L)
        }
    }
    Text(String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60),
        fontSize = fontSize, color = color, fontFamily = fontFamily, maxLines = 1)
}
