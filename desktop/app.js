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
};

function showView(name) {
  for (const view of ["home", "offer", "join", "session"]) {
    $(`view-${view}`).classList.toggle("hidden", view !== name);
  }
  document.body.dataset.view = name;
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
    setPill("не подключено");
    setChatEnabled(false);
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
  if (!json || json.v !== 1 || json.type !== "chat") return;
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
  $("btn-edit-name").addEventListener("click", editName);
  $("btn-save-name").addEventListener("click", saveName);
  $("btn-cancel-name").addEventListener("click", () => {
    $("identity-edit").classList.add("hidden");
  });
  $("name-input").addEventListener("keydown", (event) => {
    if (event.key === "Enter") saveName();
    if (event.key === "Escape") $("identity-edit").classList.add("hidden");
  });
}

async function init() {
  bindUi();
  showView("home");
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
