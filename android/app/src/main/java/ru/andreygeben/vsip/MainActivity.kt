package ru.andreygeben.vsip

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import ru.andreygeben.vsip.core.AndroidDeviceIdentity
import ru.andreygeben.vsip.core.CryptoUtil
import ru.andreygeben.vsip.rtc.P2pMode
import ru.andreygeben.vsip.ui.HelpScreen
import ru.andreygeben.vsip.ui.P2pSessionScreen
import ru.andreygeben.vsip.ui.SipScreen
import ru.andreygeben.vsip.ui.VSipTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val identity = AndroidDeviceIdentity(applicationContext)
        setContent {
            VSipTheme {
                AppRoot(identity)
            }
        }
    }
}

private enum class AppScreen { HOME, OFFER, JOIN, SIP, HELP }

@Composable
private fun AppRoot(identity: AndroidDeviceIdentity) {
    var screen by remember { mutableStateOf(AppScreen.HOME) }
    when (screen) {
        AppScreen.HOME -> HomeScreen(
            identity = identity,
            onCreateInvite = { screen = AppScreen.OFFER },
            onJoinInvite = { screen = AppScreen.JOIN },
            onOpenSip = { screen = AppScreen.SIP },
            onOpenHelp = { screen = AppScreen.HELP },
        )
        AppScreen.OFFER -> P2pSessionScreen(
            identity = identity,
            mode = P2pMode.OFFER,
            onBack = { screen = AppScreen.HOME },
        )
        AppScreen.JOIN -> P2pSessionScreen(
            identity = identity,
            mode = P2pMode.JOIN,
            onBack = { screen = AppScreen.HOME },
        )
        AppScreen.SIP -> SipScreen(
            onBack = { screen = AppScreen.HOME },
        )
        AppScreen.HELP -> HelpScreen(
            onBack = { screen = AppScreen.HOME },
        )
    }
}

@Composable
private fun HomeScreen(
    identity: AndroidDeviceIdentity,
    onCreateInvite: () -> Unit,
    onJoinInvite: () -> Unit,
    onOpenSip: () -> Unit,
    onOpenHelp: () -> Unit,
) {
    val context = LocalContext.current
    var copied by remember { mutableStateOf(false) }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = "vSIP",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Text(
                text = "Прямой P2P-мессенджер и видеозвонки. " +
                    "Без собственных серверов и TURN.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "P2P-сессия",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "Ручной обмен кодами или QR, а в локальной сети — " +
                            "автоматический поиск через mDNS. После соединения " +
                            "чат и звонки идут напрямую.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        onClick = onCreateInvite,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Создать приглашение")
                    }
                    OutlinedButton(
                        onClick = onJoinInvite,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Принять приглашение")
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
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "Справка и о программе",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "Как подключиться и позвонить, ограничения, " +
                            "лицензия и сведения об авторских правах.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(
                        onClick = onOpenHelp,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Открыть справку")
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
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "FreePBX SIP",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "Аудиозвонки через SIP-АТС. Регистрация и " +
                            "приём входящих работают в фоне через " +
                            "foreground service; пропущенные обрабатывает АТС.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(
                        onClick = onOpenSip,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Настроить SIP / FreePBX")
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
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "Это устройство",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = identity.displayName,
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "ID: ${identity.deviceId}",
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(onClick = {
                        val clipboard = context.getSystemService(
                            Context.CLIPBOARD_SERVICE
                        ) as ClipboardManager
                        clipboard.setPrimaryClip(
                            ClipData.newPlainText(
                                "vSIP device ID", identity.deviceId
                            )
                        )
                        copied = true
                    }) {
                        Text(if (copied) "ID скопирован" else "Скопировать ID")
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
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Публичный ключ",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    SelectionContainer {
                        Text(
                            text = CryptoUtil.base64Url(
                                identity.publicKeyEncoded
                            ),
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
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
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Режимы",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "• P2P — чат и звонки без сервера, когда оба " +
                            "онлайн\n" +
                            "• Приглашение — ручной обмен подписанными " +
                            "offer/answer\n" +
                            "• FreePBX — SIP-звонки; фоновый приём через " +
                            "АТС",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.height(8.dp))
            Text(
                text = "Идентичность привязана к ключу Android Keystore.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "vSIP 1.0.0-alpha1 · © 2026 Andrew Genben · GPL-2.0-or-later",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
