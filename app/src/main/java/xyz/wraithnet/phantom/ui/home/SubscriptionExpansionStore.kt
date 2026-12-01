package xyz.wraithnet.phantom.ui.home

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext

/**
 * Keeps each subscription's expanded/collapsed server state across process
 * restarts, app updates, phone/tablet rotation and Android TV navigation.
 *
 * An unset key preserves the former form-factor default: the selected group
 * on phones and all groups on wide tablet/TV. Only explicit user toggles are
 * saved. It never persists a subscription URL or a server configuration.
 */
internal class SubscriptionExpansionStore(context: Context) {
    private val prefs: SharedPreferences = context.applicationContext.getSharedPreferences(
        "phantom_preferences", Context.MODE_PRIVATE
    )
    private val live = mutableStateMapOf<String, Boolean>()

    fun isExpanded(subscriptionId: String, defaultExpanded: Boolean): Boolean =
        live[subscriptionId] ?: prefs.getBoolean(preferenceKey(subscriptionId), defaultExpanded)

    fun setExpanded(subscriptionId: String, expanded: Boolean) {
        live[subscriptionId] = expanded
        prefs.edit().putBoolean(preferenceKey(subscriptionId), expanded).apply()
    }

    fun setAllExpanded(subscriptionIds: List<String>, expanded: Boolean) {
        val editor = prefs.edit()
        subscriptionIds.forEach { id ->
            live[id] = expanded
            editor.putBoolean(preferenceKey(id), expanded)
        }
        editor.apply()
    }

    companion object {
        private const val PREFIX = "subscription_server_expanded_v1:"

        internal fun preferenceKey(subscriptionId: String): String = PREFIX + subscriptionId
    }
}

@Composable
internal fun rememberSubscriptionExpansionStore(): SubscriptionExpansionStore {
    val context = LocalContext.current.applicationContext
    return remember(context) { SubscriptionExpansionStore(context) }
}

/** The control keeps its height when the last expanded group is collapsed. */
@Composable
internal fun SubscriptionExpansionToggle(
    expansion: SubscriptionExpansionStore,
    subscriptionIds: List<String>,
    defaultExpanded: (String) -> Boolean,
) {
    val tv = isTelevision()
    val anyExpanded = subscriptionIds.any { expansion.isExpanded(it, defaultExpanded(it)) }
    Row(Modifier.fillMaxWidth().height(if (tv) 48.dp else 40.dp), horizontalArrangement = Arrangement.End) {
        TextButton(onClick = { expansion.setAllExpanded(subscriptionIds, !anyExpanded) },
            modifier = Modifier.tvFocusRing()) {
            Text(if (anyExpanded) "Скрыть все" else "Развернуть все", fontSize = if (tv) 14.sp else 12.sp)
        }
    }
}
