package xyz.wraithnet.phantom.ui.home

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.wraithnet.phantom.data.PersonalOta

@Composable
internal fun PersonalOtaDialog(onDismiss: () -> Unit, onEnabled: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Личная бета") },
        text = {
            OutlinedTextField(
                value = code, onValueChange = { code = it.trim().take(33); failed = false },
                singleLine = true, enabled = !busy, label = { Text("Код доступа") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = PasswordVisualTransformation(), isError = failed,
                supportingText = { if (failed) Text("Проверьте код и соединение. Доступ не подключён.") }
            )
        },
        confirmButton = {
            TextButton(enabled = !busy && PersonalOta.valid(code), onClick = {
                busy = true
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { PersonalOta.activate(context, code) }
                        code = ""
                        onEnabled()
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        failed = true
                    } finally {
                        busy = false
                    }
                }
            }) { Text(if (busy) "Проверка…" else "Включить") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("Отмена") } }
    )
}
