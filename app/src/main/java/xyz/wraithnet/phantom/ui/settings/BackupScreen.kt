package xyz.wraithnet.phantom.ui.settings

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.net.Uri
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.SaveAlt
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import xyz.wraithnet.phantom.ui.home.tvFocusRing
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.wraithnet.phantom.data.BackupPasswordRequired
import xyz.wraithnet.phantom.data.PhantomBackup
import xyz.wraithnet.phantom.data.TvBackupFiles
import xyz.wraithnet.phantom.ui.home.isTelevision

private class BackupActions(private val context: Context, private val scope: CoroutineScope) {
    var busy by mutableStateOf(false)
    var feedback by mutableStateOf<String?>(null)
    var preview by mutableStateOf<TvBackupFiles.Preview?>(null)
    var prompt by mutableStateOf<BackupPrompt?>(null)

    fun save(uri: Uri? = null) {
        prompt = BackupPrompt(create = true) { password ->
            busy = true
            feedback = null
            scope.launch {
                try {
                    feedback = "Сохранено: " + withContext(Dispatchers.IO) {
                        if (uri == null) TvBackupFiles.export(context, password)
                        else TvBackupFiles.exportDocument(context, uri, password)
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    feedback = "Запись и проверка ZIP не завершены. Не удаляйте приложение. Выберите другой файл."
                } finally {
                    password.fill('\u0000')
                    busy = false
                }
            }
        }
    }

    fun open(uri: Uri? = null, password: CharArray? = null, after: String? = null,
        selected: TvBackupFiles.Candidate? = null, hasOlder: Boolean = false) {
        busy = true
        feedback = null
        scope.launch {
            try {
                preview = withContext(Dispatchers.IO) {
                    when {
                        uri != null -> TvBackupFiles.importDocument(context, uri, password)
                        selected != null -> TvBackupFiles.newest(listOf(selected), password).copy(hasOlder = hasOlder)
                        else -> TvBackupFiles.findNewest(context, after = after)
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (required: BackupPasswordRequired) {
                val candidate = selected ?: required.candidate
                val older = hasOlder || required.hasOlder
                prompt = BackupPrompt(create = false, retry = required.retry, source = candidate?.source,
                    earlier = if (older && candidate != null) ({ open(after = candidate.source) }) else null
                ) { open(uri, it, selected = candidate, hasOlder = older) }
            } catch (_: Exception) {
                feedback = if (uri == null) "Копия недоступна. Нажмите «Выбрать файл» и откройте ZIP в Загрузки/Phantom или на USB."
                    else "Архив повреждён или недоступен. Выберите другой ZIP или прежнюю копию JSON."
            } finally {
                password?.fill('\u0000')
                busy = false
            }
        }
    }
}

/** User-controlled, local archive; never uploads credentials or runs an imported profile. */
@Composable
fun BackupScreen(onBack: () -> Unit, onRestored: () -> Unit, allowUnreadableRecovery: Boolean = false) {
    if (isTelevision()) {
        TvBackupScreen(onBack, onRestored, allowUnreadableRecovery)
        return
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val actions = remember(context, scope) { BackupActions(context, scope) }
    var busy by actions::busy
    var feedback by actions::feedback
    var pending by actions::preview
    actions.prompt?.let { BackupPasswordDialog(it) { actions.prompt = null } }

    val export = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri -> if (uri != null) actions.save(uri) }

    val import = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) actions.open(uri) }

    BackHandler(enabled = pending == null) { if (!busy) onBack() }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Row(
                Modifier.fillMaxWidth().statusBarsPadding()
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack, enabled = !busy, modifier = Modifier.tvFocusRing()) {
                    Icon(Icons.Default.ArrowBack, "Назад")
                }
                Spacer(Modifier.width(8.dp))
                Text("Резервная копия", style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold)
            }
        }
    ) { inner ->
        LazyColumn(
            Modifier.fillMaxSize().padding(inner),
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                Text("Перенос Phantom на другое устройство или восстановление после переустановки.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            item {
                Card(
                    shape = RoundedCornerShape(19.dp),
                    border = BorderStroke(1.dp,
                        MaterialTheme.colorScheme.outline.copy(alpha = .45f)),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    if (!allowUnreadableRecovery) Row(Modifier.fillMaxWidth().tvFocusRing().clickable(enabled = !busy) {
                        try { export.launch(TvBackupFiles.filename()) }
                        catch (_: ActivityNotFoundException) { feedback = "Установите файловый менеджер с поддержкой выбора документов" }
                    }.padding(horizontal = 17.dp, vertical = 19.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.SaveAlt, null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(15.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Сохранить резервную копию", fontWeight = FontWeight.SemiBold)
                            Text("Подписки, серверы, ключи и настройки",
                                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Icon(Icons.Default.ChevronRight, null)
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = .24f))
                    Row(Modifier.fillMaxWidth().tvFocusRing().clickable(enabled = !busy) {
                        try { import.launch(arrayOf("application/zip", "application/json", "text/plain", "*/*")) }
                        catch (_: ActivityNotFoundException) { feedback = "Установите файловый менеджер с поддержкой выбора документов" }
                    }.padding(horizontal = 17.dp, vertical = 19.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.FileOpen, null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(15.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Восстановить из файла", fontWeight = FontWeight.SemiBold)
                            Text("Проверить архив перед добавлением подписок",
                                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Icon(Icons.Default.ChevronRight, null)
                    }
                }
            }
            item {
                Text("Копия содержит приватные ссылки и ключи подключения, а также ID клиента. " +
                    "Новые копии зашифрованы паролем. Старые ZIP и JSON не защищены. " +
                    (if (allowUnreadableRecovery) "Повреждённые локальные данные будут сохранены отдельно; подписки восстановятся из выбранного архива. " else "Восстановление объединяет подписки с существующими; ") +
                    "одноимённые записи заменяются и возвращаются сохранённые настройки. " +
                    "Текущий VPN должен быть отключён.",
                    style = MaterialTheme.typography.bodySmall,
                    lineHeight = 19.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                feedback?.let {
                    Spacer(Modifier.height(14.dp))
                    Text(it, color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.bodyMedium)
                }
                if (busy) {
                    Spacer(Modifier.height(12.dp))
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        }
    }

    pending?.let { preview ->
        val snapshot = preview.snapshot
        AlertDialog(
            onDismissRequest = { pending = null },
            containerColor = MaterialTheme.colorScheme.surface,
            tonalElevation = 0.dp,
            shape = RoundedCornerShape(24.dp),
            title = { Text("Восстановить резервную копию?") },
            text = {
                Text("В архиве подписок: ${snapshot.count}, серверов: ${snapshot.serverCount}. " +
                    (if (allowUnreadableRecovery) "Нечитаемые локальные копии будут сохранены отдельно. Подписки восстановятся из архива, " else "Новые подписки будут добавлены, совпадающие обновлены, ") +
                    "а сохранённые настройки заменят текущие. " +
                    "Функции подключения сами не включатся.")
            },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    pending = null
                    scope.launch {
                        busy = true
                        try {
                            val count = withContext(Dispatchers.IO) {
                                PhantomBackup.restore(context, snapshot, recoverUnreadableStore = allowUnreadableRecovery)
                            }
                            feedback = "Восстановлено подписок: $count"
                            onRestored()
                        } catch (e: Exception) {
                            feedback = e.message ?: "Восстановление не удалось"
                        } finally {
                            busy = false
                        }
                    }
                }) { Text("Восстановить") }
            },
            dismissButton = {
                TextButton(onClick = { pending = null }) { Text("Отмена") }
            }
        )
    }
}


/**
 * Remote-first backup page. Android TV often has no DocumentsUI at all;
 * attempting ACTION_CREATE_DOCUMENT or ACTION_OPEN_DOCUMENT can close the
 * application or leave the user on an unusable system screen.
 *
 * Downloads is public storage. Exports must be encrypted and checked.
 * Import only PREPARES a snapshot; restore needs confirmation.
 */
@Composable
private fun TvBackupScreen(onBack: () -> Unit, onRestored: () -> Unit, allowUnreadableRecovery: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val actions = remember(context, scope) { BackupActions(context, scope) }
    var busy by actions::busy
    var feedback by actions::feedback
    var pending by actions::preview
    actions.prompt?.let { BackupPasswordDialog(it) { actions.prompt = null } }

    val storagePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted[Manifest.permission.WRITE_EXTERNAL_STORAGE] == true) actions.save()
        else feedback = "Разрешение не предоставлено. Сохраните копию через выбор файла."
    }
    val readPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) actions.open()
        else feedback = "Нет доступа к Загрузкам. Нажмите «Выбрать файл» и укажите архив вручную."
    }
    val chooseExport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) actions.save(uri)
    }
    fun openArchive(uri: Uri?) {
        if (uri != null) actions.open(uri)
    }
    val chooseImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument(), ::openArchive)
    val chooseContent = rememberLauncherForActivityResult(ActivityResultContracts.GetContent(), ::openArchive)
    fun chooseFile() {
        try {
            chooseImport.launch(arrayOf("*/*"))
        } catch (_: Exception) {
            try { chooseContent.launch("*/*") }
            catch (_: Exception) {
                feedback = "На этом ТВ нет выбора документов. Установите файловый менеджер с функцией выбора файла."
            }
        }
    }

    BackHandler(enabled = pending == null) { if (!busy) onBack() }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack, enabled = !busy, modifier = Modifier.tvFocusRing()) {
                    Icon(Icons.Default.ArrowBack, "К настройкам")
                }
                Spacer(Modifier.width(10.dp))
                Text("Резервная копия", style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold)
            }
        }
    ) { inner ->
        Column(
            Modifier.fillMaxSize().padding(inner).verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("После переустановки нажмите «Выбрать файл» и откройте ZIP в Загрузки/Phantom или на USB.",
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            feedback?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
            if (!allowUnreadableRecovery) Button(
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).tvFocusRing(),
                onClick = {
                    if (Build.VERSION.SDK_INT <= 28 && context.checkSelfPermission(
                            Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                        storagePermission.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE))
                    } else actions.save()
                }
            ) {
                Icon(Icons.Default.SaveAlt, null)
                Spacer(Modifier.width(10.dp))
                Text("Сохранить резервную копию")
            }
            OutlinedButton(
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).tvFocusRing(),
                onClick = {
                    if (Build.VERSION.SDK_INT <= 28 && context.checkSelfPermission(
                            Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                        readPermission.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
                    } else actions.open()
                }
            ) {
                Icon(Icons.Default.FileOpen, null)
                Spacer(Modifier.width(10.dp))
                Text("Восстановить из файла")
            }
            OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).tvFocusRing(),
                onClick = ::chooseFile) { Text("Выбрать файл") }
            if (!allowUnreadableRecovery) OutlinedButton(enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).tvFocusRing(), onClick = {
                    try { chooseExport.launch(TvBackupFiles.filename()) }
                    catch (_: Exception) { feedback = "На этом ТВ нет выбора документов. Используйте «Сохранить резервную копию»." }
                }) { Text("Сохранить в выбранный файл") }
            Text(
                "«Восстановить из файла» ищет доступную копию с подписками. Android может скрыть старые архивы от автоматического поиска. " +
                    "Перед восстановлением отключите VPN. Новые копии зашифрованы паролем. Старые ZIP и JSON не защищены.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                lineHeight = 19.sp
            )
        }
    }
    pending?.let { preview ->
        val snapshot = preview.snapshot
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("Восстановить резервную копию?") },
            text = {
                Text("${preview.source}\nПодписок: ${snapshot.count}, серверов: ${snapshot.serverCount}. " +
                    (if (preview.skipped) "Более новые копии недоступны, повреждены или не содержат подписок. " else "") +
                    (if (snapshot.count == 0) "Восстановятся только настройки. " else "") +
                    (if (allowUnreadableRecovery) "Нечитаемые локальные копии сохранятся отдельно. " else "Новые подписки будут добавлены, совпадающие обновлены. ") +
                    "Настройки восстановятся. VPN не включится.", Modifier.verticalScroll(rememberScrollState()))
            },
            confirmButton = {
                TextButton(
                    modifier = Modifier.tvFocusRing(),
                    enabled = !busy && (!allowUnreadableRecovery || snapshot.count > 0),
                    onClick = {
                        pending = null
                        scope.launch {
                            busy = true
                            try {
                                val count = withContext(Dispatchers.IO) {
                                    PhantomBackup.restore(context, snapshot, recoverUnreadableStore = allowUnreadableRecovery)
                                }
                                feedback = "Восстановлено подписок: $count"
                                onRestored()
                            } catch (error: Exception) {
                                feedback = error.message ?: "Не удалось восстановить копию"
                            } finally {
                                busy = false
                            }
                        }
                    }
                ) { Text("Восстановить") }
            },
            dismissButton = {
                if (preview.hasOlder) TextButton(
                    modifier = Modifier.tvFocusRing(),
                    enabled = !busy,
                    onClick = {
                        pending = null
                        actions.open(after = preview.source)
                    }
                ) { Text("Более ранняя копия") }
                TextButton(
                    modifier = Modifier.tvFocusRing(),
                    onClick = { pending = null }
                ) { Text("Отмена") }
            }
        )
    }
}
