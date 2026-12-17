import {
  createAnswerCode,
  createOfferCode,
  offerHash,
  parseInvite,
  safetyCode,
} from "./protocol.js";
import {
  getOrCreateIdentity,
  updateDisplayName,
} from "./identity.js";
import qrcode from "./vendor/qrcode.mjs";

const $ = (id) => document.getElementById(id);
const STUN_URLS = [
  "stun:stun.l.google.com:19302",
  "stun:stun1.l.google.com:19302",
  "stun:stun.cloudflare.com:3478",
  "stun:stun.sipnet.ru:3478",
  "stun:stun.miwifi.com:3478",
];
const ICE_GATHERING_TIMEOUT_MS = 8000;
const MAX_CHAT_LENGTH = 8000;

const state = {
  identity: null,
  pc: null,
  channel: null,
  mode: null,
  localCode: null,
  localOfferHash: null,
  peer: null,
  safety: null,
  connected: false,
  messages: [],
  call: { status: "IDLE", id: null, video: false, micMuted: false },
  localAudioStream: null,
  localAudioTrack: null,
  remoteStream: null,
  localVideoStream: null,
  localVideoTrack: null,
  remoteVideoStream: null,
  remoteVideoTrack: null,
};

function showView(name) {
  for (const view of ["home", "offer", "join", "session", "help"]) {
    $(`view-${view}`).classList.toggle("hidden", view !== name);
  }
  document.body.dataset.view = name;
}

let helpReturnView = "home";

function openHelp() {
  const current = document.body.dataset.view;
  if (current !== "help") helpReturnView = current;
  showView("help");
}

function setStatus(id, text, error = false) {
  const element = $(id);
  element.textContent = text;
  element.classList.toggle("error", error);
}

function setCurrentStatus(text, error = false) {
  const view = document.body.dataset.view;
  if (view === "offer") setStatus("offer-status", text, error);
  else if (view === "join") setStatus("join-status", text, error);
  else if (view === "session") setStatus("session-status", text, error);
}

function setPill(text, active = false) {
  const pill = $("connection-pill");
  pill.textContent = text;
  pill.classList.toggle("active", active);
}

function errorText(error) {
  return error instanceof Error ? error.message : String(error);
}

function renderIdentity() {
  const identity = state.identity;
  if (!identity) return;
  $("identity-name").textContent = identity.displayName;
  $("identity-device-id").textContent = identity.deviceId;
  $("name-input").value = identity.displayName;
  const warning = $("identity-warning");
  if (identity.persisted) {
    warning.classList.add("hidden");
    warning.textContent = "";
  } else {
    warning.textContent =
      "Браузер не сохранил ключ: после перезагрузки страницы идентичность изменится.";
    warning.classList.remove("hidden");
  }
}

function renderQr(container, text) {
  container.replaceChildren();
  try {
    const qr = qrcode(0, "L");
    qr.addData(text);
    qr.make();
    const count = qr.getModuleCount();
    const margin = 4;
    const modules = count + margin * 2;
    const scale = Math.max(2, Math.floor(360 / modules));
    const canvas = document.createElement("canvas");
    canvas.width = modules * scale;
    canvas.height = modules * scale;
    canvas.setAttribute("role", "img");
    canvas.setAttribute("aria-label", "QR-код vSIP");
    const context = canvas.getContext("2d");
    context.fillStyle = "#ffffff";
    context.fillRect(0, 0, canvas.width, canvas.height);
    context.fillStyle = "#000000";
    for (let row = 0; row < count; row++) {
      for (let column = 0; column < count; column++) {
        if (qr.isDark(row, column)) {
          context.fillRect(
            (column + margin) * scale,
            (row + margin) * scale,
            scale,
            scale,
          );
        }
      }
    }
    container.appendChild(canvas);
  } catch (error) {
    console.warn("QR не создан", error);
    const message = document.createElement("div");
    message.className = "error";
    message.textContent = "QR не помещается — передайте код текстом.";
    container.appendChild(message);
  }
}

async function copyText(text, hintId) {
  if (!text) return;
  try {
    await navigator.clipboard.writeText(text);
    $(hintId).textContent = "Скопировано";
    window.setTimeout(() => {
      if ($(hintId).textContent === "Скопировано") $(hintId).textContent = "";
    }, 2000);
  } catch (error) {
    console.warn("Clipboard API недоступен", error);
    $(hintId).textContent = "Выделите код и скопируйте вручную";
  }
}

function setChatEnabled(enabled) {
  $("chat-input").disabled = !enabled;
  $("btn-send").disabled = !enabled;
}

function renderMessages() {
  const container = $("messages");
  container.replaceChildren();
  if (state.messages.length === 0) {
    const empty = document.createElement("div");
    empty.className = "empty";
    empty.textContent = "Сообщений пока нет. Напишите первым.";
    container.appendChild(empty);
    return;
  }
  for (const message of state.messages) {
    const bubble = document.createElement("div");
    bubble.className = `bubble ${message.fromMe ? "my" : "their"}`;
    bubble.dataset.messageId = message.id;
    const content = document.createElement("span");
    content.textContent = message.text;
    const time = document.createElement("span");
    time.className = "time";
    time.textContent = new Date(message.timestampMs).toLocaleTimeString("ru-RU", {
      hour: "2-digit",
      minute: "2-digit",
    });
    bubble.append(content, time);
    container.appendChild(bubble);
  }
  container.scrollTop = container.scrollHeight;
}

function addMessage(message) {
  if (state.messages.some((item) => item.id === message.id)) return;
  state.messages.push(message);
  renderMessages();
}

