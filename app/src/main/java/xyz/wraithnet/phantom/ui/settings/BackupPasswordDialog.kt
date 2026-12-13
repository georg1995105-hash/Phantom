package xyz.wraithnet.phantom.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import xyz.wraithnet.phantom.data.BackupProtection
import xyz.wraithnet.phantom.ui.home.tvFocusRing

internal class BackupPrompt(
    val create: Boolean,
    val retry: Boolean = false,
    val source: String? = null,
    val earlier: (() -> Unit)? = null,
    val submit: (CharArray) -> Unit,
)

@Composable
internal fun BackupPasswordDialog(prompt: BackupPrompt, dismiss: () -> Unit) {
    // Never place either password in a Bundle, disk preferences or a retained ViewModel.
    var password by remember(prompt) { mutableStateOf("") }
    var confirmation by remember(prompt) { mutableStateOf("") }
    val start = remember { FocusRequester() }
    val repeat = remember { FocusRequester() }
    val valid = password.length >= BackupProtection.MIN_LENGTH && password.isNotBlank() &&
        (!prompt.create || password == confirmation)
    fun submit() {
        if (!valid) return
        val chars = password.toCharArray()
        password = ""
        confirmation = ""
        dismiss()
        prompt.submit(chars)
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(if (prompt.create) "Защита резервной копии" else "Открыть резервную копию") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (prompt.create) Text("От 10 символов. Сохраните пароль отдельно. Без него восстановление невозможно.")
                prompt.source?.let { Text(it) }
                if (prompt.retry) Text("Неверный пароль или копия повреждена")
                @Composable
                fun field(value: String, onChange: (String) -> Unit, label: String, focus: FocusRequester, next: Boolean) {
                    OutlinedTextField(
                        value, onValueChange = { if (it.length <= BackupProtection.MAX_LENGTH) onChange(it) },
                        modifier = Modifier.fillMaxWidth().focusRequester(focus).tvFocusRing(),
                        label = { Text(label) }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password,
                            imeAction = if (next) ImeAction.Next else ImeAction.Done),
                        keyboardActions = KeyboardActions(onNext = { repeat.requestFocus() }, onDone = { submit() })
                    )
                }
                field(password, { password = it }, "Пароль", start, prompt.create)
                if (prompt.create) field(confirmation, { confirmation = it }, "Повторите пароль", repeat, false)
                if (confirmation.isNotEmpty() && password != confirmation) Text("Пароли не совпадают")
                prompt.earlier?.let { earlier ->
                    TextButton(onClick = { dismiss(); earlier() }, modifier = Modifier.tvFocusRing()) {
                        Text("Более ранняя копия")
                    }
                }
                LaunchedEffect(prompt) { start.requestFocus() }
            }
        },
        confirmButton = {
            TextButton(onClick = ::submit, enabled = valid, modifier = Modifier.tvFocusRing()) {
                Text(if (prompt.create) "Зашифровать" else "Открыть")
            }
        },
        dismissButton = {
            TextButton(onClick = dismiss, modifier = Modifier.tvFocusRing()) { Text("Отмена") }
        }
    )
}
