package xyz.wraithnet.phantom.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import xyz.wraithnet.phantom.ui.home.tvFocusRing
import xyz.wraithnet.phantom.ui.home.isTelevision
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import xyz.wraithnet.phantom.data.LatencyProbe

@Composable
fun PingSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var timeout by rememberSaveable { mutableFloatStateOf(LatencyProbe.timeoutMs(context) / 1000f) }
    var autoTuic by rememberSaveable { mutableStateOf(LatencyProbe.autoTuicEnabled(context)) }
    var smoothAuto by rememberSaveable { mutableStateOf(LatencyProbe.smoothAutoEnabled(context)) }
    var stallAuto by rememberSaveable { mutableStateOf(LatencyProbe.stallAutoEnabled(context)) }
    val tv = isTelevision()
    val tvScroll = Modifier.verticalScroll(rememberScrollState())
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    BackHandler { if (!saving) onBack() }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Row(Modifier.statusBarsPadding().fillMaxWidth().padding(8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack, enabled = !saving, modifier = Modifier.tvFocusRing()) { Icon(Icons.Default.ArrowBack, "Назад") }
                Text("Пинг серверов", style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold)
            }
        }
    ) { inset ->
        Column(
            Modifier.fillMaxSize().padding(inset).then(tvScroll).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(15.dp)
        ) {
            Text("Проверка пинга", fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
            Text(
                "Для Hysteria2, TUIC, XHTTP с HTTP/3 и mKCP измеряется время ответа HTTPS через туннель. Для TCP проверяется подключение к адресу сервера. В группе показан первый ответ основных узлов. Пинг TUIC можно запустить вручную.",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            HorizontalDivider()
            Row(
                if (tv) Modifier.fillMaxWidth().heightIn(min = 64.dp)
                    .tvFocusRing()
                    .toggleable(value = autoTuic, role = Role.Switch,
                        onValueChange = { autoTuic = it })
                    .padding(horizontal = 8.dp, vertical = 8.dp)
                else Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Автоматический пинг TUIC", fontWeight = FontWeight.SemiBold)
                    Text("Дополнительные сетевые запросы при просмотре серверов. По умолчанию выключено; ручная проверка остаётся доступной.",
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                val onTouchChange: (Boolean) -> Unit = { checked -> autoTuic = checked }
                Switch(checked = autoTuic,
                    onCheckedChange = if (tv) null else onTouchChange)
            }
            HorizontalDivider()
            Text("Тайм-аут: " + timeout.toInt() + " сек",
                fontWeight = FontWeight.SemiBold)
            if (tv) {
                // A TV remote has no drag gesture: one D-pad target per action.
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(
                        onClick = { timeout = (timeout - 1f).coerceAtLeast(2f) },
                        enabled = timeout > 2f,
                        modifier = Modifier.weight(1f).heightIn(min = 50.dp).tvFocusRing()
                    ) { Text("− 1 сек") }
                    OutlinedButton(
                        onClick = { timeout = (timeout + 1f).coerceAtMost(12f) },
                        enabled = timeout < 12f,
                        modifier = Modifier.weight(1f).heightIn(min = 50.dp).tvFocusRing()
                    ) { Text("+ 1 сек") }
                }
            } else {
                Slider(value = timeout, onValueChange = { timeout = it },
                    valueRange = 2f..12f, steps = 9)
            }
            HorizontalDivider()
            Row(
                Modifier.fillMaxWidth().heightIn(min = 60.dp).tvFocusRing()
                    .toggleable(value = smoothAuto, role = Role.Switch,
                        onValueChange = { smoothAuto = it }),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Автовыбор XHTTP по трём замерам", fontWeight = FontWeight.SemiBold)
                    Text("Для профиля с четырьмя входами. Учитывает разброс задержки и при переподключении в той же сети — скорость недавних загрузок. Переключение может занять больше времени.",
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = smoothAuto, onCheckedChange = null)
            }
            Row(
                Modifier.fillMaxWidth().heightIn(min = 60.dp).tvFocusRing()
                    .toggleable(value = stallAuto, role = Role.Switch, enabled = !saving,
                        onValueChange = { stallAuto = it }),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Резерв при зависании XHTTP", fontWeight = FontWeight.SemiBold)
                    Text("После двух неудачных проверок разрешить переход на «Автовыбор» в той же подписке. Страна выхода может измениться. Вернуться можно вручную.",
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = stallAuto, onCheckedChange = null)
            }
            message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = {
                    if (!saving) {
                        saving = true
                        val savedTimeout = timeout.toInt()
                        val savedAuto = autoTuic
                        val savedSmooth = smoothAuto
                        val savedStall = stallAuto
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) { LatencyProbe.configure(context, savedTimeout, savedAuto, savedSmooth, savedStall) }
                                android.widget.Toast.makeText(context, "Параметры пинга сохранены", android.widget.Toast.LENGTH_SHORT).show()
                                onBack()
                            } catch (cancel: CancellationException) { throw cancel }
                            catch (error: Exception) { message = error.message ?: "Не удалось сохранить параметры" }
                            finally { saving = false }
                        }
                    }
                },
                enabled = !saving,
                modifier = if (tv) Modifier.fillMaxWidth().heightIn(min = 50.dp)
                    .tvFocusRing() else Modifier.fillMaxWidth()
            ) { Text(if (saving) "Сохранение…" else "Сохранить") }
        }
    }
}