function resetSession() {
  if (state.localAudioStream) {
    for (const track of state.localAudioStream.getTracks()) track.stop();
  }
  state.localAudioStream = null;
  state.localAudioTrack = null;
  state.remoteStream = null;
  if (state.localVideoStream) {
    for (const track of state.localVideoStream.getTracks()) track.stop();
  }
  state.localVideoStream = null;
  state.localVideoTrack = null;
  state.remoteVideoStream = null;
  state.remoteVideoTrack = null;
  state.call = newCallState();
  const remoteAudio = $("remote-audio");
  remoteAudio.pause();
  remoteAudio.srcObject = null;
  for (const id of ["remote-video", "local-video"]) {
    const video = $(id);
    video.pause();
    video.srcObject = null;
  }
  updateCallUi();

  const channel = state.channel;
  state.channel = null;
  if (channel) {
    channel.onopen = null;
    channel.onmessage = null;
    channel.onclose = null;
    channel.onerror = null;
    try {
      channel.close();
    } catch {
      // already closed
    }
  }
  const pc = state.pc;
  state.pc = null;
  if (pc) {
    pc.onconnectionstatechange = null;
    pc.oniceconnectionstatechange = null;
    pc.ondatachannel = null;
    pc.onicecandidateerror = null;
    try {
      pc.close();
    } catch {
      // already closed
    }
  }

  state.mode = null;
  state.connected = false;
  state.localCode = null;
  state.localOfferHash = null;
  state.peer = null;
  state.safety = null;
  state.messages = [];
  setPill("не подключено");
  setChatEnabled(false);
  renderMessages();
  $("offer-code").value = "";
  $("answer-input").value = "";
  $("answer-code").value = "";
  $("offer-input").value = "";
  $("offer-qr").replaceChildren();
  $("answer-qr").replaceChildren();
  $("offer-copy-hint").textContent = "";
  $("join-copy-hint").textContent = "";
  $("offer-code-wrap").classList.add("hidden");
  $("offer-answer-wrap").classList.add("hidden");
  $("join-offer-wrap").classList.remove("hidden");
  $("join-answer-wrap").classList.add("hidden");
  $("btn-apply-answer").disabled = false;
  $("btn-accept-offer").disabled = false;
  $("chat-input").value = "";
  $("chat-hint").textContent = "";
}

function createPeerConnection() {
  const pc = new RTCPeerConnection({
    iceServers: [{ urls: STUN_URLS }],
  });
  pc.onconnectionstatechange = () => {
    if (state.pc !== pc) return;
    const status = pc.connectionState;
    if (status === "failed") {
      setCurrentStatus("Не удалось установить прямое соединение (NAT/STUN)", true);
      if (document.body.dataset.view === "session") {
        $("chat-hint").textContent = "Соединение потеряно.";
        setChatEnabled(false);
      }
    } else if (status === "disconnected" && !state.connected) {
      setCurrentStatus("Связь прерывается…");
    } else if (status === "connected" && !state.connected) {
      setCurrentStatus("Канал устанавливается…");
    }
  };
  pc.oniceconnectionstatechange = () => {
    if (state.pc !== pc || state.connected) return;
    if (
      pc.iceConnectionState === "checking" ||
      pc.iceConnectionState === "connected" ||
      pc.iceConnectionState === "completed"
    ) {
      setCurrentStatus("Проверяем соединение…");
    } else if (pc.iceConnectionState === "failed") {
      setCurrentStatus("Не удалось установить прямое соединение (NAT/STUN)", true);
    }
  };
  pc.ondatachannel = (event) => {
    if (state.pc !== pc) return;
    attachDataChannel(event.channel, pc);
  };
  pc.onicecandidateerror = (event) => {
    console.warn("ICE candidate error", event.errorCode, event.errorText, event.url);
  };
  pc.ontrack = (event) => {
    if (state.pc !== pc) return;
    const incoming = event.streams[0];
    const stream =
      incoming && incoming.getTracks().length > 0
        ? incoming
        : new MediaStream([event.track]);
    if (event.track.kind === "audio") {
      state.remoteStream = stream;
    } else if (event.track.kind === "video") {
      state.remoteVideoTrack = event.track;
      state.remoteVideoStream = stream;
    }
    updateCallUi();
  };
  return pc;
}

async function waitForIceGathering(pc, timeoutMs = ICE_GATHERING_TIMEOUT_MS) {
  if (pc.iceGatheringState === "complete") return;
  await new Promise((resolve) => {
    let settled = false;
    const finish = () => {
      if (settled) return;
      settled = true;
      pc.removeEventListener("icegatheringstatechange", onState);
      window.clearTimeout(timer);
      resolve();
    };
    const onState = () => {
      if (pc.iceGatheringState === "complete") finish();
    };
    pc.addEventListener("icegatheringstatechange", onState);
    const timer = window.setTimeout(finish, timeoutMs);
  });
}

function enterSession(pc, channel) {
  if (state.pc !== pc || state.channel !== channel) return;
  state.connected = true;
  setPill("подключено", true);
  $("peer-name").textContent = state.peer?.displayName ?? "—";
  $("peer-id").textContent = state.peer?.deviceId ?? "—";
  $("safety-code").textContent = state.safety ?? "—";
  $("session-status").textContent = "Соединение установлено";
  $("session-status").classList.remove("error");
  $("chat-hint").textContent =
    "Канал vSIP / DataChannel открыт. Сообщения идут напрямую.";
  showView("session");
  setChatEnabled(true);
  updateCallUi();
  renderMessages();
  $("chat-input").focus();
}

function attachDataChannel(channel, pc) {
  state.channel = channel;
  channel.onopen = () => enterSession(pc, channel);
  channel.onmessage = (event) => {
    if (state.channel !== channel || state.pc !== pc) return;
    handleChannelMessage(event.data);
  };
  channel.onclose = () => {
    if (state.channel !== channel) return;
    state.connected = false;
    if (state.call.status !== "IDLE") endCallLocally();
    setPill("не подключено");
    setChatEnabled(false);
    updateCallUi();
    if (document.body.dataset.view === "session") {
      setStatus("session-status", "Соединение закрыто");
      $("chat-hint").textContent = "Собеседник закрыл сессию или связь пропала.";
    }
  };
  channel.onerror = (event) => {
    console.warn("DataChannel error", event);
  };
  if (channel.readyState === "open") enterSession(pc, channel);
}

async function readData(data) {
  if (typeof data === "string") return data;
  if (data instanceof Blob) return await data.text();
  if (data instanceof ArrayBuffer) return new TextDecoder().decode(data);
  if (ArrayBuffer.isView(data)) {
    return new TextDecoder().decode(
      new Uint8Array(data.buffer, data.byteOffset, data.byteLength),
    );
  }
  return "";
}

