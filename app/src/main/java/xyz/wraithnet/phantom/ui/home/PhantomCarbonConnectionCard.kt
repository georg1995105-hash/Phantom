package xyz.wraithnet.phantom.ui.home

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** A monogram from the imported title; do not pretend another provider is Phantom. */
internal fun connectionSubscriptionMonogram(title: String): String =
    title.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "•"

/** Stable geometry for both states, using the active VPN's real owner and profile. */
@Composable
internal fun PhantomCarbonConnectionCard(
    status: String,
    subscriptionLabel: String,
    connectedSinceElapsed: Long,
    fallbackSeconds: Long,
    toggle: () -> Unit,
    error: (() -> Unit)?,
) {
    val scheme = MaterialTheme.colorScheme
    // Preserve ordinary Carbon typography; keep both rows legible with Android's
    // enlarged accessibility font scale rather than compressing the whole card.
    val enlargedFonts = LocalDensity.current.fontScale >= 1.4f
    val timerTextSize = if (enlargedFonts) 17.sp else 20.sp
    val statusTextSize = if (enlargedFonts) 15.sp else 16.sp
    val lightPalette = scheme.background.luminance() > .5f
    val connected = status == "connected"
    val busy = status == "starting"
    val degraded = status == "degraded"
    val accent by animateColorAsState(
        targetValue = when {
            connected -> if (lightPalette) Color(0xFF126B48) else Color(0xFF63DDA0)
            busy -> scheme.primary
            degraded -> scheme.tertiary
            else -> if (lightPalette) Color(0xFFA52D3C) else Color(0xFFE67E88)
        },
        animationSpec = tween(260),
        label = "carbon power state",
    )
    val label = when (status) {
        "connected" -> "Подключено"
        "starting" -> "Подключение…"
        "degraded" -> vpnVerificationLabel(error != null)
        "error" -> "Ошибка подключения"
        else -> "Отключено"
    }
    val shape = RoundedCornerShape(24.dp)
    // Carbon is a distinct card, not a second fixed blue theme. Every shade
    // comes from the same material palette as its subscription below.
    val fill = Brush.horizontalGradient(listOf(
        lerp(scheme.surface, scheme.background, .14f),
        scheme.surface,
        lerp(scheme.surface, scheme.background, .08f),
    ))
    val edge = scheme.outline
    val fg = scheme.onSurface
    val muted = scheme.onSurfaceVariant
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 3.dp)
            .clip(shape).background(fill).border(1.dp, edge, shape)
            .testTag("phantom-carbon-card")
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 46.dp)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val tileShape = RoundedCornerShape(9.dp)
            Box(
                Modifier.size(30.dp).clip(tileShape)
                    .background(scheme.surfaceVariant)
                    .border(1.dp, edge.copy(alpha = .46f), tileShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    connectionSubscriptionMonogram(subscriptionLabel),
                    color = scheme.onSurface,
                    fontWeight = FontWeight.Bold,
                    fontSize = 17.sp,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.width(10.dp))
            Text(
                subscriptionLabel,
                Modifier.weight(1f).testTag("phantom-carbon-subscription"),
                color = fg,
                fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.width(8.dp))
            if (connected || degraded) {
                ConnectionTimer(
                    connectedSinceElapsed, fallbackSeconds, timerTextSize, fg,
                    fontFamily = FontFamily.Monospace,
                )
            } else {
                Text(
                    "00:00:00", color = fg, fontSize = timerTextSize,
                    fontFamily = FontFamily.Monospace, maxLines = 1,
                )
            }
        }
        Box(
            Modifier.fillMaxWidth().height(1.dp)
                .background(edge.copy(alpha = .46f))
        )
        Row(
            Modifier.fillMaxWidth().heightIn(min = 72.dp)
                .padding(start = 19.dp, end = 19.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    label,
                    modifier = Modifier.weight(1f).testTag("phantom-carbon-status"),
                    color = fg,
                    fontSize = statusTextSize,
                    lineHeight = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    // These are short, fixed status labels. Let narrow screens
                    // and accessibility fonts wrap the complete message.
                    overflow = TextOverflow.Clip,
                )
                if (error != null) {
                    IconButton(onClick = error, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Default.Info, "Причина ошибки",
                            tint = muted, modifier = Modifier.size(18.dp))
                    }
                }
            }
            Spacer(Modifier.width(12.dp))
            Box(
                Modifier.size(56.dp).clip(CircleShape)
                    .background(Brush.verticalGradient(listOf(
                        lerp(scheme.surfaceVariant, scheme.surface, .48f),
                        lerp(scheme.surface, scheme.background, .38f),
                    )))
                    .border(1.dp, edge, CircleShape)
                    .clickable(role = Role.Button, onClick = toggle)
                    .semantics {
                        contentDescription = when {
                            busy -> "Отменить подключение"
                            connected || degraded -> "Отключить VPN"
                            else -> "Подключить VPN"
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(50.dp).border(2.dp, accent, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Default.PowerSettingsNew, null,
                        Modifier.size(30.dp).testTag("phone-power-icon"),
                        tint = accent,
                    )
                }
                if (busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(54.dp),
                        color = accent, strokeWidth = 2.dp,
                    )
                }
            }
        }
    }
}
