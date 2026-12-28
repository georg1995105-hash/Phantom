package xyz.wraithnet.phantom.ui.home

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import xyz.wraithnet.phantom.data.CheckInterrupted
import xyz.wraithnet.phantom.data.CheckPath
import xyz.wraithnet.phantom.data.CheckPlan
import xyz.wraithnet.phantom.data.CheckReading
import xyz.wraithnet.phantom.data.CheckStep
import xyz.wraithnet.phantom.data.CheckTarget
import xyz.wraithnet.phantom.data.NetworkCheck

@Composable
internal fun NetworkCheckScreen(status: String, digest: String?, since: Long, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val visible = rememberUiVisible()
    // Leaving Settings, switching sessions or backgrounding discards this run and its consent.
    key(status, digest, since, visible) {
        if (visible) CheckContent(status, digest, since, onBack)
    }
}

@Composable
private fun CheckContent(status: String, digest: String?, since: Long, onBack: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val profile = status == "connected" && !digest.isNullOrBlank()
    val ready = profile || status == "disconnected"
    var direct by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    val running = job != null
    var readings by remember { mutableStateOf(emptyList<CheckReading>()) }
    var current by remember { mutableStateOf<CheckStep?>(null) }
    var note by remember { mutableStateOf("") }
    val steps = CheckPlan.steps(profile, direct)

    fun stop() {
        job?.cancel()
        job = null
        readings = emptyList()
        current = null
        note = "Проверка остановлена"
    }
    val lifecycle = LocalView.current.findViewTreeLifecycleOwner()?.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                if (job != null) stop()
                direct = false
                readings = emptyList()
                note = ""
            }
        }
        lifecycle?.addObserver(observer)
        onDispose {
            lifecycle?.removeObserver(observer)
            job?.cancel()
        }
    }
    fun start() {
        if ((!profile && !direct) || !ready || job != null || lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) != true) return
        val compare = direct
        val task = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = NetworkCheck.run(context, digest.takeIf { profile }, since, compare) { step, partial ->
                    withContext(Dispatchers.Main.immediate) {
                        readings = partial
                        current = step
                    }
                }
                readings = result
                note = "Ответов HTTPS 204: ${result.count { it.millis != null }} из ${result.size}"
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: CheckInterrupted) {
                readings = emptyList()
                note = "Сеть или профиль недоступны либо изменились. Повторите проверку."
            } catch (_: Exception) {
                readings = emptyList()
                note = "Проверка прервана. Попробуйте ещё раз."
            } finally {
                if (job === coroutineContext[Job]) {
                    current = null
                    job = null
                }
            }
        }
        readings = emptyList()
        note = ""
        job = task
        task.start()
    }

    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack, modifier = Modifier.tvFocusRing()) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад")
            }
            Text("Диагностика сети", style = MaterialTheme.typography.titleLarge)
        }
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(when {
                profile -> "Активный профиль • VPN подключён"
                ready -> "VPN отключён"
                else -> "Дождитесь подключения или отключения VPN"
            }, style = MaterialTheme.typography.titleMedium)
            Text("Время до ответа HTTPS от Google и Cloudflare. Профиль использует свои правила маршрутизации, включая исключения. Проверка не переключает сервер.",
                style = MaterialTheme.typography.bodyMedium)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Проверить напрямую", style = MaterialTheme.typography.titleSmall)
                    Text("Вне VPN. Сервисы увидят ваш обычный IP-адрес.",
                        style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = direct, enabled = !running && ready, onCheckedChange = {
                    direct = it
                    readings = emptyList()
                    note = ""
                }, modifier = Modifier.testTag("check-direct").tvFocusRing())
            }
            Button(enabled = ready && steps.isNotEmpty(), modifier = Modifier.fillMaxWidth().tvFocusRing(),
                onClick = {
                    if (job != null) stop() else start()
                }) {
                Text(when {
                    running -> "Остановить"
                    profile && direct -> "Сравнить маршруты"
                    profile -> "Проверить профиль"
                    else -> "Запустить проверку"
                })
            }
            if (running) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            if (note.isNotBlank()) Text(note, style = MaterialTheme.typography.titleSmall)
            for (target in CheckTarget.entries) {
                if (steps.isNotEmpty()) Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(target.label, style = MaterialTheme.typography.titleMedium)
                        for (step in steps.filter { it.target == target }) {
                            val reading = readings.firstOrNull { it.step == step }
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(if (step.path == CheckPath.PROFILE) "Профиль" else "Напрямую",
                                    modifier = Modifier.weight(1f))
                                Text(when {
                                    current == step -> "Проверка…"
                                    reading == null -> "—"
                                    reading.millis == null -> "Нет HTTP 204"
                                    else -> "${reading.millis} мс"
                                }, style = MaterialTheme.typography.titleSmall)
                            }
                        }
                    }
                }
            }
            Text("Меньше миллисекунд — быстрее ответ. Отсутствие HTTP 204 у одного сервиса не означает обрыв VPN. Результаты не сохраняются.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