async function handleChannelMessage(data) {
  let json;
  try {
    json = JSON.parse(await readData(data));
  } catch {
    console.warn("Некорректное сообщение DataChannel");
    return;
  }
  if (!json || json.v !== 1) return;
  if (json.type === "call") {
    await handleCallMessage(json);
    return;
  }
  if (json.type !== "chat") return;
  if (typeof json.text !== "string" || json.text.length === 0) return;
  if (json.text.length > MAX_CHAT_LENGTH) return;
  addMessage({
    id: typeof json.id === "string" && json.id ? json.id : crypto.randomUUID(),
    text: json.text,
    fromMe: false,
    timestampMs: Number.isFinite(json.ts) ? json.ts : Date.now(),
  });
}

function sendChat() {
  const text = $("chat-input").value.trim();
  if (!text) return;
  if (text.length > MAX_CHAT_LENGTH) {
    $("chat-hint").textContent = "Сообщение слишком длинное";
    return;
  }
  const channel = state.channel;
  if (!channel || channel.readyState !== "open") {
    $("chat-hint").textContent = "Соединение ещё не готово";
    return;
  }
  const now = Date.now();
  const envelope = {
    v: 1,
    type: "chat",
    id: crypto.randomUUID(),
    ts: now,
    text,
  };
  try {
    channel.send(JSON.stringify(envelope));
  } catch (error) {
    console.warn("DataChannel send failed", error);
    $("chat-hint").textContent = "Не удалось отправить сообщение";
    return;
  }
  addMessage({
    id: envelope.id,
    text,
    fromMe: true,
    timestampMs: now,
  });
  $("chat-input").value = "";
  $("chat-input").focus();
}

function newCallState() {
  return {
    status: "IDLE",
    id: null,
    video: false,
    videoEnabled: false,
    micMuted: false,
  };
}

function sendCall(action, callId, extra = {}) {
  const channel = state.channel;
  if (!channel || channel.readyState !== "open") return false;
  try {
    channel.send(
      JSON.stringify({ v: 1, type: "call", action, callId, ...extra }),
    );
    return true;
  } catch (error) {
    console.warn("Не удалось отправить call-сообщение", error);
    return false;
  }
}

function syncRemoteAudio() {
  const audio = $("remote-audio");
  if (state.call.status !== "IDLE" && state.remoteStream) {
    if (audio.srcObject !== state.remoteStream) audio.srcObject = state.remoteStream;
    audio.play().catch((error) =>
      console.warn("Не удалось воспроизвести удалённый звук", error),
    );
  } else {
    audio.pause();
    audio.srcObject = null;
  }
}

function syncRemoteVideo() {
  const remote = $("remote-video");
  const local = $("local-video");
  const videoCall = state.call.status !== "IDLE" && state.call.video;
  if (videoCall && state.remoteVideoStream) {
    if (remote.srcObject !== state.remoteVideoStream) {
      remote.srcObject = state.remoteVideoStream;
    }
    remote.play().catch((error) =>
      console.warn("Не удалось воспроизвести удалённое видео", error),
    );
  } else {
    remote.pause();
    remote.srcObject = null;
  }
  if (videoCall && state.localVideoStream) {
    if (local.srcObject !== state.localVideoStream) {
      local.srcObject = state.localVideoStream;
    }
    local.play().catch((error) =>
      console.warn("Не удалось показать локальное видео", error),
    );
  } else {
    local.pause();
    local.srcObject = null;
  }
}

function updateCallUi() {
  const status = state.call.status;
  const active = status !== "IDLE";
  $("call-card").classList.toggle("hidden", !active);
  $("chat-card").classList.toggle("hidden", active);
  $("btn-call-audio").disabled = !state.connected || active;
  $("btn-call-video-start").disabled = !state.connected || active;
  const toggle = (id, visible) => $(id).classList.toggle("hidden", !visible);
  toggle("btn-call-accept", status === "INCOMING");
  toggle("btn-call-reject", status === "INCOMING");
  toggle("btn-call-cancel", status === "OUTGOING");
  toggle("btn-call-mute", status === "NEGOTIATING" || status === "ACTIVE");
  toggle(
    "btn-call-video",
    (status === "NEGOTIATING" || status === "ACTIVE") && state.call.video,
  );
  toggle("btn-call-hangup", status === "NEGOTIATING" || status === "ACTIVE");
  $("video-area").classList.toggle("hidden", !(active && state.call.video));
  const titles = {
    INCOMING: "Входящий звонок",
    OUTGOING: "Вызов…",
    NEGOTIATING: "Соединение…",
    ACTIVE: "Голосовой звонок",
  };
  let title = titles[status] ?? "";
  if (state.call.video) {
    if (status === "INCOMING") title = "Входящий видеозвонок";
    else if (status === "ACTIVE") title = "Видеозвонок";
    else if (status === "OUTGOING") title = "Видеовызов…";
  }
  $("call-title").textContent = title;
  $("call-subtitle").textContent = active
    ? (state.peer?.displayName ?? "Собеседник")
    : "";
  $("btn-call-mute").textContent = state.call.micMuted ? "Мик. выкл." : "Мик. вкл.";
  $("btn-call-video").textContent = state.call.videoEnabled
    ? "Камера вкл."
    : "Камера выкл.";
  const notes = {
    INCOMING: state.call.video
      ? "Входящий видеозвонок. Примите или отклоните."
      : "Входящий голосовой звонок. Примите или отклоните.",
    OUTGOING: "Ждём ответа собеседника…",
    NEGOTIATING: "Соединение…",
    ACTIVE: state.call.video
      ? "Видео и аудио идут напрямую через WebRTC."
      : "Аудио идёт напрямую через WebRTC. Микрофон передаётся собеседнику.",
  };
  $("call-note").textContent = notes[status] ?? "";
  syncRemoteAudio();
  syncRemoteVideo();
}

function endCallLocally(message = null, isError = false) {
  if (state.localAudioTrack) state.localAudioTrack.enabled = false;
  stopLocalVideo();
  state.call = newCallState();
  updateCallUi();
  if (message) setStatus("session-status", message, isError);
}

