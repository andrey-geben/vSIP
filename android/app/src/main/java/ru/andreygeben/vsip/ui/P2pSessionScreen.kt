package ru.andreygeben.vsip.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack
import ru.andreygeben.vsip.core.AndroidDeviceIdentity
import ru.andreygeben.vsip.core.InviteShareText
import ru.andreygeben.vsip.lan.LanDiscovery
import ru.andreygeben.vsip.lan.LanPeer
import ru.andreygeben.vsip.lan.LanSignalingClient
import ru.andreygeben.vsip.lan.LanSignalingServer
import ru.andreygeben.vsip.rtc.CallStatus
import ru.andreygeben.vsip.rtc.ChatMessage
import ru.andreygeben.vsip.rtc.P2pMode
import ru.andreygeben.vsip.rtc.P2pPhase
import ru.andreygeben.vsip.rtc.P2pSession
import ru.andreygeben.vsip.rtc.P2pState
import ru.andreygeben.vsip.rtc.WebRtcEnv

private sealed interface PendingAction {
    val video: Boolean
    data class StartCall(override val video: Boolean) : PendingAction
    data class AcceptCall(override val video: Boolean) : PendingAction
}

private fun requiredPermissions(video: Boolean): List<String> =
    if (video) {
        listOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CAMERA,
        )
    } else {
        listOf(Manifest.permission.RECORD_AUDIO)
    }

