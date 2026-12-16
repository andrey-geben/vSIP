package ru.andreygeben.vsip.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import ru.andreygeben.vsip.core.ProjectLinks

@Composable
fun HelpScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val version = remember {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: "1.0.0-alpha1"
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack) { Text("← Назад") }
                Text(
                    text = "Справка и о программе",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }

            HelpCard("Как подключиться") {
                HelpText(
                    "1. На первом устройстве нажмите «Создать приглашение».\n" +
                        "2. В карточке приглашения выберите мессенджер — уйдёт " +
                        "«Выходи на связь vSip». После возврата в vSIP нажмите " +
                        "«Отправить код» и отправьте код отдельным сообщением.\n" +
                        "3. На втором устройстве нажмите «Принять приглашение», " +
                        "вставьте код и нажмите «Создать ответ».\n" +
                        "4. Верните ответ пригласившему и нажмите «Подключиться " +
                        "по ответу».\n" +
                        "5. Сверьте шестизначный код безопасности на обоих экранах."
                )
                HelpText(
                    "Тот же код можно показать как QR-код или найти приглашение " +
                        "в локальной сети. Приглашение и ответ — обычный текст, " +
                        "его можно передать через MAX, Telegram, ВК, SMS или " +
                        "другим способом."
                )
            }

            HelpCard("Чат, звонки и связь") {
                HelpText(
                    "Чат идёт через WebRTC DataChannel. Кнопки «Голос» и «Видео» " +
                        "запускают звонок; «Мик. вкл./выкл.» отключает микрофон, " +
                        "«Завершить» завершает звонок. На Android доступны и " +
                        "голосовые, и видеозвонки."
                )
                HelpText(
                    "Пока P2P-соединение открыто, чат и звонки используют один " +
                        "канал и новые приглашения не нужны. После выхода из сеанса " +
                        "или разрыва связи потребуется повторить приглашение: " +
                        "автоматического фонового переподключения без сервера нет."
                )
                HelpText(
                    "Устройства могут быть в одной сети или в интернете. Нужны " +
                        "рабочие STUN-серверы и удачная пара NAT; при симметричном " +
                        "NAT/CGNAT прямое соединение может не установиться."
                )
            }

            HelpCard("Журнал контактов") {
                HelpText(
                    "Журнал хранит только локальные данные на устройстве: " +
                        "собеседника, с которым установлено P2P-соединение, его " +
                        "vSIP ID и историю сообщений/звонков. Импорта всей " +
                        "телефонной книги в список нет."
                )
                HelpText(
                    "Удаление контакта очищает его историю в журнале. " +
                        "Системная телефонная книга Android при этом не меняется."
                )
            }

            HelpCard("Безопасность и ограничения") {
                HelpText(
                    "• Подписанные offer/answer и код безопасности помогают " +
                        "сверить ключи собеседников.\n" +
                        "• Собственного сервера и TURN нет: медиа идёт напрямую " +
                        "между устройствами, без ретранслятора.\n" +
                        "• Участники видят IP-адреса друг друга; полной " +
                        "анонимности нет.\n" +
                        "• Офлайн-доставки сообщений и push для P2P нет: " +
                        "P2P-чат и звонки работают, пока приложение онлайн.\n" +
                        "• На Android закрытый ключ хранится в AndroidKeyStore; " +
                        "обязательный номер телефона не используется."
                )
            }

            HelpCard("Лицензия и авторские права") {
                HelpText(
                    "vSIP $version · Android-клиент\n" +
                        "Copyright (C) 2026 Andrew Genben\n\n" +
                        "Свободное программное обеспечение: GNU General Public " +
                        "License, версия 2 или любая более поздняя " +
                        "(GPL-2.0-or-later). Текст лицензии — в файле LICENSE " +
                        "в репозитории."
                )
                HelpText(
                    "Сторонние компоненты: WebRTC, PJSIP, ZXing, AndroidX, " +
                        "Jetpack Compose, Kotlin и другие. Их лицензии указаны " +
                        "в THIRD_PARTY_NOTICES.md и файлах зависимостей."
                )
                OutlinedButton(
                    onClick = {
                        runCatching { uriHandler.openUri(ProjectLinks.REPOSITORY_URL) }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Исходный код: github.com/andrey-geben/vSIP")
                }
            }
        }
    }
}

@Composable
private fun HelpCard(title: String, content: @Composable ColumnScope.() -> Unit) {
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
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
            content()
        }
    }
}

@Composable
private fun HelpText(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