function abortCall(message) {
  const callId = state.call.id;
  if (callId) sendCall("hangup", callId);
  endCallLocally(message, true);
}

async function ensureLocalAudio() {
  if (state.localAudioTrack && state.localAudioTrack.readyState === "live") {
    state.localAudioTrack.enabled = !state.call.micMuted;
    return state.localAudioTrack;
  }
  if (!navigator.mediaDevices?.getUserMedia) {
    throw new Error("Микрофон недоступен в этом браузере");
  }
  let stream;
  try {
    stream = await navigator.mediaDevices.getUserMedia({
      audio: {
        echoCancellation: true,
        noiseSuppression: true,
        autoGainControl: true,
      },
      video: false,
    });
  } catch (error) {
    throw new Error(
      "Нет доступа к микрофону: " +
        (error?.name === "NotAllowedError"
          ? "разрешите доступ в браузере"
          : errorText(error)),
    );
  }
  const track = stream.getAudioTracks()[0];
  if (!track) throw new Error("Микрофон не найден");
  if (!state.pc) {
    track.stop();
    throw new Error("Соединение не создано");
  }
  state.localAudioStream = stream;
  state.localAudioTrack = track;
  state.pc.addTrack(track, stream);
  track.enabled = !state.call.micMuted;
  return track;
}

async function ensureLocalVideo() {
  if (state.localVideoTrack && state.localVideoTrack.readyState === "live") {
    state.localVideoTrack.enabled = state.call.videoEnabled !== false;
    updateCallUi();
    return state.localVideoTrack;
  }
  if (!navigator.mediaDevices?.getUserMedia) {
    throw new Error("Камера недоступна в этом браузере");
  }
  let stream;
  try {
    stream = await navigator.mediaDevices.getUserMedia({
      video: { width: { ideal: 1280 }, height: { ideal: 720 } },
      audio: false,
    });
  } catch (error) {
    throw new Error(
      "Нет доступа к камере: " +
        (error?.name === "NotAllowedError"
          ? "разрешите доступ в приложении"
          : errorText(error)),
    );
  }
  const track = stream.getVideoTracks()[0];
  if (!track) {
    stream.getTracks().forEach((item) => item.stop());
    throw new Error("Камера не найдена");
  }
  if (!state.pc) {
    track.stop();
    throw new Error("Соединение не создано");
  }
  state.localVideoStream = stream;
  state.localVideoTrack = track;
  const existing = state.pc
    .getTransceivers()
    .find((item) => item.sender?.track?.kind === "video");
  if (existing?.sender) {
    await existing.sender.replaceTrack(track);
  } else {
    state.pc.addTrack(track, stream);
  }
  track.enabled = state.call.videoEnabled !== false;
  updateCallUi();
  return track;
}

async function ensureLocalMedia(video) {
  await ensureLocalAudio();
  if (video) await ensureLocalVideo();
}

function stopLocalVideo() {
  if (state.localVideoStream) {
    for (const track of state.localVideoStream.getTracks()) track.stop();
  }
  state.localVideoStream = null;
  state.localVideoTrack = null;
  state.remoteVideoStream = null;
  state.remoteVideoTrack = null;
  for (const id of ["remote-video", "local-video"]) {
    const video = $(id);
    video.pause();
    video.srcObject = null;
  }
}

function startCall(video) {
  if (!state.connected || !state.pc || state.call.status !== "IDLE") return;
  const callId = crypto.randomUUID();
  state.call = {
    status: "OUTGOING",
    id: callId,
    video: Boolean(video),
    videoEnabled: Boolean(video),
    micMuted: false,
  };
  updateCallUi();
  if (!sendCall("invite", callId, { video: Boolean(video) })) {
    endCallLocally("Не удалось отправить приглашение к звонку", true);
  }
}

function startAudioCall() {
  startCall(false);
}

function startVideoCall() {
  startCall(true);
}

async function acceptIncomingCall() {
  if (state.call.status !== "INCOMING") return;
  const callId = state.call.id;
  if (!callId) return;
  state.call.status = "NEGOTIATING";
  updateCallUi();
  try {
    await ensureLocalMedia(Boolean(state.call.video));
    if (state.call.id !== callId) return;
    if (!sendCall("accept", callId)) {
      throw new Error("Не удалось отправить ответ на звонок");
    }
  } catch (error) {
    if (state.call.id === callId) {
      abortCall(`Не удалось принять звонок: ${errorText(error)}`);
    }
  }
}

function rejectIncomingCall() {
  if (state.call.status !== "INCOMING") return;
  const callId = state.call.id;
  if (callId) sendCall("reject", callId);
  endCallLocally("Вызов отклонён");
}

function endCall() {
  if (state.call.status === "IDLE") return;
  const callId = state.call.id;
  if (callId) sendCall("hangup", callId);
  endCallLocally("Вызов завершён");
}

function toggleMicMuted() {
  if (
    state.call.status !== "NEGOTIATING" &&
    state.call.status !== "ACTIVE"
  ) return;
  if (!state.localAudioTrack) return;
  state.call.micMuted = !state.call.micMuted;
  state.localAudioTrack.enabled = !state.call.micMuted;
  updateCallUi();
}

function toggleVideo() {
  if (
    state.call.status !== "NEGOTIATING" &&
    state.call.status !== "ACTIVE"
  ) return;
  if (!state.call.video || !state.localVideoTrack) return;
  state.call.videoEnabled = !state.call.videoEnabled;
  state.localVideoTrack.enabled = state.call.videoEnabled;
  updateCallUi();
}

async function beginOutgoingCallNegotiation(callId) {
  try {
    await ensureLocalMedia(Boolean(state.call.video));
    if (state.call.id !== callId || state.call.status !== "NEGOTIATING") return;
    const pc = state.pc;
    if (!pc) throw new Error("Соединение не создано");
    const offer = await pc.createOffer();
    await pc.setLocalDescription(offer);
    if (state.call.id !== callId) return;
    if (!pc.localDescription) throw new Error("Локальный SDP не готов");
    if (!sendCall("offer", callId, { sdp: pc.localDescription.sdp })) {
      throw new Error("Не удалось отправить offer");
    }
  } catch (error) {
    if (state.call.id === callId) {
      abortCall(`Не удалось начать звонок: ${errorText(error)}`);
    }
  }
}

