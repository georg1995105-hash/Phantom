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
import androidx.compose.material.icons.filled.InfoOutline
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
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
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
    serverLabel: String,
    connectedSinceElapsed: Long,
    fallbackSeconds: Long,
    toggle: () -> Unit,
    error: (() -> Unit)?,
) {
    val scheme = MaterialTheme.colorScheme
    val isDark = scheme.background.luminance() < 0.5f
    val connected = status == "connected"
    val busy = status == "starting"
    val degraded = status == "degraded"
    val accent by animateColorAsState(
        targetValue = when {
            connected -> Color(0xFF63DDA0)
            busy -> Color(0xFF8DAED0)
            degraded -> Color(0xFFEAC077)
            else -> Color(0xFFE67E88)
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
    val fill = if (isDark) Brush.horizontalGradient(
        listOf(Color(0xFF202B36), Color(0xFF222A36), Color(0xFF202733))
    ) else Brush.horizontalGradient(listOf(scheme.surface, scheme.surfaceVariant))
    val edge = if (isDark) Color(0xFF465261) else scheme.outline
    val fg = if (isDark) Color(0xFFE6EDF4) else scheme.onSurface
    val muted = if (isDark) Color(0xFFA4B6C5) else scheme.onSurfaceVariant
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp)
            .clip(shape).background(fill).border(1.dp, edge, shape)
            .testTag("phantom-carbon-card")
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 50.dp)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val tileShape = RoundedCornerShape(9.dp)
            Box(
                Modifier.size(30.dp).clip(tileShape)
                    .background(if (isDark) Color(0xFF33434F) else scheme.primaryContainer)
                    .border(1.dp, edge.copy(alpha = .46f), tileShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    connectionSubscriptionMonogram(subscriptionLabel),
                    color = if (isDark) Color(0xFFBDD3E2) else scheme.onPrimaryContainer,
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
                    connectedSinceElapsed, fallbackSeconds, 20.sp, fg,
                    fontFamily = FontFamily.Monospace,
                )
            } else {
                Text(
                    "00:00:00", color = fg, fontSize = 20.sp,
                    fontFamily = FontFamily.Monospace, maxLines = 1,
                )
            }
        }
        Box(
            Modifier.fillMaxWidth().height(1.dp)
                .background(edge.copy(alpha = if (isDark) .48f else .3f))
        )
        Row(
            Modifier.fillMaxWidth().heightIn(min = 88.dp)
                .padding(start = 19.dp, end = 19.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        label,
                        modifier = Modifier.weight(1f, fill = false).testTag("phantom-carbon-status"),
                        color = fg,
                        fontSize = 26.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (error != null) {
                        IconButton(
                            onClick = error,
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(Icons.Default.InfoOutline, "Причина ошибки",
                                tint = muted, modifier = Modifier.size(18.dp))
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    serverLabel,
                    color = muted,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("phantom-carbon-server"),
                )
            }
            Spacer(Modifier.width(12.dp))
            Box(
                Modifier.size(72.dp).clip(CircleShape)
                    .background(Brush.verticalGradient(listOf(Color(0xFF2C3640), Color(0xFF0D141B))))
                    .border(1.dp, if (isDark) Color(0xFF455361) else edge, CircleShape)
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
                    Modifier.size(62.dp).border(2.dp, accent, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Default.PowerSettingsNew, null,
                        Modifier.size(36.dp).testTag("phone-power-icon"),
                        tint = accent,
                    )
                }
                if (busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(70.dp),
                        color = accent, strokeWidth = 2.dp,
                    )
                }
            }
        }
    }
}
