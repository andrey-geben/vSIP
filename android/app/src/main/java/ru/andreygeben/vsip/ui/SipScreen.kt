package ru.andreygeben.vsip.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import ru.andreygeben.vsip.sip.SipBackgroundService
import ru.andreygeben.vsip.sip.SipCallPhase
import ru.andreygeben.vsip.sip.SipCallState
import ru.andreygeben.vsip.sip.SipConfig
import ru.andreygeben.vsip.sip.SipConfigStore
import ru.andreygeben.vsip.sip.SipRegistration
import ru.andreygeben.vsip.sip.SipRuntime
import ru.andreygeben.vsip.sip.SipTransport

@Composable
fun SipScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val store = remember(context) { SipConfigStore(context) }
    val initial = remember { store.load() ?: SipConfig() }
    val state by SipRuntime.state.collectAsState()

    var host by remember { mutableStateOf(initial.host) }
    var realm by remember { mutableStateOf(initial.realm) }
    var portText by remember { mutableStateOf(initial.port.toString()) }
    var username by remember { mutableStateOf(initial.username) }
    var password by remember { mutableStateOf(initial.password) }
    var transport by remember { mutableStateOf(initial.transport) }
    var formError by remember { mutableStateOf<String?>(null) }
    var permissionError by remember { mutableStateOf<String?>(null) }
    var dialNumber by remember { mutableStateOf("") }

    val running = state.running
    val permissions = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }.toTypedArray()

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result.values.all { it }) {
            permissionError = null
            SipBackgroundService.start(context)
        } else {
            permissionError = "Нужны разрешения на микрофон и уведомления " +
                "для фонового приёма SIP-звонков."
        }
    }

    fun enableSip() {
        val port = portText.trim().toIntOrNull()
        if (port == null || port !in 1..65535) {
            formError = "Порт должен быть числом от 1 до 65535"
            return
        }
        val config = SipConfig(
            host = host,
            realm = realm,
            port = port,
            username = username,
            password = password,
            transport = transport,
        )
        if (!config.isValid) {
            formError = "Заполните сервер, логин и пароль"
            return
        }
        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(context, it) !=
                PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            formError = null
            permissionError = null
            try {
                store.save(config)
            } catch (e: Exception) {
                formError = "Не удалось сохранить настройки: ${e.message ?: "ошибка"}"
                return
            }
            permissionLauncher.launch(missing.toTypedArray())
            return
        }
        try {
            store.save(config)
        } catch (e: Exception) {
            formError = "Не удалось сохранить настройки: ${e.message ?: "ошибка"}"
            return
        }
        formError = null
        permissionError = null
        SipBackgroundService.start(context)
    }

    BackHandler(onBack = onBack)

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onBack) {
                    Text("← Назад")
                }
                Text(
                    text = "FreePBX / SIP",
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(start = 4.dp),
                )
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "Состояние",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = state.statusText,
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (state.error != null) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                    )
                    state.accountId?.let { accountId ->
                        Text(
                            text = accountId,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    state.lastMissed?.let { peer ->
                        Text(
                            text = "Последний пропущенный: $peer (обработан АТС)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (state.error != null) {
                        Text(
                            text = state.error.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    when (state.registration) {
                        SipRegistration.REGISTERED -> Text(
                            text = "Аккаунт зарегистрирован, входящие звонки " +
                                "принимаются в фоне.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        SipRegistration.STARTING -> Text(
                            text = "Идёт регистрация на АТС…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        SipRegistration.ERROR -> Text(
                            text = "Проверьте сервер, порт, логин, пароль " +
                                "и транспорт.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        SipRegistration.OFF -> Text(
                            text = "SIP-режим выключен. P2P-чат и " +
                                "видеозвонки WebRTC работают отдельно.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            state.call?.let { call ->
                CallCard(
                    call = call,
                    onAnswer = {
                        SipBackgroundService.acceptCall(
                            context,
                            call.accountId,
                            call.callId,
                        )
                    },
                    onDecline = {
                        SipBackgroundService.declineCall(
                            context,
                            call.accountId,
                            call.callId,
                        )
                    },
                    onHangUp = {
                        SipBackgroundService.hangUpCall(
                            context,
                            call.accountId,
                            call.callId,
                        )
                    },
                )
            }

            if (state.registration == SipRegistration.REGISTERED &&
                state.call == null
            ) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                    ),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "Исходящий звонок",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        OutlinedTextField(
                            value = dialNumber,
                            onValueChange = { dialNumber = it },
                            label = { Text("Номер или SIP URI") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Button(
                            onClick = {
                                SipBackgroundService.dial(context, dialNumber)
                                dialNumber = ""
                            },
                            enabled = dialNumber.isNotBlank(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Позвонить через FreePBX")
                        }
                    }
                }
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "Подключение к FreePBX",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    OutlinedTextField(
                        value = host,
                        onValueChange = { host = it },
                        label = { Text("Сервер (IP или домен)") },
                        singleLine = true,
                        enabled = !running,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = portText,
                        onValueChange = { portText = it },
                        label = { Text("Порт") },
                        singleLine = true,
                        enabled = !running,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Number
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text("Логин / номер") },
                        singleLine = true,
                        enabled = !running,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("Пароль") },
                        singleLine = true,
                        enabled = !running,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = realm,
                        onValueChange = { realm = it },
                        label = { Text("Домен (realm), необязательно") },
                        singleLine = true,
                        enabled = !running,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = "Если realm не указан, используется сервер.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "Транспорт",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SipTransport.values().forEach { option ->
                            FilterChip(
                                selected = transport == option,
                                onClick = {
                                    if (!running) transport = option
                                },
                                enabled = !running,
                                label = { Text(option.name) },
                            )
                        }
                    }
                    formError?.let { message ->
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    permissionError?.let { message ->
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (running) {
                        OutlinedButton(
                            onClick = {
                                formError = null
                                permissionError = null
                                SipBackgroundService.stop(context)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Отключить SIP")
                        }
                    } else {
                        Button(
                            onClick = { enableSip() },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Сохранить и включить SIP")
                        }
                    }
                    Text(
                        text = "SIP-режим — аудиозвонки через FreePBX. " +
                            "Постоянная регистрация и входящие звонки " +
                            "работают в foreground service с уведомлением. " +
                            "Пропущенные звонки обрабатывает АТС. " +
                            "Офлайн-чата нет.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "Пароль хранится в AndroidKeyStore.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun CallCard(
    call: SipCallState,
    onAnswer: () -> Unit,
    onDecline: () -> Unit,
    onHangUp: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = call.peer,
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = when {
                    call.incoming && call.phase == SipCallPhase.INCOMING ->
                        "Входящий SIP-звонок"
                    call.phase == SipCallPhase.ACTIVE ->
                        "Активный разговор"
                    call.phase == SipCallPhase.OUTGOING ->
                        "Исходящий вызов…"
                    else -> "Соединение…"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (call.incoming && call.phase == SipCallPhase.INCOMING) {
                    Button(
                        onClick = onAnswer,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Ответить")
                    }
                    Button(
                        onClick = onDecline,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                    ) {
                        Text("Отклонить")
                    }
                } else {
                    Button(
                        onClick = onHangUp,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                    ) {
                        Text("Завершить")
                    }
                }
            }
        }
    }
}