async function handleRemoteCallOffer(callId, sdp) {
  try {
    await ensureLocalMedia(Boolean(state.call.video));
    if (state.call.id !== callId || state.call.status !== "NEGOTIATING") return;
    const pc = state.pc;
    if (!pc) throw new Error("Соединение не создано");
    await pc.setRemoteDescription({ type: "offer", sdp });
    const answer = await pc.createAnswer();
    await pc.setLocalDescription(answer);
    if (state.call.id !== callId) return;
    if (!pc.localDescription) throw new Error("Локальный SDP не готов");
    if (!sendCall("answer", callId, { sdp: pc.localDescription.sdp })) {
      throw new Error("Не удалось отправить answer");
    }
    state.call.status = "ACTIVE";
    updateCallUi();
  } catch (error) {
    if (state.call.id === callId) {
      abortCall(`Не удалось принять медиа-поток: ${errorText(error)}`);
    }
  }
}

async function handleRemoteCallAnswer(callId, sdp) {
  try {
    if (state.call.id !== callId || state.call.status !== "NEGOTIATING") return;
    const pc = state.pc;
    if (!pc) throw new Error("Соединение не создано");
    await pc.setRemoteDescription({ type: "answer", sdp });
    if (state.call.id !== callId) return;
    state.call.status = "ACTIVE";
    updateCallUi();
  } catch (error) {
    if (state.call.id === callId) {
      abortCall(`Не удалось применить answer: ${errorText(error)}`);
    }
  }
}

async function handleCallMessage(json) {
  const action = typeof json.action === "string" ? json.action : "";
  const callId = typeof json.callId === "string" ? json.callId : "";
  if (!callId) return;
  switch (action) {
    case "invite": {
      if (state.call.status !== "IDLE") {
        sendCall("reject", callId);
        if (state.call.status === "OUTGOING" && state.call.id) {
          sendCall("hangup", state.call.id);
          endCallLocally("Одновременный вызов — попробуйте снова", true);
        }
        return;
      }
      state.call = {
        status: "INCOMING",
        id: callId,
        video: Boolean(json.video),
        videoEnabled: Boolean(json.video),
        micMuted: false,
      };
      updateCallUi();
      return;
    }
    case "accept": {
      if (callId !== state.call.id || state.call.status !== "OUTGOING") return;
      state.call.status = "NEGOTIATING";
      updateCallUi();
      await beginOutgoingCallNegotiation(callId);
      return;
    }
    case "offer": {
      if (callId !== state.call.id || state.call.status !== "NEGOTIATING") return;
      const sdp = typeof json.sdp === "string" ? json.sdp : "";
      if (!sdp) return;
      await handleRemoteCallOffer(callId, sdp);
      return;
    }
    case "answer": {
      if (callId !== state.call.id || state.call.status !== "NEGOTIATING") return;
      const sdp = typeof json.sdp === "string" ? json.sdp : "";
      if (!sdp) return;
      await handleRemoteCallAnswer(callId, sdp);
      return;
    }
    case "reject": {
      if (callId !== state.call.id) return;
      endCallLocally("Вызов отклонён");
      return;
    }
    case "hangup": {
      if (callId !== state.call.id) return;
      endCallLocally("Вызов завершён");
      return;
    }
    default:
      return;
  }
}

async function createOfferFlow() {
  resetSession();
  state.mode = "offer";
  showView("offer");
  setStatus("offer-status", "Создаём WebRTC-предложение…");
  const pc = createPeerConnection();
  state.pc = pc;
  const channel = pc.createDataChannel("vsip", {
    ordered: true,
    protocol: "vsip/1",
  });
  attachDataChannel(channel, pc);

  try {
    const offer = await pc.createOffer();
    if (state.pc !== pc) return;
    await pc.setLocalDescription(offer);
    setStatus("offer-status", "Собираем ICE-кандидатов…");
    await waitForIceGathering(pc);
    if (state.pc !== pc) return;
    if (!pc.localDescription) throw new Error("Локальный SDP не готов");
    const code = await createOfferCode(
      state.identity,
      pc.localDescription.sdp,
    );
    if (state.pc !== pc) return;
    state.localCode = code;
    state.localOfferHash = await offerHash(code);
    $("offer-code").value = code;
    renderQr($("offer-qr"), code);
    $("offer-code-wrap").classList.remove("hidden");
    $("offer-answer-wrap").classList.remove("hidden");
    $("btn-apply-answer").disabled = false;
    setStatus(
      "offer-status",
      "Приглашение готово. Отправьте код собеседнику, затем вставьте его ответ.",
    );
  } catch (error) {
    console.error(error);
    if (state.pc === pc) {
      setStatus("offer-status", `Не удалось создать приглашение: ${errorText(error)}`, true);
    }
  }
}

async function applyAnswerFlow() {
  const pc = state.pc;
  if (!pc || !state.localOfferHash) {
    setStatus("offer-status", "Сначала создайте приглашение", true);
    return;
  }
  try {
    const input = $("answer-input").value;
    if (!input.trim()) throw new Error("Вставьте ответ собеседника");
    const answer = await parseInvite(input, state.localOfferHash);
    if (answer.kind !== "answer") throw new Error("Это не answer-код vSIP");
    if (state.pc !== pc) return;
    state.peer = answer;
    state.safety = await safetyCode(
      state.identity.publicKeyBytes,
      answer.publicKeyBytes,
    );
    setStatus("offer-status", "Проверяем ответ и устанавливаем соединение…");
    await pc.setRemoteDescription({ type: "answer", sdp: answer.sdp });
    if (state.pc !== pc) return;
    $("btn-apply-answer").disabled = true;
    setStatus("offer-status", "Ответ принят. Ждём открытия канала…");
  } catch (error) {
    console.error(error);
    setStatus("offer-status", errorText(error), true);
  }
}

