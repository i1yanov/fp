package su.diafilm.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import su.diafilm.app.BuildConfig
import su.diafilm.app.data.Graph
import su.diafilm.app.ui.theme.Dia

/** Настройки: адрес домашнего помощника «Диафильмы» для улучшения через AI. */
@Composable
fun SettingsScreen(onBack: () -> Unit) {
    var text by remember { mutableStateOf(Graph.prefs.aiServer) }
    var checking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    val scope = rememberCoroutineScope()

    fun saveAndCheck() {
        Graph.prefs.aiServer = text
        if (text.isBlank()) { result = true to "Адрес очищен: улучшение через AI выключено"; return }
        checking = true
        result = null
        scope.launch {
            val r = Graph.ai.check(text)
            checking = false
            result = r.fold(
                { true to "Помощник отвечает (версия ${it.version}, в очереди ${it.queue}, свободно на сервере ${it.freeMb / 1024} ГБ)" },
                { false to (it.message ?: "Сервер не отвечает") },
            )
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад") }
            Text("Настройки", style = MaterialTheme.typography.titleLarge, color = Dia.Cream)
        }
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp)
                .widthIn(max = 720.dp),
        ) {
            Text("Улучшение через AI на домашнем сервере", style = MaterialTheme.typography.titleMedium, color = Dia.Amber)
            Spacer(Modifier.height(6.dp))
            Text(
                "Сохранённый диафильм можно отправить на свой Linux-сервер, где работает помощник «Диафильмы»: " +
                    "он улучшит кадры и вернёт их. Оригинал остаётся, переключение — синей кнопкой или значком в просмотре.",
                color = Dia.Muted, style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(16.dp))
            OutlinedTextField(
                value = text,
                onValueChange = { text = it; result = null },
                label = { Text("Адрес сервера") },
                placeholder = { Text("например, 192.168.1.10 (порт 8766 можно не писать)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { saveAndCheck() }, enabled = !checking) { Text("Сохранить и проверить") }
                Spacer(Modifier.width(12.dp))
                if (text.isNotEmpty()) OutlinedButton(onClick = { text = ""; saveAndCheck() }) { Text("Очистить") }
                if (checking) {
                    Spacer(Modifier.width(12.dp))
                    CircularProgressIndicator(Modifier.padding(4.dp), strokeWidth = 3.dp)
                }
            }
            result?.let { (ok, msg) ->
                Spacer(Modifier.height(12.dp))
                Text(
                    msg,
                    color = Dia.Cream,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(if (ok) Dia.SurfaceHi else Dia.Red.copy(alpha = 0.85f), RoundedCornerShape(8.dp))
                        .padding(12.dp),
                )
            }
            Spacer(Modifier.height(24.dp))
            Text("Как поставить помощника", style = MaterialTheme.typography.titleSmall, color = Dia.Cream)
            Text(
                "На домашнем сервере (Linux с systemd) под обычным пользователем:\n" +
                    "curl -fsSL https://i1yanov.github.io/fp/dia-server/install.sh | bash\n" +
                    "Установщик напечатает адрес — его и нужно ввести здесь. Устройство и сервер должны быть в одной домашней сети.",
                color = Dia.Muted, style = MaterialTheme.typography.bodySmall,
            )
            Spacer(Modifier.height(24.dp))
            Text("Диафильмы, версия ${BuildConfig.VERSION_NAME}", color = Dia.Muted, style = MaterialTheme.typography.bodySmall)
        }
    }
}