@Composable
fun P2pSessionScreen(
    identity: AndroidDeviceIdentity,
    mode: P2pMode,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val session = remember(mode, identity) {
        P2pSession(context, identity)
    }
    val state by session.state.collectAsState()
    var pendingAction by remember { mutableStateOf<PendingAction?>(null) }
    var permissionError by remember { mutableStateOf<String?>(null) }

    var lanAdvertising by remember { mutableStateOf(false) }
    var lanError by remember { mutableStateOf<String?>(null) }
    var lanBusy by remember { mutableStateOf(false) }
    var lanAnswerSent by remember { mutableStateOf(false) }
    var lanTarget by remember { mutableStateOf<LanPeer?>(null) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val lanDiscovery = remember(context) {
        LanDiscovery(context) { message ->
            mainHandler.post { lanError = "LAN: $message" }
        }
    }
    val lanPeers by lanDiscovery.peers.collectAsState()
    val lanScope = rememberCoroutineScope()

    fun connectToLanPeer(peer: LanPeer) {
        if (lanBusy) return
        lanBusy = true
        lanError = null
        lanAnswerSent = false
        lanTarget = peer
        lanScope.launch {
            try {
                val offerCode = LanSignalingClient.fetchOffer(peer.host, peer.port)
                session.acceptOffer(offerCode)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                lanTarget = null
                lanError = "LAN: ${e.message ?: "не удалось получить приглашение"}"
            } finally {
                lanBusy = false
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val action = pendingAction
        pendingAction = null
        if (action == null) return@rememberLauncherForActivityResult
        val permissions = requiredPermissions(action.video)
        val granted = permissions.all { result[it] == true }
        if (granted) {
            permissionError = null
            when (action) {
                is PendingAction.StartCall -> session.startCall(action.video)
                is PendingAction.AcceptCall -> session.acceptIncomingCall()
            }
        } else {
            permissionError = "Нужны разрешения на микрофон" +
                (if (action.video) " и камеру." else ".")
            if (action is PendingAction.AcceptCall) {
                session.rejectIncomingCall()
            }
        }
    }

    fun runWithPermissions(action: PendingAction) {
        permissionError = null
        val permissions = requiredPermissions(action.video)
        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(context, it) !=
                PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            when (action) {
                is PendingAction.StartCall -> session.startCall(action.video)
                is PendingAction.AcceptCall -> session.acceptIncomingCall()
            }
        } else {
            pendingAction = action
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    DisposableEffect(session) {
        onDispose { session.close() }
    }
    LaunchedEffect(session, mode) {
        if (mode == P2pMode.OFFER) {
            session.startAsOfferer()
        }
    }
    DisposableEffect(lanDiscovery) {
        onDispose { lanDiscovery.stop() }
    }
    LaunchedEffect(mode, state.phase, state.localCode) {
        val shouldDiscover = mode == P2pMode.JOIN &&
            !state.connected &&
            state.localCode == null &&
            (state.phase == P2pPhase.IDLE || state.phase == P2pPhase.ERROR)
        if (shouldDiscover) {
            lanDiscovery.start()
        } else {
            lanDiscovery.stop()
        }
    }
    LaunchedEffect(mode, state.phase, state.localCode) {
        val code = state.localCode
        if (mode == P2pMode.OFFER &&
            state.phase == P2pPhase.WAITING_ANSWER &&
            code != null
        ) {
            lanError = null
            val server = LanSignalingServer(
                context = context,
                identity = identity,
                onAnswer = { answer -> session.applyAnswer(answer) },
                onError = { message ->
                    mainHandler.post { lanError = "LAN: $message" }
                },
            )
            try {
                server.start(code)
                lanAdvertising = true
                awaitCancellation()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                mainHandler.post {
                    lanError = "LAN: ${e.message ?: "не удалось запустить приглашение"}"
                }
            } finally {
                lanAdvertising = false
                server.stop()
            }
        } else {
            lanAdvertising = false
        }
    }
    LaunchedEffect(mode, state.phase, state.localCode, lanTarget) {
        val target = lanTarget
        val answer = state.localCode
        if (mode == P2pMode.JOIN &&
            state.phase == P2pPhase.ANSWER_READY &&
            answer != null &&
            target != null &&
            !lanAnswerSent
        ) {
            try {
                val accepted = LanSignalingClient.submitAnswer(
                    target.host,
                    target.port,
                    answer,
                )
                if (accepted) {
                    lanAnswerSent = true
                } else {
                    lanError = "LAN: приглашающая сторона не приняла ответ"
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                lanError = "LAN: не удалось отправить ответ: " +
                    (e.message ?: "ошибка")
            }
        }
    }
    BackHandler(onBack = onBack)

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onBack) {
                    Text("← Назад")
                }
                Text(
                    text = if (mode == P2pMode.OFFER) {
                        "Приглашение"
                    } else {
                        "Присоединение"
                    },
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(start = 4.dp),
                )
            }

            Text(
                text = state.status,
                style = MaterialTheme.typography.bodyMedium,
                color = if (state.error != null) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )

            permissionError?.let { ErrorCard(it) }
            lanError?.let { ErrorCard(it) }

            if (mode == P2pMode.JOIN &&
                state.phase == P2pPhase.ANSWER_READY &&
                lanTarget != null
            ) {
                Text(
                    text = if (lanAnswerSent) {
                        "LAN: ответ отправлен пригласившему."
                    } else {
                        "LAN: отправляем ответ пригласившему…"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            state.peerName?.let { peerName ->
                Text(
                    text = "Собеседник: $peerName",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            state.safetyCode?.let { code ->
                SafetyCodeCard(code)
            }

            if (!state.connected && state.call.status == CallStatus.IDLE) {
                when (mode) {
                    P2pMode.OFFER -> {
                        if (state.phase == P2pPhase.WAITING_ANSWER &&
                            state.localCode != null
                        ) {
                            LanOfferCard(
                                advertising = lanAdvertising,
                            )
                        }
                    }
                    P2pMode.JOIN -> {
                        if (state.localCode == null &&
                            (state.phase == P2pPhase.IDLE ||
                                state.phase == P2pPhase.ERROR)
                        ) {
                            LanPeersCard(
                                peers = lanPeers,
                                busy = lanBusy,
                                onPeerClick = ::connectToLanPeer,
                            )
                        }
                    }
                }
            }

            when {
                state.call.status != CallStatus.IDLE -> {
                    CallContent(
                        state = state,
                        onAccept = {
                            runWithPermissions(
                                PendingAction.AcceptCall(state.call.video)
                            )
                        },
                        onReject = session::rejectIncomingCall,
                        onEnd = session::endCall,
                        onToggleMic = {
                            session.setMicMuted(!state.call.micMuted)
                        },
                        onToggleCamera = {
                            session.setVideoEnabled(!state.call.videoEnabled)
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
                state.connected -> {
                    ChatContent(
                        state = state,
                        onSend = session::sendChat,
                        onStartVoice = {
                            runWithPermissions(PendingAction.StartCall(false))
                        },
                        onStartVideo = {
                            runWithPermissions(PendingAction.StartCall(true))
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
                else -> {
                    SetupContent(
                        state = state,
                        mode = mode,
                        context = context,
                        onAcceptOffer = session::acceptOffer,
                        onApplyAnswer = session::applyAnswer,
                        onRetryOffer = session::startAsOfferer,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun SetupContent(
    state: P2pState,
    mode: P2pMode,
    context: Context,
    onAcceptOffer: (String) -> Unit,
    onApplyAnswer: (String) -> Unit,
    onRetryOffer: () -> Unit,
    modifier: Modifier,
) {
    var offerInput by remember { mutableStateOf("") }
    var answerInput by remember { mutableStateOf("") }

    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        state.error?.let { ErrorCard(it) }

        when (mode) {
            P2pMode.OFFER -> {
                val code = state.localCode
                when {
                    code == null && state.phase == P2pPhase.ERROR -> {
                        Button(onClick = onRetryOffer) {
                            Text("Создать приглашение заново")
                        }
                    }
                    code == null -> {
                        Loading("Создаём приглашение…")
                    }
                    state.phase == P2pPhase.WAITING_ANSWER ||
                        state.phase == P2pPhase.ERROR -> {
                        CodeCard(
                            title = "Ваш код-приглашение",
                            code = code,
                            context = context,
                        )
                        Text(
                            text = "Отправьте собеседнику «Выходи на связь vSip», " +
                                "затем отдельным сообщением — код приглашения. " +
                                "После этого вставьте его ответ ниже.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        QrScannerButton(
                            text = "Сканировать QR-код ответа",
                            onScanned = { answerInput = it },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = answerInput,
                            onValueChange = { answerInput = it },
                            label = { Text("Ответ собеседника") },
                            modifier = Modifier.fillMaxWidth(),
                            minLines = 4,
                            maxLines = 8,
                            textStyle = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                            ),
                        )
                        Button(
                            onClick = { onApplyAnswer(answerInput) },
                            enabled = answerInput.isNotBlank(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Подключиться по ответу")
                        }
                    }
                    state.phase == P2pPhase.CONNECTING -> {
                        Loading("Устанавливаем соединение…")
                        Text(
                            text = "Ответ принят. Ждём открытия P2P-канала.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    state.phase == P2pPhase.CLOSED -> {
                        Text(
                            text = "Соединение закрыто. Вернитесь назад, " +
                                "чтобы создать новое приглашение.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    else -> Loading("Подготовка…")
                }
            }

            P2pMode.JOIN -> {
                val answer = state.localCode
                when {
                    state.phase == P2pPhase.ANSWER_READY && answer != null -> {
                        CodeCard(
                            title = "Ваш ответ",
                            code = answer,
                            context = context,
                        )
                        Text(
                            text = "Отправьте ответ пригласившему. После этого " +
                                "соединение установится автоматически.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Loading("Ожидаем соединение…")
                    }
                    state.phase == P2pPhase.ACCEPTING_OFFER -> {
                        Loading("Обрабатываем приглашение…")
                    }
                    state.phase == P2pPhase.CONNECTING -> {
                        Loading("Устанавливаем соединение…")
                    }
                    state.phase == P2pPhase.CLOSED -> {
                        Text(
                            text = "Соединение закрыто. Вернитесь назад, " +
                                "чтобы повторить попытку.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    state.phase == P2pPhase.ERROR && answer != null -> {
                        Text(
                            text = "Соединение не установилось. Вернитесь " +
                                "назад и создайте новый ответ.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    else -> {
                        Text(
                            text = "Вставьте код-приглашение, полученный от " +
                                "собеседника.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        QrScannerButton(
                            text = "Сканировать QR-код приглашения",
                            onScanned = { offerInput = it },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = offerInput,
                            onValueChange = { offerInput = it },
                            label = { Text("Код-приглашение") },
                            modifier = Modifier.fillMaxWidth(),
                            minLines = 4,
                            maxLines = 8,
                            textStyle = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                            ),
                        )
                        Button(
                            onClick = { onAcceptOffer(offerInput) },
                            enabled = offerInput.isNotBlank(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Создать ответ")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CodeCard(
    title: String,
    code: String,
    context: Context,
) {
    val qr = remember(code) { QrCode.encode(code) }
    val isAnswer = title.contains("ответ", ignoreCase = true)
    val codeMessage = remember(code) { InviteShareText.forSharing(code) }
    var callSent by remember(code) { mutableStateOf(false) }
    var chosenTarget by remember(code) {
        mutableStateOf<ShareTargets.Target?>(null)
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
                text = title,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            if (qr != null) {
                Image(
                    bitmap = qr.asImageBitmap(),
                    contentDescription = "QR-код приглашения",
                    modifier = Modifier
                        .size(280.dp)
                        .align(Alignment.CenterHorizontally),
                )
            }
            SelectionContainer {
                Text(
                    text = code,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val shareSubject = if (isAnswer) {
                "Ответ vSIP"
            } else {
                "Код приглашения vSIP"
            }
            if (isAnswer) {
                Text(
                    text = "Отправить код ответа",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                ShareTargetRow { target ->
                    ShareTargets.share(
                        context, target, shareSubject, codeMessage
                    )
                }
                Text(
                    text = "Отправьте ответ одним сообщением с кодом через " +
                        "MAX, ВК или Telegram. Получатель вставит его в приложении.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (!callSent) {
                Text(
                    text = "Позвать на связь",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                ShareTargetRow { target ->
                    chosenTarget = target
                    callSent = true
                    ShareTargets.share(
                        context,
                        target,
                        "Вызов на связь vSIP",
                        InviteShareText.CALL_TO_CONNECT,
                    )
                }
                Text(
                    text = "Одно нажатие — в выбранный мессенджер уйдёт " +
                        "«Выходи на связь vSip». После возврата в vSIP появится " +
                        "кнопка «Отправить код».",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    text = "Код приглашения",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                Button(
                    onClick = {
                        val target = chosenTarget
                        if (target != null) {
                            ShareTargets.share(
                                context, target, shareSubject, codeMessage
                            )
                        } else {
                            ShareTargets.shareAny(
                                context, shareSubject, codeMessage
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Отправить код")
                }
                Text(
                    text = "Сообщение «Выходи на связь vSip» отправлено через " +
                        "${chosenTarget?.label ?: "мессенджер"}. Теперь отправьте " +
                        "отдельным сообщением только код приглашения.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (isAnswer || callSent) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            val clipboard = context.getSystemService(
                                Context.CLIPBOARD_SERVICE
                            ) as ClipboardManager
                            clipboard.setPrimaryClip(
                                ClipData.newPlainText(title, codeMessage)
                            )
                            Toast.makeText(
                                context,
                                if (isAnswer) "Ответ скопирован"
                                else "Код приглашения скопирован",
                                Toast.LENGTH_SHORT,
                            ).show()
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Скопировать")
                    }
                    OutlinedButton(
                        onClick = {
                            ShareTargets.shareAny(
                                context, shareSubject, codeMessage
                            )
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Поделиться")
                    }
                }
            }
        }
    }
}

@Composable
private fun ShareTargetRow(
    onTarget: (ShareTargets.Target) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        ShareTargets.PRIORITY.forEach { target ->
            OutlinedButton(
                onClick = {
                    onTarget(target)
                },
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = target.label,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun QrScannerButton(
    text: String,
    onScanned: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scanLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.takeIf { it.isNotBlank() }?.let(onScanned)
    }
    fun launchScanner() {
        scanLauncher.launch(
            ScanOptions()
                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt("Наведите камеру на QR-код vSIP")
                .setBeepEnabled(false)
                .setOrientationLocked(false)
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchScanner()
        } else {
            Toast.makeText(
                context,
                "Нужно разрешение на камеру",
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    OutlinedButton(
        onClick = {
            if (ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.CAMERA,
                ) == PackageManager.PERMISSION_GRANTED
            ) {
                launchScanner()
            } else {
                permissionLauncher.launch(Manifest.permission.CAMERA)
            }
        },
        modifier = modifier,
    ) {
        Text(text)
    }
}

@Composable
private fun LanOfferCard(
    advertising: Boolean,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "Локальная сеть",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            when {
                advertising -> Text(
                    text = "Приглашение опубликовано через mDNS. " +
                        "Устройства в той же локальной сети могут найти его " +
                        "автоматически в разделе «Принять приглашение».",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                else -> Text(
                    text = "Запускаем LAN-приглашение…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun LanPeersCard(
    peers: List<LanPeer>,
    busy: Boolean,
    onPeerClick: (LanPeer) -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "Рядом в локальной сети",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            if (busy) {
                Loading("Получаем приглашение…")
            }
            if (peers.isEmpty() && !busy) {
                Text(
                    text = "Поиск устройств…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                peers.forEach { peer ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = peer.name,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                text = peer.deviceId.take(16),
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        OutlinedButton(
                            onClick = { onPeerClick(peer) },
                            enabled = !busy,
                        ) {
                            Text("Подключиться")
                        }
                    }
                }
            }
            Text(
                text = "Приглашение передаётся напрямую по локальной сети, " +
                    "без промежуточного сервера.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SafetyCodeCard(code: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "Код безопасности",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = code,
                fontFamily = FontFamily.Monospace,
                fontSize = 24.sp,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "Сверьте его с собеседником другим каналом связи. " +
                    "Если коды не совпадают — соединение может быть " +
                    "перехвачено.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ErrorCard(message: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
        ),
    ) {
        Text(
            text = message,
            modifier = Modifier.padding(12.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onErrorContainer,
        )
    }
}

@Composable
private fun Loading(text: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(22.dp),
            strokeWidth = 2.dp,
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ChatContent(
    state: P2pState,
    onSend: (String) -> Unit,
    onStartVoice: () -> Unit,
    onStartVideo: () -> Unit,
    modifier: Modifier,
) {
    var input by remember { mutableStateOf("") }
    val listState = rememberLazyListState()

    LaunchedEffect(state.messages.size) {
        if (state.messages.isNotEmpty()) {
            listState.animateScrollToItem(state.messages.lastIndex)
        }
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        state.error?.let { ErrorCard(it) }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = onStartVoice,
                modifier = Modifier.weight(1f),
            ) {
                Text("Голос")
            }
            Button(
                onClick = onStartVideo,
                modifier = Modifier.weight(1f),
            ) {
                Text("Видео")
            }
        }

        if (state.messages.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Сообщений пока нет",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                state = listState,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(state.messages, key = { it.id }) { message ->
                    MessageBubble(message)
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text("Сообщение") },
                maxLines = 4,
            )
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = {
                    val text = input
                    if (text.isNotBlank()) {
                        onSend(text)
                        input = ""
                    }
                },
                enabled = input.isNotBlank(),
            ) {
                Text("Отпр.")
            }
        }
    }
}

@Composable
private fun MessageBubble(message: ChatMessage) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (message.fromMe) {
            Arrangement.End
        } else {
            Arrangement.Start
        },
    ) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = if (message.fromMe) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
        ) {
            Text(
                text = message.text,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = if (message.fromMe) {
                    MaterialTheme.colorScheme.onPrimary
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
            )
        }
    }
}

@Composable
private fun CallContent(
    state: P2pState,
    onAccept: () -> Unit,
    onReject: () -> Unit,
    onEnd: () -> Unit,
    onToggleMic: () -> Unit,
    onToggleCamera: () -> Unit,
    modifier: Modifier,
) {
    val call = state.call
    val peerName = state.peerName ?: "Собеседник"

    Column(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        when (call.status) {
            CallStatus.INCOMING -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = if (call.video) "Входящий видеозвонок"
                            else "Входящий звонок",
                            style = MaterialTheme.typography.titleLarge,
                        )
                        Text(
                            text = peerName,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = onAccept,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Принять")
                    }
                    Button(
                        onClick = onReject,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                    ) {
                        Text("Отклонить")
                    }
                }
            }

            CallStatus.OUTGOING -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "Вызов…",
                            style = MaterialTheme.typography.titleLarge,
                        )
                        Text(
                            text = peerName,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Button(
                    onClick = onEnd,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Text("Отменить")
                }
            }

            CallStatus.NEGOTIATING,
            CallStatus.ACTIVE -> {
                if (call.video) {
                    VideoArea(
                        state = state,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = peerName,
                                style = MaterialTheme.typography.titleLarge,
                            )
                            Text(
                                text = if (call.status == CallStatus.NEGOTIATING) {
                                    "Соединение…"
                                } else {
                                    "Голосовой звонок"
                                },
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = onToggleMic,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            if (call.micMuted) "Мик. выкл." else "Мик. вкл."
                        )
                    }
                    if (call.video) {
                        OutlinedButton(
                            onClick = onToggleCamera,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                if (call.videoEnabled) "Камера вкл."
                                else "Камера выкл."
                            )
                        }
                    }
                    Button(
                        onClick = onEnd,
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

            CallStatus.IDLE -> Unit
        }
    }
}

@Composable
private fun VideoArea(
    state: P2pState,
    modifier: Modifier,
) {
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        val remote = state.remoteVideoTrack
        if (remote != null) {
            VideoRenderer(
                track = remote,
                mirror = false,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Text(
                text = "Видео собеседника…",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        val local = state.localVideoTrack
        if (local != null && state.call.videoEnabled) {
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(8.dp)
                    .size(width = 110.dp, height = 150.dp)
                    .clip(RoundedCornerShape(12.dp)),
                color = MaterialTheme.colorScheme.surfaceVariant,
            ) {
                VideoRenderer(
                    track = local,
                    mirror = true,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

@Composable
private fun VideoRenderer(
    track: VideoTrack,
    mirror: Boolean,
    modifier: Modifier,
) {
    val context = LocalContext.current
    val eglContext = remember(context) {
        WebRtcEnv.get(context)
        WebRtcEnv.eglBase()!!.eglBaseContext
    }
    var renderer by remember { mutableStateOf<SurfaceViewRenderer?>(null) }

    AndroidView(
        modifier = modifier,
        factory = { viewContext ->
            SurfaceViewRenderer(viewContext).apply {
                init(eglContext, null)
                setEnableHardwareScaler(true)
                setMirror(mirror)
                setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
                renderer = this
            }
        },
    )

    DisposableEffect(track, renderer) {
        val view = renderer
        if (view != null) {
            try {
                track.addSink(view)
            } catch (_: Exception) {
            }
        }
        onDispose {
            if (view != null) {
                try {
                    track.removeSink(view)
                } catch (_: Exception) {
                }
            }
        }
    }

    DisposableEffect(renderer) {
        val view = renderer
        onDispose {
            if (view != null) {
                try {
                    view.release()
                } catch (_: Exception) {
                }
            }
        }
    }
}