async function acceptOfferFlow() {
  if (state.mode !== "join" || state.pc) return;
  const input = $("offer-input").value;
  try {
    if (!input.trim()) throw new Error("Вставьте код-приглашение");
    const offer = await parseInvite(input);
    if (offer.kind !== "offer") throw new Error("Это не offer-код vSIP");
    state.peer = offer;
    state.safety = await safetyCode(
      state.identity.publicKeyBytes,
      offer.publicKeyBytes,
    );
    setStatus("join-status", "Принимаем приглашение и создаём ответ…");
    const pc = createPeerConnection();
    state.pc = pc;
    await pc.setRemoteDescription({ type: "offer", sdp: offer.sdp });
    const answer = await pc.createAnswer();
    await pc.setLocalDescription(answer);
    setStatus("join-status", "Собираем ICE-кандидатов…");
    await waitForIceGathering(pc);
    if (state.pc !== pc) return;
    if (!pc.localDescription) throw new Error("Локальный SDP не готов");
    const code = await createAnswerCode(
      state.identity,
      offer.code,
      pc.localDescription.sdp,
    );
    if (state.pc !== pc) return;
    state.localCode = code;
    $("answer-code").value = code;
    renderQr($("answer-qr"), code);
    $("join-offer-wrap").classList.add("hidden");
    $("join-answer-wrap").classList.remove("hidden");
    $("btn-accept-offer").disabled = true;
    setStatus("join-status", "Ответ готов. Отправьте его пригласившему; ожидаем соединение…");
  } catch (error) {
    console.error(error);
    setStatus("join-status", errorText(error), true);
  }
}

function editName() {
  $("name-input").value = state.identity?.displayName ?? "";
  $("identity-edit").classList.remove("hidden");
  $("name-input").focus();
  $("name-input").select();
}

function saveName() {
  if (!state.identity) return;
  updateDisplayName(state.identity, $("name-input").value);
  renderIdentity();
  $("identity-edit").classList.add("hidden");
}

function bindUi() {
  $("btn-start-offer").disabled = true;
  $("btn-start-join").disabled = true;
  $("btn-start-offer").addEventListener("click", () => {
    if (state.identity) void createOfferFlow();
  });
  $("btn-start-join").addEventListener("click", () => {
    if (!state.identity) return;
    resetSession();
    state.mode = "join";
    showView("join");
    setStatus("join-status", "Вставьте код-приглашение, полученный от собеседника.");
  });
  $("offer-back").addEventListener("click", () => {
    resetSession();
    showView("home");
  });
  $("join-back").addEventListener("click", () => {
    resetSession();
    showView("home");
  });
  $("btn-end-session").addEventListener("click", () => {
    resetSession();
    showView("home");
  });
  $("btn-apply-answer").addEventListener("click", () => void applyAnswerFlow());
  $("btn-accept-offer").addEventListener("click", () => void acceptOfferFlow());
  $("btn-copy-offer").addEventListener("click", () => {
    void copyText($("offer-code").value, "offer-copy-hint");
  });
  $("btn-copy-answer").addEventListener("click", () => {
    void copyText($("answer-code").value, "join-copy-hint");
  });
  $("chat-form").addEventListener("submit", (event) => {
    event.preventDefault();
    sendChat();
  });
  $("btn-call-audio").addEventListener("click", startAudioCall);
  $("btn-call-video-start").addEventListener("click", startVideoCall);
  $("btn-call-accept").addEventListener("click", () => void acceptIncomingCall());
  $("btn-call-reject").addEventListener("click", rejectIncomingCall);
  $("btn-call-cancel").addEventListener("click", endCall);
  $("btn-call-hangup").addEventListener("click", endCall);
  $("btn-call-mute").addEventListener("click", toggleMicMuted);
  $("btn-call-video").addEventListener("click", toggleVideo);
  $("btn-help").addEventListener("click", openHelp);
  $("help-back").addEventListener("click", () => {
    showView(helpReturnView || "home");
  });
  $("btn-edit-name").addEventListener("click", editName);
  $("btn-save-name").addEventListener("click", saveName);
  $("btn-cancel-name").addEventListener("click", () => {
    $("identity-edit").classList.add("hidden");
  });
  $("name-input").addEventListener("keydown", (event) => {
    if (event.key === "Enter") saveName();
    if (event.key === "Escape") $("identity-edit").classList.add("hidden");
  });
  initSipSidebar();
}

const SIP_HISTORY_KEY = "vsip-sip-history-v1";
const sipUi = {
  available: false,
  registered: false,
  config: {},
  call: null,
  startedAt: 0,
  callStartedAt: 0,
  history: [],
  errorTimer: null,
};

function loadSipHistory() {
  try {
    const value = JSON.parse(localStorage.getItem(SIP_HISTORY_KEY) || "[]");
    return Array.isArray(value) ? value.filter((item) => item && typeof item === "object") : [];
  } catch {
    return [];
  }
}

function saveSipHistory() {
  try {
    localStorage.setItem(SIP_HISTORY_KEY, JSON.stringify(sipUi.history.slice(0, 30)));
  } catch {
    // storage may be disabled
  }
}

function showSipError(message) {
  const element = $("sip-bridge-error");
  if (!element) return;
  element.textContent = message;
  element.classList.remove("hidden");
  window.clearTimeout(sipUi.errorTimer);
  sipUi.errorTimer = window.setTimeout(() => element.classList.add("hidden"), 10000);
}

function sipSend(command) {
  if (!window.vsipNative?.sipCommand) return;
  void window.vsipNative.sipCommand(command).catch((error) => {
    showSipError(`SIP: ${errorText(error)}`);
  });
}

function sipTime(ms) {
  try {
    return new Date(ms).toLocaleString("ru-RU", {
      day: "2-digit",
      month: "2-digit",
      hour: "2-digit",
      minute: "2-digit",
    });
  } catch {
    return "—";
  }
}

function sipDuration(seconds) {
  const value = Math.max(0, Math.floor(seconds || 0));
  return `${String(Math.floor(value / 60)).padStart(2, "0")}:${String(value % 60).padStart(2, "0")}`;
}

