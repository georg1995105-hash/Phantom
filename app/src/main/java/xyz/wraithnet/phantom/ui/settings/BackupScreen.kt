package xyz.wraithnet.phantom.ui.settings

import android.Manifest
import android.content.ActivityNotFoundException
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.wraithnet.phantom.data.ConfigurationFiles
import xyz.wraithnet.phantom.data.PhantomBackup
import xyz.wraithnet.phantom.data.TvBackupFiles
import xyz.wraithnet.phantom.ui.home.isTelevision
import java.io.InputStreamReader

/** User-controlled, local archive; never uploads credentials or runs an imported profile. */
@Composable
fun BackupScreen(onBack: () -> Unit, onRestored: () -> Unit, allowUnreadableRecovery: Boolean = false) {
    if (isTelevision()) {
        TvBackupScreen(onBack, onRestored, allowUnreadableRecovery)
        return
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<PhantomBackup.Snapshot?>(null) }

    val export = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                busy = true
                try {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openOutputStream(uri, "wt")?.use { output ->
                            PhantomBackup.write(context, output)
                        } ?: error("Не удалось записать файл")
                    }
                    feedback = "Резервная копия сохранена"
                } catch (e: Exception) {
                    feedback = e.message ?: "Не удалось сохранить резервную копию"
                } finally {
                    busy = false
                }
            }
        }
    }

    val import = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                busy = true
                try {
                    val snapshot = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            PhantomBackup.read(input)
                        } ?: error("Не удалось открыть файл")
                    }
                    pending = snapshot
                } catch (e: Exception) {
                    feedback = e.message ?: "Не удалось прочитать резервную копию"
                } finally {
                    busy = false
                }
            }
        }
    }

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
                    Row(Modifier.fillMaxWidth().tvFocusRing().clickable(enabled = !busy) {
                        try { export.launch("phantom-backup.zip") }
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
                    "Файл не шифруется — сохраняйте его только в надёжном месте. " +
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

    pending?.let { snapshot ->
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
 * Downloads is public storage, so the original plain-JSON privacy warning
 * still applies. Import only PREPARES a snapshot; restore needs confirmation.
 */
@Composable
private fun TvBackupScreen(onBack: () -> Unit, onRestored: () -> Unit, allowUnreadableRecovery: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<PhantomBackup.Snapshot?>(null) }

    fun exportPublic() {
        scope.launch {
            busy = true
            try { feedback = "Сохранено: " + withContext(Dispatchers.IO) { TvBackupFiles.export(context) } }
            catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { feedback = error.message ?: "Не удалось сохранить резервную копию. Выберите файл." }
            finally { busy = false }
        }
    }
    val storagePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted[Manifest.permission.WRITE_EXTERNAL_STORAGE] == true) exportPublic()
        else feedback = "Разрешение не предоставлено. Сохраните копию через выбор файла."
    }
    val chooseExport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) scope.launch {
            busy = true
            try {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri, "wt")?.use { PhantomBackup.write(context, it) }
                        ?: error("Не удалось открыть файл для записи")
                }
                feedback = "Резервная копия сохранена в выбранном файле"
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { feedback = error.message ?: "Не удалось сохранить копию" }
            finally { busy = false }
        }
    }
    val chooseImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            busy = true
            try {
                pending = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { PhantomBackup.read(it) }
                        ?: error("Не удалось открыть файл")
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { feedback = error.message ?: "Не удалось открыть копию" }
            finally { busy = false }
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
            Text("Сохранение и восстановление подписок и настроек на телевизоре.",
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).tvFocusRing(),
                onClick = {
                    if (Build.VERSION.SDK_INT <= 28 && context.checkSelfPermission(
                            Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                        storagePermission.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE))
                    } else exportPublic()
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
                    scope.launch {
                        busy = true
                        try {
                            pending = withContext(Dispatchers.IO) {
                                TvBackupFiles.importNewest(context)
                            }
                            feedback = null
                        } catch (error: Exception) {
                            feedback = error.message ?: "Не удалось открыть резервную копию"
                        } finally {
                            busy = false
                        }
                    }
                }
            ) {
                Icon(Icons.Default.FileOpen, null)
                Spacer(Modifier.width(10.dp))
                Text("Восстановить из файла")
            }
            OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).tvFocusRing(), onClick = {
                try { chooseExport.launch("phantom-backup.zip") }
                catch (_: ActivityNotFoundException) { feedback = "На этом TV нет выбора документов. Используйте «Сохранить резервную копию» в Загрузки." }
            }) { Text("Сохранить в выбранный файл") }
            OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).tvFocusRing(), onClick = {
                try { chooseImport.launch(arrayOf("application/zip", "application/json", "text/plain", "*/*")) }
                catch (_: ActivityNotFoundException) { feedback = "Для выбора архива с USB или после переустановки нужен файловый менеджер с поддержкой документов." }
            }) { Text("Выбрать файл") }
            Text(
                "Копия содержит приватные ссылки, ключи и ID клиента. Архив не шифруется. " +
                    "Копия в Загрузки/Phantom или выбранной папке сохраняется после удаления приложения. " +
                    "После переустановки используйте «Выбрать файл». Перед восстановлением отключите VPN.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                lineHeight = 19.sp
            )
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            feedback?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
        }
    }
    pending?.let { snapshot ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("Восстановить резервную копию?") },
            text = {
                Text("Подписок: ${snapshot.count}, серверов: ${snapshot.serverCount}. " +
                    (if (allowUnreadableRecovery) "Нечитаемые локальные копии сохранятся отдельно. " else "Новые будут добавлены, совпадающие обновлены. ") +
                    "Настройки восстановятся. VPN не включится.")
            },
            confirmButton = {
                TextButton(
                    modifier = Modifier.tvFocusRing(),
                    enabled = !busy,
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
                TextButton(
                    modifier = Modifier.tvFocusRing(),
                    onClick = { pending = null }
                ) { Text("Отмена") }
            }
        )
    }
}