function cleanSipRemote(remote) {
  let value = String(remote || "").trim().replace(/^<|>$/g, "");
  value = value.replace(/^(sips?):/i, "");
  const user = value.match(/^([^@;?]+)@/);
  if (user) return user[1];
  return value.split(/[;?]/)[0] || "—";
}

function fillSipConfig(config) {
  sipUi.config = { ...sipUi.config, ...config };
  $("sip-server").value = config.server ?? "";
  $("sip-port").value = config.port ?? "5060";
  $("sip-local-port").value = config.localPort ?? "5060";
  $("sip-user").value = config.user ?? "";
  $("sip-password").value = "";
  $("sip-password").placeholder = config.hasPassword ? "сохранённый" : "пароль";
  $("sip-account-label").textContent = config.user
    ? `${config.user}@${config.server}:${config.port}`
    : "SIP-клиент";
}

function setSipRegistration(event) {
  const status = event.status || "unregistered";
  sipUi.registered = status === "registered";
  const dot = $("sip-status-dot");
  dot.className = "sip-status-dot";
  let label = "Не зарегистрирован";
  if (status === "registering") {
    dot.classList.add("pending");
    label = "Регистрация…";
  } else if (status === "registered") {
    dot.classList.add("registered");
    label = "Зарегистрирован";
  } else if (status === "failed") {
    dot.classList.add("failed");
    label = `Ошибка регистрации: ${event.code || ""} ${event.reason || ""}`.trim();
  }
  $("sip-status-text").textContent = label;
  $("btn-sip-unregister").classList.toggle("hidden", !sipUi.registered);
  $("btn-sip-call").disabled = !sipUi.registered || Boolean(sipUi.call);
}

function renderSipCall() {
  const call = sipUi.call;
  const card = $("sip-call-card");
  const idle = $("sip-idle");
  if (!call) {
    card.classList.add("hidden");
    idle.classList.remove("hidden");
    $("sip-call-timer").textContent = "00:00";
    $("btn-sip-call").disabled = !sipUi.registered;
    return;
  }
  idle.classList.add("hidden");
  card.classList.remove("hidden");
  const stateLabels = {
    incoming: "Входящий звонок",
    calling: "Вызов…",
    early: "Гудки…",
    connecting: "Соединение…",
    confirmed: call.held ? "На удержании" : "Разговор",
  };
  $("sip-call-kind").textContent =
    call.direction === "in" ? "Входящий звонок" : "Исходящий звонок";
  $("sip-call-remote").textContent =
    call.remoteName || cleanSipRemote(call.remote);
  $("sip-call-state").textContent = stateLabels[call.state] || call.state || "";
  const incoming = call.state === "incoming";
  const confirmed = call.state === "confirmed";
  $("sip-incoming-actions").classList.toggle("hidden", !incoming);
  $("sip-active-actions").classList.toggle("hidden", incoming);
  $("btn-sip-mute").textContent = call.muted ? "Мик. выкл." : "Микрофон";
  $("btn-sip-mute").disabled = !confirmed;
  $("btn-sip-hold").textContent = call.held ? "Возобновить" : "Удержать";
  $("btn-sip-hold").disabled = !confirmed;
  $("sip-dtmf-details").classList.toggle("hidden", !confirmed);
  $("sip-transfer-details").classList.toggle("hidden", !confirmed);
  $("btn-sip-call").disabled = !sipUi.registered || Boolean(sipUi.call);
  $("sip-call-timer").textContent = sipUi.startedAt
    ? sipDuration((Date.now() - sipUi.startedAt) / 1000)
    : "00:00";
}

function renderSipHistory() {
  const list = $("sip-history-list");
  if (!list) return;
  list.replaceChildren();
  if (!sipUi.history.length) {
    const empty = document.createElement("div");
    empty.className = "hint";
    empty.textContent = "Пока пусто.";
    list.append(empty);
    return;
  }
  for (const item of sipUi.history.slice(0, 10)) {
    const row = document.createElement("div");
    row.className = "sip-history-item";
    const remote = document.createElement("div");
    remote.className = "remote";
    remote.textContent = `${item.direction === "in" ? "←" : "→"} ${item.remote || "—"}`;
    const meta = document.createElement("div");
    meta.className = "meta";
    meta.textContent = `${sipTime(item.at)} · ${
      item.durationSec ? sipDuration(item.durationSec) : "без разговора"
    }`;
    meta.title = item.reason || "";
    row.append(remote, meta);
    list.append(row);
  }
}

function finishSipCall() {
  const call = sipUi.call;
  if (call) {
    sipUi.history.unshift({
      remote: call.remoteName || cleanSipRemote(call.remote),
      direction: call.direction,
      at: sipUi.callStartedAt || Date.now(),
      durationSec: sipUi.startedAt
        ? Math.max(0, Math.floor((Date.now() - sipUi.startedAt) / 1000))
        : 0,
      reason: call.reason || "",
    });
    sipUi.history = sipUi.history.slice(0, 30);
    saveSipHistory();
    renderSipHistory();
  }
  sipUi.call = null;
  sipUi.startedAt = 0;
  sipUi.callStartedAt = 0;
  renderSipCall();
  renderSipHistory();
}

function handleSipEvent(event) {
  if (!event || typeof event !== "object") return;
  if (event.event === "config") {
    fillSipConfig(event);
  } else if (event.event === "registration") {
    setSipRegistration(event);
  } else if (event.event === "call") {
    const knownCall = sipUi.call && sipUi.call.id === event.id;
    if (event.state === "disconnected") {
      if (!knownCall) return;
      sipUi.call = { ...event };
      finishSipCall();
      return;
    }
    // События неизвестного вызова не должны ломать уже активный звонок
    // (например, 486 на внутренний цикл собственного номера).
    if (!knownCall) {
      if (sipUi.call) return;
      sipUi.callStartedAt = Date.now();
      sipUi.startedAt = 0;
    }
    sipUi.call = { ...event };
    if (event.state === "confirmed" && !sipUi.startedAt) {
      sipUi.startedAt = Date.now();
    }
    renderSipCall();
  } else if (event.event === "state") {
    if (typeof event.muted === "boolean" && sipUi.call) {
      sipUi.call.muted = event.muted;
      renderSipCall();
    }
  } else if (event.event === "error") {
    showSipError(event.message || "Ошибка SIP");
  } else if (event.event === "bridge-exit") {
    showSipError(
      "SIP-мост остановлен" + (event.message ? `: ${event.message.slice(-200)}` : ""),
    );
    sipUi.registered = false;
    setSipRegistration({ status: "unregistered" });
  }
}

function initSipSidebar() {
  const sidebar = $("sip-sidebar");
  const native = window.vsipNative;
  if (!native?.sipStart || !native?.sipCommand || !native?.onSipEvent) {
    $("sip-unavailable").classList.remove("hidden");
    sidebar.querySelectorAll("button, input").forEach((element) => {
      element.disabled = true;
    });
    return;
  }
  sipUi.available = true;
  sipUi.history = loadSipHistory();
  for (const digit of ["1", "2", "3", "4", "5", "6", "7", "8", "9", "*", "0", "#"]) {
    const button = document.createElement("button");
    button.type = "button";
    button.className = "sip-key";
    button.textContent = digit;
    button.addEventListener("click", () => {
      const target = $("sip-target");
      target.value += digit;
      target.focus();
    });
    $("sip-keypad").append(button);
  }
  const register = () => {
    const settings = {
      server: $("sip-server").value.trim(),
      port: $("sip-port").value.trim(),
      local_port: $("sip-local-port").value.trim(),
      user: $("sip-user").value.trim(),
      password: $("sip-password").value,
    };
    sipSend({ cmd: "register", settings });
    $("sip-password").value = "";
  };
  const call = () => {
    const target = $("sip-target").value.trim();
    if (!target) return;
    sipSend({ cmd: "call", target });
  };
  $("btn-sip-register").addEventListener("click", register);
  $("btn-sip-save").addEventListener("click", register);
  $("btn-sip-unregister").addEventListener("click", () => sipSend({ cmd: "unregister" }));
  $("btn-sip-call").addEventListener("click", call);
  $("sip-target").addEventListener("keydown", (event) => {
    if (event.key === "Enter") call();
  });
  $("btn-sip-answer").addEventListener("click", () => sipSend({ cmd: "answer" }));
  $("btn-sip-reject").addEventListener("click", () => sipSend({ cmd: "hangup" }));
  $("btn-sip-hangup").addEventListener("click", () => sipSend({ cmd: "hangup" }));
  $("btn-sip-mute").addEventListener("click", () => {
    sipSend({ cmd: "mute", muted: !sipUi.call?.muted });
  });
  $("btn-sip-hold").addEventListener("click", () => {
    sipSend({ cmd: "hold", held: !sipUi.call?.held });
  });
  $("btn-sip-dtmf-send").addEventListener("click", () => {
    const digits = $("sip-dtmf-input").value.trim();
    if (!digits) return;
    sipSend({ cmd: "dtmf", digits });
    $("sip-dtmf-input").value = "";
  });
  $("btn-sip-transfer").addEventListener("click", () => {
    const target = $("sip-transfer-input").value.trim();
    if (!target) return;
    sipSend({ cmd: "transfer", target });
    $("sip-transfer-input").value = "";
  });
  window.setInterval(() => {
    if (sipUi.call?.state === "confirmed" && sipUi.startedAt) {
      $("sip-call-timer").textContent = sipDuration(
        (Date.now() - sipUi.startedAt) / 1000,
      );
    }
  }, 500);
  renderSipHistory();
  $("btn-sip-call").disabled = true;
  native.onSipEvent(handleSipEvent);
  void native.sipStart().then((ok) => {
    if (!ok) showSipError("Не удалось запустить SIP-мост");
  }).catch((error) => showSipError(`SIP: ${errorText(error)}`));
}

async function init() {
  bindUi();
  showView("home");
  updateCallUi();
  try {
    state.identity = await getOrCreateIdentity();
    renderIdentity();
    $("btn-start-offer").disabled = false;
    $("btn-start-join").disabled = false;
  } catch (error) {
    console.error(error);
    $("identity-name").textContent = "Ошибка инициализации";
    const warning = $("identity-warning");
    warning.textContent = `Не удалось создать ключ устройства: ${errorText(error)}`;
    warning.classList.remove("hidden");
  }
}

void init();

// Небольшой read-only снимок для диагностики и браузерных автотестов.
// Он не раскрывает ключи; используется только из этой локальной страницы.
window.vsipPreview = {
  snapshot() {
    return {
      view: document.body.dataset.view,
      connected: state.connected,
      call: { ...state.call },
      localAudio: state.localAudioTrack
        ? {
            readyState: state.localAudioTrack.readyState,
            enabled: state.localAudioTrack.enabled,
            muted: state.localAudioTrack.muted,
          }
        : null,
      remoteAudio: state.remoteStream
        ? state.remoteStream.getAudioTracks().map((track) => ({
            readyState: track.readyState,
            muted: track.muted,
          }))
        : [],
      localVideo: state.localVideoTrack
        ? {
            enabled: state.localVideoTrack.enabled,
            readyState: state.localVideoTrack.readyState,
          }
        : null,
      remoteVideo: state.remoteVideoTrack
        ? {
            enabled: state.remoteVideoTrack.enabled,
            readyState: state.remoteVideoTrack.readyState,
          }
        : null,
      messages: state.messages.length,
    };
  },
  async audioStats() {
    if (!state.pc) return null;
    const stats = await state.pc.getStats();
    const result = {
      inboundAudioBytes: 0,
      outboundAudioBytes: 0,
      inboundAudioPackets: 0,
      outboundAudioPackets: 0,
    };
    stats.forEach((report) => {
      if (report.type === "inbound-rtp" && report.kind === "audio") {
        result.inboundAudioBytes += report.bytesReceived ?? 0;
        result.inboundAudioPackets += report.packetsReceived ?? 0;
      }
      if (report.type === "outbound-rtp" && report.kind === "audio") {
        result.outboundAudioBytes += report.bytesSent ?? 0;
        result.outboundAudioPackets += report.packetsSent ?? 0;
      }
    });
    return result;
  },
};
