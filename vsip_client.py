"""
vsip_client.py — SIP-клиент на pjsua2 (v1.8).

Функциональность:
  • Регистрация на IP-АТС, входящие и исходящие аудиозвонки
  • Аудио через PJSIP, выбор устройств, mute микрофона, громкость
  • Трей, TTS-озвучка, бипер, настройки
  • Аппаратный профиль (аудио + камеры), проверка камеры
  • Логирование в файл (%LOCALAPPDATA%\\SipClient\\logs)

Архитектурные особенности:
  • PJSIP работает в режиме mainThreadOnly и опрашивается из Tk
    (рекомендуемый режим для Python-приложений).
  • Все фоновые потоки (сканер камер, предпросмотр, трей) не трогают
    Tk напрямую, а складывают события в очередь _ui_queue.
  • Ссылки на объекты Call/Account хранятся до завершения вызова.

Запуск:
    python vsip_client.py
"""

import copy
import ipaddress
import logging
import os
import queue
import socket
import sys
import threading
import time
import tkinter as tk
import webbrowser
from tkinter import messagebox

from PIL import Image, ImageDraw, ImageTk
import pystray
from pystray import MenuItem as item

import pjsua2 as pj

import applog
import hw_detect
from constants import (
    APP_VERSION, AUTHOR_VK_URL,
    TRAY_GRAY, TRAY_GREEN, TRAY_YELLOW, TRAY_RED,
    BAND_YELLOW, BAND_ORANGE, BAND_RED,
    PJSIP_LOG_LEVEL, DEBUG,
)
from utils import swig_err, DIGITS_RE, resource_path
from config import SipConfig, CONFIG_FILE

logger = logging.getLogger(__name__)

try:
    import cv2
    _HAS_CV2 = True
except ImportError:
    cv2 = None
    _HAS_CV2 = False


# ======================================================================
# УТИЛИТЫ
# ======================================================================
def _valid_ipv4(s):
    if not s:
        return False
    try:
        ipaddress.IPv4Address(s)
        return True
    except Exception:
        return False


def _parse_port(value, default=5060, allow_zero=False):
    try:
        port = int(str(value).strip())
    except (TypeError, ValueError):
        return default
    if port < 0 or port > 65535:
        return default
    if port == 0 and not allow_zero:
        return default
    return port


def _host_port(host, port):
    port_s = str(port).strip()
    if not port_s or port_s == '5060':
        return host
    return f"{host}:{port_s}"


# ======================================================================
# ИКОНКИ
# ======================================================================
def make_icon_image(size=256):
    img = Image.new('RGBA', (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    m = int(size * 0.06)
    gap = max(1, int(size * 0.025))
    band_h = (size - 2 * m - 2 * gap) / 3.0
    r = int(size * 0.08)
    d.rounded_rectangle((m, m, size - m, m + band_h),
                        radius=r, fill=BAND_YELLOW)
    d.rounded_rectangle((m, m + band_h + gap, size - m, m + 2 * band_h + gap),
                        radius=r, fill=BAND_ORANGE)
    d.rounded_rectangle((m, m + 2 * band_h + 2 * gap, size - m, size - m),
                        radius=r, fill=BAND_RED)
    return img


def ensure_ico_file(path='app.ico'):
    if os.path.exists(path):
        return path
    try:
        make_icon_image(256).save(path, format='ICO',
                                  sizes=[(s, s) for s in
                                         (16, 32, 64, 128, 256)])
    except Exception:
        logger.warning('Не удалось создать %s', path, exc_info=True)
    return path


def make_tray_icon(color=TRAY_GRAY, size=64):
    img = Image.new('RGBA', (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    d.ellipse([4, 4, size - 4, size - 4], fill=color)
    cx = cy = size / 2
    r = size * 0.22
    d.arc([cx - r, cy - r * 1.2, cx + r, cy + r * 0.8],
          start=210, end=330, fill='white',
          width=max(2, int(size * 0.09)))
    return img


# ======================================================================
# TTS
# ======================================================================
class Speaker:
    def __init__(self, enabled=True):
        self.enabled = enabled
        self.queue = queue.Queue()
        self.available = False
        self.voice_name = "—"
        self.backend = "—"
        self._stopped = False
        threading.Thread(target=self._worker, daemon=True,
                         name='vsip-tts').start()

    def _worker(self):
        pythoncom = None
        try:
            import pythoncom as _pythoncom
            import win32com.client
            pythoncom = _pythoncom
            pythoncom.CoInitialize()

            voice = win32com.client.Dispatch("SAPI.SpVoice")
            name = "(default)"
            try:
                voices = voice.GetVoices()
                for i in range(voices.Count):
                    v = voices.Item(i)
                    desc = v.GetDescription()
                    if any(x in desc.lower() for x in
                           ('russian', 'irina', 'pavel', 'ru-')):
                        voice.Voice = v
                        name = desc
                        break
            except Exception:
                logger.debug('Не удалось выбрать русский голос SAPI',
                             exc_info=True)
            voice.Rate = 0
            voice.Volume = 100
            self.voice_name = name
            self.backend = "SAPI"
            self.available = True
            logger.info('TTS доступен: %s', name)

            while not self._stopped:
                try:
                    text = self.queue.get(timeout=0.5)
                except queue.Empty:
                    continue
                if text is None:
                    break
                if self.enabled and text:
                    try:
                        voice.Speak(text, 0)
                    except Exception:
                        logger.exception('Ошибка SAPI.Speak')
        except Exception:
            logger.exception('SAPI/TTS недоступен')
        finally:
            if pythoncom is not None:
                try:
                    pythoncom.CoUninitialize()
                except Exception:
                    pass

    def set_enabled(self, enabled):
        self.enabled = bool(enabled)

    def say(self, text):
        if self.enabled and text:
            self.queue.put(text)

    def stop(self):
        self._stopped = True
        self.queue.put(None)


# ======================================================================
# БИППЕР
# ======================================================================
class Beeper:
    def __init__(self, enabled=True):
        self.enabled = enabled
        self.queue = queue.Queue()
        self.available = False
        self._stopped = False
        try:
            import winsound
            self._winsound = winsound
            self.available = True
        except ImportError:
            self._winsound = None
            return
        threading.Thread(target=self._worker, daemon=True,
                         name='vsip-beeper').start()

    def _worker(self):
        while not self._stopped:
            try:
                freq, dur = self.queue.get(timeout=0.5)
            except queue.Empty:
                continue
            if freq is None:
                break
            if self.enabled:
                try:
                    self._winsound.Beep(int(freq), int(dur))
                except Exception:
                    pass

    def set_enabled(self, enabled):
        self.enabled = bool(enabled)

    def beep(self, freq=1200, dur=35):
        if self.enabled and self.available:
            self.queue.put((freq, dur))

    def stop(self):
        self._stopped = True
        self.queue.put((None, None))


# ======================================================================
# PJSUA2
# ======================================================================
class SipAccount(pj.Account):
    def __init__(self, client):
        super().__init__()
        self.client = client

    def onRegState(self, prm):
        try:
            info = self.getInfo()
            code = int(info.regStatus)
            text = str(info.regStatusText)
        except Exception:
            logger.exception('onRegState')
            return
        logger.info('SIP REGISTER: %s %s', code, text)
        self.client._post('reg_state', code, text)

    def onIncomingCall(self, prm):
        logger.info('Входящий вызов id=%s', prm.callId)
        try:
            call = SipCall(self, prm.callId)
            self.client._register_call(call)
            self.client._post('incoming_call', call)
        except Exception:
            logger.exception('onIncomingCall')

    def onInstantMessage(self, prm):
        text = prm.msgBody or ""
        sender = prm.fromUri or "?"
        self.client._post('im', text, sender)


class SipCall(pj.Call):
    def __init__(self, acc, call_id=pj.PJSUA_INVALID_ID):
        super().__init__(acc, call_id)
        self.acc = acc
        self.client = acc.client
        self.state = None
        self._media_lock = threading.RLock()
        self._audio_media = None
        self._capture = None
        self._playback = None
        self._audio_index = None
        self._audio_connected = False
        self._mic_muted = bool(getattr(self.client, '_mic_muted', False))

    def onCallState(self, prm):
        try:
            ci = self.getInfo()
            state = int(ci.state)
            text = str(ci.stateText)
        except Exception:
            logger.exception('onCallState')
            return
        self.state = state
        logger.info('Состояние вызова: %s (%s)', state, text)
        if state == pj.PJSIP_INV_STATE_DISCONNECTED:
            self._teardown_audio()
        self.client._post('call_state', self, state)

    def onCallMediaState(self, prm):
        try:
            ci = self.getInfo()
        except Exception:
            logger.exception('onCallMediaState')
            return
        active_index = None
        for media in ci.media:
            if (media.type == pj.PJMEDIA_TYPE_AUDIO
                    and media.status == pj.PJSUA_CALL_MEDIA_ACTIVE):
                active_index = media.index
                break
        self._sync_audio(active_index)

    def _sync_audio(self, media_index):
        with self._media_lock:
            if media_index is None:
                self._teardown_audio_locked()
                return
            if (self._audio_connected
                    and self._audio_index == media_index):
                return

            self._teardown_audio_locked()
            try:
                ep = self.client.ep or pj.Endpoint.instance()
                mgr = ep.audDevManager()
                cap = mgr.getCaptureDevMedia()
                play = mgr.getPlaybackDevMedia()
                am = self.getAudioMedia(media_index)
                if not self._mic_muted:
                    cap.startTransmit(am)
                am.startTransmit(play)
                self._audio_media = am
                self._capture = cap
                self._playback = play
                self._audio_index = media_index
                self._audio_connected = True
                logger.info('Аудио подключено (media #%s)', media_index)
                self.client._post('audio_connected', self)
            except Exception:
                logger.exception('Не удалось подключить аудио')
                self._teardown_audio_locked()

    def _teardown_audio(self):
        with self._media_lock:
            self._teardown_audio_locked()

    def _teardown_audio_locked(self):
        if self._capture is not None and self._audio_media is not None:
            try:
                self._capture.stopTransmit(self._audio_media)
            except Exception:
                pass
        if self._playback is not None and self._audio_media is not None:
            try:
                self._audio_media.stopTransmit(self._playback)
            except Exception:
                pass
        self._audio_media = None
        self._capture = None
        self._playback = None
        self._audio_index = None
        self._audio_connected = False

    def set_mic_muted(self, muted):
        with self._media_lock:
            muted = bool(muted)
            if muted == self._mic_muted:
                return
            self._mic_muted = muted
            if not (self._audio_connected
                    and self._capture is not None
                    and self._audio_media is not None):
                return
            try:
                if muted:
                    self._capture.stopTransmit(self._audio_media)
                else:
                    self._capture.startTransmit(self._audio_media)
            except Exception:
                logger.exception('Не удалось изменить состояние микрофона')

    def send_message(self, text):
        try:
            remote = (self.getInfo().remoteUri or "").strip("<>").strip()
            if not remote:
                return False
            tx = pj.SipTxOption()
            tx.targetUri = remote
            tx.contentType = "text/plain; charset=utf-8"
            tx.msgBody = text
            self.acc.sendRequest(tx)
            return True
        except Exception as e:
            logger.warning('SIP MESSAGE: %s', swig_err(e))
            return False


# ======================================================================
# ГЛАВНОЕ ОКНО
# ======================================================================
class SipClient:
    def __init__(self, root):
        self.root = root
        root.title("vSIP Client")
        root.geometry("380x640")
        root.configure(bg='#1C1E22')
        root.resizable(False, False)

        self.ep = None
        self.acc = None
        self.domain = None
        self.current_call = None
        self.incoming_call = None
        self._registered = False
        self._mic_muted = False
        self._use_null_audio = False
        self._bound_ip = ''
        self._reg_port = ''

        # Очередь событий от PJSIP-колбэков, трея, фоновых потоков.
        self._ui_queue = queue.Queue()
        self._tick_id = None
        self._quitting = False
        self._event_handlers = {
            'reg_state': self._ev_reg_state,
            'incoming_call': self._ev_incoming_call,
            'call_state': self._ev_call_state,
            'audio_connected': self._ev_audio_connected,
            'im': self._ev_im,
            'log': self._ev_log,
            'hw_scan': self._ev_hw_scan,
            'restore': self._ev_restore,
            'settings': self._ev_settings,
            'show_hw': self._ev_show_hw,
            'quit': self._ev_quit,
            'tray_failed': self._ev_tray_failed,
        }

        # Реестр вызовов: держит Python-обёртки до DISCONNECTED.
        self._calls = {}
        self._calls_lock = threading.Lock()

        self._incoming_win = None

        self.hw_profile = None
        self._hw_scan_thread = None

        self.tray_icon = None
        self.tray_thread = None
        self._tray_color = TRAY_GRAY
        self._tray_tooltip = "vSIP Client — не зарегистрирован"
        self._in_tray = False

        self.cfg = SipConfig()

        self.speaker = Speaker(enabled=self.cfg.voice)
        self.beeper = Beeper(enabled=self.cfg.beep)

        self.number_var = tk.StringVar(value='')

        self._build_ui()

        self._init_pjsua()
        self._tick()

        root.bind('<Unmap>', self._on_minimize)
        root.protocol('WM_DELETE_WINDOW', self._on_close)

        if self.cfg.auto_register and self.cfg.user and self.cfg.password:
            root.after(700, self._auto_register)

    # ==================================================================
    # UI
    # ==================================================================
    def _build_ui(self):
        top = tk.Frame(self.root, bg='#1C1E22')
        top.pack(fill='x', padx=10, pady=(10, 4))

        self.status_label = tk.Label(
            top, text="● Не зарегистрирован",
            bg='#1C1E22', fg='#A0A0A0',
            font=('Segoe UI', 10, 'bold'))
        self.status_label.pack(side='left')

        tk.Button(top, text='Настройки', command=self.open_settings,
                  bg='#505258', fg='white', bd=0, padx=8, pady=2,
                  activebackground='#606268', activeforeground='white',
                  font=('Segoe UI', 9)).pack(side='right')

        mid = tk.Frame(self.root, bg='#1C1E22')
        mid.pack(fill='x', padx=10, pady=4)

        tk.Label(mid, text='Номер:', bg='#1C1E22', fg='#E0E2E8',
                 font=('Segoe UI', 10)).pack(side='left')
        self.number_entry = tk.Entry(
            mid, textvariable=self.number_var, font=('Segoe UI', 14),
            bg='#2E3035', fg='white', insertbackground='white', bd=0)
        self.number_entry.pack(side='left', fill='x', expand=True, padx=6)
        self.number_entry.bind('<Return>', lambda e: self.on_call())

        row1 = tk.Frame(self.root, bg='#1C1E22')
        row1.pack(fill='x', padx=10, pady=4)

        self.call_btn = tk.Button(
            row1, text='📞  Позвонить', command=self.on_call,
            bg='#2E7D32', fg='white', bd=0, padx=12, pady=8,
            activebackground='#256428', activeforeground='white',
            font=('Segoe UI', 10, 'bold'), state='disabled')
        self.call_btn.pack(side='left', fill='x', expand=True, padx=(0, 3))

        self.hangup_btn = tk.Button(
            row1, text='✕  Сбросить', command=self.on_hangup,
            bg='#B71C1C', fg='white', bd=0, padx=12, pady=8,
            activebackground='#8A1515', activeforeground='white',
            font=('Segoe UI', 10, 'bold'), state='disabled')
        self.hangup_btn.pack(side='left', fill='x', expand=True, padx=(3, 0))

        row2 = tk.Frame(self.root, bg='#1C1E22')
        row2.pack(fill='x', padx=10, pady=4)

        self.mic_btn = tk.Button(
            row2, text='🎤  Микрофон', command=self._toggle_mic_mute,
            bg='#505258', fg='white', bd=0, padx=10, pady=6,
            activebackground='#606268', activeforeground='white',
            font=('Segoe UI', 9))
        self.mic_btn.pack(side='left', fill='x', expand=True, padx=(0, 3))

        self.hw_btn = tk.Button(
            row2, text='🖥  Профиль ПК', command=self.show_hw_profile,
            bg='#505258', fg='white', bd=0, padx=10, pady=6,
            activebackground='#606268', activeforeground='white',
            font=('Segoe UI', 9))
        self.hw_btn.pack(side='left', fill='x', expand=True, padx=3)

        self.video_btn = tk.Button(
            row2, text='📷  Видео', command=self.open_video_test,
            bg='#505258', fg='white', bd=0, padx=10, pady=6,
            activebackground='#606268', activeforeground='white',
            font=('Segoe UI', 9))
        self.video_btn.pack(side='left', fill='x', expand=True, padx=(3, 0))

        reg_row = tk.Frame(self.root, bg='#1C1E22')
        reg_row.pack(fill='x', padx=10, pady=4)

        self.reg_btn = tk.Button(
            reg_row, text='🔗  Регистрация', command=self.register_account,
            bg='#1565C0', fg='white', bd=0, padx=12, pady=8,
            activebackground='#0D47A1', activeforeground='white',
            font=('Segoe UI', 10, 'bold'))
        self.reg_btn.pack(fill='x')

        self.bind_label = tk.Label(
            self.root, text='IP: —',
            bg='#1C1E22', fg='#7A7C82',
            font=('Consolas', 8))
        self.bind_label.pack(fill='x', padx=10)

        log_frame = tk.Frame(self.root, bg='#1C1E22')
        log_frame.pack(fill='both', expand=True, padx=10, pady=(8, 10))
        tk.Label(log_frame, text='Журнал:', bg='#1C1E22', fg='#E0E2E8',
                 font=('Segoe UI', 9)).pack(anchor='w')

        text_frame = tk.Frame(log_frame, bg='#0E1014')
        text_frame.pack(fill='both', expand=True, pady=(2, 0))
        self.log_text = tk.Text(
            text_frame, bg='#0E1014', fg='#C8CAD0',
            font=('Consolas', 9), bd=0, height=13, wrap='word',
            state='disabled')
        self.log_text.pack(side='left', fill='both', expand=True)
        scroll = tk.Scrollbar(text_frame, command=self.log_text.yview)
        scroll.pack(side='right', fill='y')
        self.log_text.configure(yscrollcommand=scroll.set)

    def log(self, msg):
        line = f"{time.strftime('%H:%M:%S')} {msg}"
        logger.info(msg)
        try:
            self.log_text.configure(state='normal')
            self.log_text.insert('end', line + '\n')
            # Не даём журналу расти бесконечно.
            lines = int(self.log_text.index('end-1c').split('.')[0])
            if lines > 2000:
                self.log_text.delete('1.0', f'{lines - 1500}.0')
            self.log_text.see('end')
            self.log_text.configure(state='disabled')
        except Exception:
            logger.debug('UI-журнал недоступен', exc_info=True)

    # ==================================================================
    # СОБЫТИЯ / ЦИКЛ ОБСЛУЖИВАНИЯ
    # ==================================================================
    def _post(self, name, *args):
        self._ui_queue.put((name, args))

    def _tick(self):
        self._tick_id = None
        if self._quitting:
            return
        if self.ep is not None:
            try:
                self.ep.libHandleEvents(0)
            except Exception:
                logger.exception('libHandleEvents')
        self._drain_ui_events()
        if self._quitting:
            return
        try:
            if self.root.winfo_exists():
                self._tick_id = self.root.after(20, self._tick)
        except Exception:
            self._tick_id = None

    def _drain_ui_events(self):
        while True:
            try:
                name, args = self._ui_queue.get_nowait()
            except queue.Empty:
                break
            handler = self._event_handlers.get(name)
            if handler is None:
                logger.warning('Неизвестное событие: %s', name)
                continue
            try:
                handler(*args)
            except Exception:
                logger.exception('Обработка события %s', name)
            if self._quitting:
                break

    def _ev_reg_state(self, code, text):
        self._on_reg_state(code, text)

    def _ev_incoming_call(self, call):
        self._on_incoming_call(call)

    def _ev_call_state(self, call, state):
        self._on_call_state(call, state)

    def _ev_audio_connected(self, call):
        self.log("[SIP] ✓ Аудио активно")

    def _ev_im(self, text, sender):
        self.log(f"[CHAT] ← {sender}: {text[:80]}")

    def _ev_log(self, message):
        self.log(message)

    def _ev_hw_scan(self, profile, error):
        if error:
            self.log(f"[HW] Ошибка сканирования: {error}")
            return
        self.hw_profile = profile
        self.log(f"[HW] Профиль обновлён: камер {len(profile.cameras)}")

    def _ev_restore(self):
        self._restore_from_tray()

    def _ev_settings(self):
        self._restore_from_tray()
        self.open_settings()

    def _ev_show_hw(self):
        self._restore_from_tray()
        self.show_hw_profile()

    def _ev_quit(self):
        self._quit()

    def _ev_tray_failed(self):
        self.log('[TRAY] Трей недоступен — окно восстановлено')
        if self._in_tray:
            self._restore_from_tray()

    def _has_active_call(self):
        return (self.current_call is not None
                or self.incoming_call is not None)

    def _register_call(self, call):
        with self._calls_lock:
            self._calls[id(call)] = call

    def _unregister_call(self, call):
        with self._calls_lock:
            return self._calls.pop(id(call), None) is not None

    def _iter_calls(self):
        with self._calls_lock:
            return list(self._calls.values())

    # ==================================================================
    # PJSUA2
    # ==================================================================
    def _init_pjsua(self):
        try:
            self.log("[INIT] Создание Endpoint...")
            self.ep = pj.Endpoint()
            self.ep.libCreate()

            ep_cfg = pj.EpConfig()
            ep_cfg.uaConfig.userAgent = f"vSIPClient/{APP_VERSION}"
            ep_cfg.uaConfig.threadCnt = 0
            ep_cfg.uaConfig.mainThreadOnly = True

            try:
                ep_cfg.logConfig.level = PJSIP_LOG_LEVEL
                ep_cfg.logConfig.consoleLevel = (
                    PJSIP_LOG_LEVEL if sys.stderr is not None else 0)
                ep_cfg.logConfig.filename = str(
                    applog.prepare_pjsip_log())
            except Exception:
                logger.warning('Не удалось настроить лог PJSIP',
                               exc_info=True)

            q = self.cfg.qos
            med = ep_cfg.medConfig
            med.noVad = bool(q.get('no_vad', True))
            med.jbInit = int(q.get('jb_init', 80))
            med.jbMinPre = int(q.get('jb_min_pre', 40))
            med.jbMaxPre = int(q.get('jb_max_pre', 400))
            med.jbMax = int(q.get('jb_max', 800))
            med.ecTailLen = int(q.get('ec_tail_len', 300))
            try:
                med.ecOptions = int(q.get('ec_options', 5))
            except Exception:
                pass
            med.sndRecLatency = int(q.get('snd_rec_latency', 50))
            med.sndPlayLatency = int(q.get('snd_play_latency', 50))
            clock_rate = int(q.get('clock_rate', 8000))
            med.clockRate = clock_rate
            try:
                med.sndClockRate = int(
                    q.get('snd_clock_rate', clock_rate))
            except Exception:
                pass
            self.log(f"[AUDIO] clockRate={med.clockRate} "
                     f"sndClockRate={med.sndClockRate}")

            stun = self.cfg.stun_server.strip()
            if stun:
                ep_cfg.uaConfig.stunServer.append(stun)
                self.log(f"[NAT] STUN: {stun}")
            else:
                self.log("[NAT] STUN отключён")
            self.log(f"[NAT] ICE={self.cfg.enable_ice} "
                     f"TURN={self.cfg.enable_turn}")

            local_ip = (getattr(self.cfg, 'local_ip', '') or '').strip()
            if local_ip and not _valid_ipv4(local_ip):
                self.log(f"[INIT] некорректный local_ip {local_ip!r} — игнор")
                local_ip = ''
            if not local_ip:
                local_ip = self._detect_lan_ip(
                    self.cfg.server, self.cfg.port)
                self.log(f"[INIT] автоопределение IP: {local_ip!r}")
            self._bound_ip = local_ip or ''

            self.ep.libInit(ep_cfg)

            # Транспорт: пробуем заданный IP/порт, затем разумные фолбэки.
            local_port = _parse_port(
                self.cfg.local_port, default=5060, allow_zero=True)
            attempts = []
            if local_ip:
                attempts.append((local_ip, local_port))
            else:
                attempts.append(('', local_port))
            if local_ip:
                attempts.append(('', local_port))
            if local_port != 0:
                if local_ip:
                    attempts.append((local_ip, 0))
                attempts.append(('', 0))

            last_err = None
            bound = ''
            actual_port = local_port
            seen = set()
            for use_ip, port in attempts:
                if (use_ip, port) in seen:
                    continue
                seen.add((use_ip, port))
                tc = pj.TransportConfig()
                tc.port = port
                if use_ip:
                    tc.boundAddress = use_ip
                try:
                    self.ep.transportCreate(pj.PJSIP_TRANSPORT_UDP, tc)
                    bound = use_ip
                    actual_port = port
                    last_err = None
                    break
                except Exception as e:
                    last_err = e
                    self.log(f"[INIT] transport {use_ip or 'auto'}:{port} — "
                             f"{swig_err(e)}")
            if last_err is not None:
                raise last_err

            self.ep.libStart()
            self.log("[SIP] Стек запущен")
            self._set_bind_label(bound, actual_port)

        except Exception as e:
            self.log(f"[PJSUA2] Ошибка инициализации: {swig_err(e)}")
            logger.exception('Ошибка инициализации PJSIP')
            try:
                if getattr(self, 'ep', None) is not None:
                    self.ep.libDestroy()
            except Exception:
                pass
            self.ep = None
            return

        # Пост-инициализационные шаги не должны убивать уже запущенный стек.
        try:
            self._apply_codecs()
        except Exception:
            logger.exception('Применение кодеков')
        try:
            self._load_hardware_profile()
        except Exception:
            logger.exception('Загрузка аппаратного профиля')

    def _set_bind_label(self, bound_ip, port):
        ip_text = bound_ip or 'авто'
        if port == 0:
            port_text = 'авто'
        else:
            port_text = str(port)
        text = f"IP: {ip_text}  порт: {port_text}"
        try:
            self.bind_label.configure(
                text=text, fg='#7fff9f' if bound_ip else '#ff9f00')
        except Exception:
            pass

    @staticmethod
    def _detect_lan_ip(server=None, port=5060):
        """IP интерфейса, через который есть маршрут к SIP-серверу."""
        port = _parse_port(port, default=5060)

        def route_ip(target, target_port):
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            try:
                s.settimeout(0.4)
                s.connect((target, int(target_port)))
                return s.getsockname()[0]
            finally:
                s.close()

        if server:
            try:
                infos = socket.getaddrinfo(
                    server, port, socket.AF_INET, socket.SOCK_DGRAM)
                for info in infos:
                    target = info[4][0]
                    try:
                        ip = route_ip(target, port)
                        if _valid_ipv4(ip):
                            return ip
                    except Exception:
                        continue
            except Exception as e:
                logger.debug('Маршрут к %s:%s: %s', server, port, e)

        for target, target_port in (('8.8.8.8', 53), ('1.1.1.1', 53)):
            try:
                ip = route_ip(target, target_port)
                if _valid_ipv4(ip):
                    return ip
            except Exception:
                continue

        try:
            hostname = socket.gethostname()
            _, _, ips = socket.gethostbyname_ex(hostname)
            for ip in ips:
                if (not _valid_ipv4(ip) or ip.startswith('127.')
                        or ip.startswith('169.254.')):
                    continue
                return ip
        except Exception as e:
            logger.debug('gethostbyname_ex: %s', e)
        return None

    def _load_hardware_profile(self):
        try:
            self.hw_profile = hw_detect.HardwareDetector(
                self.ep).detect_audio_only()
        except Exception as e:
            self.log(f"[HW] Ошибка: {swig_err(e)}")
            logger.exception('detect_audio_only')
            self.hw_profile = None
        self._apply_hardware_profile()
        self._start_hw_scan(force=False)

    def _start_hw_scan(self, force=False):
        if self.hw_profile is None:
            return
        if (self._hw_scan_thread is not None
                and self._hw_scan_thread.is_alive()):
            self.log("[HW] Сканирование уже выполняется")
            return
        base_profile = copy.deepcopy(self.hw_profile)

        def worker():
            try:
                result = hw_detect.complete_profile(
                    base_profile, force=force)
            except Exception as e:
                logger.exception('Сканирование камер')
                self._post('hw_scan', None, swig_err(e))
                return
            self._post('hw_scan', result, None)

        self.log("[HW] Сканирование камер в фоне…")
        self._hw_scan_thread = threading.Thread(
            target=worker, daemon=True, name='vsip-hw-scan')
        self._hw_scan_thread.start()

    def _apply_hardware_profile(self):
        if self.hw_profile is None:
            self.log("[AUDIO] Профиль недоступен — null-device")
            self._set_null_audio_dev()
            return
        mgr = None
        try:
            mgr = self.ep.audDevManager()
            cap = self.hw_profile.audio_capture
            play = self.hw_profile.audio_playback

            if cap is not None and isinstance(cap.id, int):
                try:
                    mgr.setCaptureDev(cap.id)
                    self.log(f"[AUDIO] Capture = #{cap.id} '{cap.name}'")
                except Exception as e:
                    self.log(f"[AUDIO] setCaptureDev: {swig_err(e)}")

            if play is not None and isinstance(play.id, int):
                try:
                    mgr.setPlaybackDev(play.id)
                    self.log(f"[AUDIO] Playback = #{play.id} '{play.name}'")
                except Exception as e:
                    self.log(f"[AUDIO] setPlaybackDev: {swig_err(e)}")

            try:
                mgr.getCaptureDevMedia()
                mgr.getPlaybackDevMedia()
                self.log("[AUDIO] ✓ Устройства открыты")
                self._use_null_audio = False
            except Exception as e:
                self.log(f"[AUDIO] ✗ Открытие: {swig_err(e)}")
                self._set_null_audio_dev()
                return
            self._apply_audio_levels()
        except Exception as e:
            self.log(f"[AUDIO] Общая ошибка: {swig_err(e)}")
            logger.exception('apply hardware profile')
            self._set_null_audio_dev()

    def _apply_audio_levels(self):
        if self.ep is None:
            return
        try:
            mgr = self.ep.audDevManager()
        except Exception:
            return
        # PJSIP ожидает проценты 0..100.
        out_percent = int(round(max(0.0, min(1.0, self.cfg.volume)) * 100))
        in_percent = int(round(max(0.0, min(1.0, self.cfg.mic_gain)) * 100))
        try:
            mgr.setOutputVolume(out_percent)
        except Exception as e:
            logger.debug('setOutputVolume(%s): %s', out_percent, e)
        try:
            mgr.setInputVolume(in_percent)
        except Exception as e:
            logger.debug('setInputVolume(%s): %s', in_percent, e)

    def _set_null_audio_dev(self):
        try:
            self.ep.audDevManager().setNullDev()
            self._use_null_audio = True
            self.log("[AUDIO] Null-device (звонки без звука)")
            self.log("[AUDIO] Решение: VB-Audio Virtual Cable "
                     "(https://vb-audio.com/Cable/)")
        except Exception as e:
            self.log(f"[AUDIO] Null-device: {swig_err(e)}")

    def _apply_codecs(self):
        try:
            codecs = list(self.ep.codecEnum2())
            available = {c.codecId: c for c in codecs}
            self.log(f"[Codec] Доступно аудиокодеков: {len(available)}")
            for idx, cid in enumerate(self.cfg.audio_codec_priority):
                if cid in available:
                    try:
                        self.ep.codecSetPriority(cid, max(1, 255 - idx))
                    except Exception:
                        pass
        except Exception as e:
            self.log(f"[Codec] Ошибка аудио: {swig_err(e)}")

        # Видеокодеки применяем, если сборка PJSIP их поддерживает.
        try:
            video_codecs = list(self.ep.videoCodecEnum2())
            if video_codecs:
                available_v = {c.codecId for c in video_codecs}
                for idx, cid in enumerate(self.cfg.video_codec_priority):
                    if cid in available_v:
                        try:
                            self.ep.videoCodecSetPriority(
                                cid, max(1, 255 - idx))
                        except Exception:
                            pass
                self.log(f"[Codec] Доступно видеокодеков: "
                         f"{len(available_v)}")
            else:
                self.log("[Codec] Видеокодеки недоступны в сборке PJSIP")
        except Exception as e:
            self.log(f"[Codec] Ошибка видео: {swig_err(e)}")

    # ==================================================================
    # РЕГИСТРАЦИЯ
    # ==================================================================
    def _auto_register(self):
        if not (self.cfg.server and self.cfg.user and self.cfg.password):
            return
        port = _parse_port(self.cfg.port, default=5060)
        self._do_register(self.cfg.server, port,
                          self.cfg.user, self.cfg.password)

    def register_account(self):
        if self._has_active_call():
            messagebox.showinfo(
                "Регистрация",
                "Нельзя менять регистрацию во время звонка.\n"
                "Сначала завершите текущий вызов.")
            return
        if not (self.cfg.server and self.cfg.user and self.cfg.password):
            messagebox.showwarning("Регистрация",
                                   "Заполните настройки АТС.")
            return
        try:
            port = int(str(self.cfg.port).strip())
            if not (1 <= port <= 65535):
                raise ValueError
        except Exception:
            messagebox.showerror("Ошибка", "Порт сервера должен быть числом.")
            return
        self._do_register(self.cfg.server, port,
                          self.cfg.user, self.cfg.password)

    def _do_register(self, server, port, user, password):
        try:
            if self._has_active_call():
                self.log("[REGISTER] Отменено: идёт звонок")
                return
            self.log(f"[REGISTER] {user}@{server}:{port}")
            if self.ep is None:
                return
            if self.acc is not None:
                try:
                    self.acc.shutdown()
                except Exception:
                    logger.warning('shutdown старого аккаунта',
                                   exc_info=True)
                self.acc = None

            self.domain = server
            self._reg_port = str(port)
            self._registered = False
            hostport = _host_port(server, port)

            acc_cfg = pj.AccountConfig()
            acc_cfg.idUri = f"sip:{user}@{hostport}"
            acc_cfg.regConfig.registrarUri = f"sip:{hostport}"
            cred = pj.AuthCredInfo("digest", "*", user, 0, password)
            acc_cfg.sipConfig.authCreds.append(cred)

            try:
                acc_cfg.rtpConfig.rtcpXrEnabled = 0
            except Exception:
                pass

            nat = acc_cfg.natConfig
            nat.contactRewriteUse = 1
            nat.contactRewriteMethod = 1
            nat.viaRewriteUse = 1
            nat.sipOutboundUse = 1
            nat.sipStunUse = bool(self.cfg.stun_server.strip())
            nat.iceEnabled = bool(self.cfg.enable_ice)
            nat.turnEnabled = bool(self.cfg.enable_turn)
            if self.cfg.turn_server:
                try:
                    nat.turnServer = self.cfg.turn_server
                except Exception:
                    pass
            if self.cfg.turn_user:
                try:
                    nat.turnUserName = self.cfg.turn_user
                except Exception:
                    pass
            if self.cfg.turn_password:
                try:
                    nat.turnPassword = self.cfg.turn_password
                except Exception:
                    pass

            self.acc = SipAccount(self)
            self.acc.create(acc_cfg)

            self.cfg.server = server
            self.cfg.port = str(port)
            self.cfg.user = user
            self.cfg.password = password
            self.cfg.save()
            self._refresh_call_controls()
        except Exception as e:
            self.log(f"[REGISTER] FAIL: {swig_err(e)}")
            logger.exception('Регистрация')
            self.acc = None

    def _on_reg_state(self, code, text):
        has_call = self._has_active_call()
        if code == 200:
            self._registered = True
            if not has_call:
                self.status_label.configure(
                    text=f"● {self.cfg.user}@{self.cfg.server}",
                    fg='#28B446')
            self.log(f"[SIP] ✓ Зарегистрирован как {self.cfg.user}")
            self._update_tray(TRAY_GREEN, f"vSIP — {self.cfg.user}")
        elif code < 200:
            self._registered = False
            if not has_call:
                self.status_label.configure(
                    text=f"● Регистрация… ({code})", fg='#FF9B00')
        else:
            self._registered = False
            if not has_call:
                self.status_label.configure(
                    text=f"● Ошибка {code}", fg='#E30613')
            self.log(f"[SIP] ✗ Ошибка регистрации: {code} {text}")
            self._update_tray(TRAY_RED, f"vSIP — ошибка {code}")
        self._refresh_call_controls()

    # ==================================================================
    # ЗВОНОК
    # ==================================================================
    def _refresh_call_controls(self):
        has_call = self._has_active_call()
        try:
            self.call_btn.configure(
                state='normal'
                if (self._registered and not has_call and self.acc is not None)
                else 'disabled')
            self.hangup_btn.configure(
                state='normal' if has_call else 'disabled')
            self.reg_btn.configure(
                state='disabled' if has_call else 'normal')
        except Exception:
            pass

    def _set_idle_status(self):
        if self._registered:
            self.status_label.configure(
                text=f"● {self.cfg.user}@{self.cfg.server}",
                fg='#28B446')
        else:
            self.status_label.configure(
                text="● Не зарегистрирован", fg='#A0A0A0')

    def on_call(self):
        target = self.number_var.get().strip()
        if not target:
            self.speaker.say('введите номер')
            return
        if self.acc is None or not self._registered:
            self.log("[CALL] Нет регистрации")
            return
        if self._has_active_call():
            self.log("[CALL] Уже есть активный вызов или входящий")
            return
        self._do_call(target)

    def _make_target_uri(self, target):
        if DIGITS_RE.match(target) and target:
            host = self.domain or self.cfg.server
            port = self._reg_port or self.cfg.port
            return f"sip:{target}@{_host_port(host, port)}"
        return target

    def _do_call(self, target):
        self.log("=" * 50)
        self.log(f"[CALL] target={target!r}")
        try:
            if self.acc is None:
                return

            ai = self.acc.getInfo()
            self.log(f"[CALL] regStatus={ai.regStatus} "
                     f"active={ai.regIsActive}")

            target_uri = self._make_target_uri(target)
            self.log(f"[CALL] URI={target_uri!r}")

            call = SipCall(self.acc)
            prm = pj.CallOpParam(True)
            prm.opt.audioCount = 1
            prm.opt.videoCount = 0
            try:
                prm.opt.textCount = 0
            except Exception:
                pass

            try:
                call.makeCall(target_uri, prm)
            except Exception as e:
                err = swig_err(e)
                if 'ENOTSUP' in err or '70012' in err:
                    self.log("[CALL] PJ_ENOTSUP → null-device")
                    self._set_null_audio_dev()
                    call = SipCall(self.acc)
                    call.makeCall(target_uri, prm)
                else:
                    raise

            # Регистрируем после makeCall: до вызова id ещё не присвоен.
            self._register_call(call)
            self.current_call = call
            self.log("[CALL] ✓ makeCall OK")
            self._refresh_call_controls()
        except Exception as e:
            self.log(f"[CALL] ✗ FAIL: {swig_err(e)}")
            logger.exception('Исходящий вызов')

    def on_hangup(self):
        if self.current_call is not None:
            call = self.current_call
            self.log("[CALL] Сброс вызова")
            try:
                call.hangup(pj.CallOpParam())
            except Exception as e:
                self.log(f"[CALL] hangup: {swig_err(e)}")
            try:
                self.hangup_btn.configure(state='disabled')
            except Exception:
                pass
        elif self.incoming_call is not None:
            self._reject_incoming(self.incoming_call, 486)

    def _on_call_state(self, call, state):
        names = {0: 'NULL', 1: 'CALLING', 2: 'INCOMING', 3: 'EARLY',
                 4: 'CONNECTING', 5: 'CONFIRMED', 6: 'DISCONNECTED'}
        self.log(f"[CALL] state={state} ({names.get(state, '?')})")

        if state == pj.PJSIP_INV_STATE_DISCONNECTED:
            self._finalize_call(call)
            return
        if call is not self.current_call:
            return

        if state == pj.PJSIP_INV_STATE_CONFIRMED:
            self.status_label.configure(text="● Разговор", fg='#28B446')
        elif state == pj.PJSIP_INV_STATE_CALLING:
            self.status_label.configure(text="● Вызов…", fg='#FF9B00')
        elif state == pj.PJSIP_INV_STATE_EARLY:
            self.status_label.configure(text="● Гудки…", fg='#FF9B00')
        elif state == pj.PJSIP_INV_STATE_CONNECTING:
            self.status_label.configure(text="● Соединение…", fg='#FF9B00')

    def _finalize_call(self, call):
        self.log("[CALL] Вызов завершён")
        if call is self.current_call:
            self.current_call = None
        if call is self.incoming_call:
            self.incoming_call = None
            self._close_incoming_window()
        self._unregister_call(call)
        if not self._has_active_call():
            self._set_idle_status()
        self._refresh_call_controls()

    def _on_incoming_call(self, call):
        if self._has_active_call():
            self.log("[CALL] Занято — отклоняю входящий")
            self._reject_incoming(call, 486)
            return

        self.incoming_call = call
        caller = "?"
        try:
            caller = call.getInfo().remoteUri or "?"
        except Exception:
            pass
        self.log(f"[SIP] Входящий от {caller}")
        self.status_label.configure(text="● ВХОДЯЩИЙ", fg='#FF9B00')
        if self._in_tray:
            self._restore_from_tray()
        self._show_incoming_window(call, caller)
        self._refresh_call_controls()

    def _show_incoming_window(self, call, caller):
        self._close_incoming_window()
        win = tk.Toplevel(self.root)
        self._incoming_win = win
        win.title("Входящий вызов")
        win.geometry("340x160")
        win.configure(bg='#1C1E22')
        win.resizable(False, False)
        win.transient(self.root)

        tk.Label(win, text="Входящий вызов", bg='#1C1E22', fg='#E0E2E8',
                 font=('Segoe UI', 11, 'bold')).pack(pady=(14, 4))
        tk.Label(win, text=caller, bg='#1C1E22', fg='white',
                 font=('Segoe UI', 11), wraplength=300).pack(pady=(0, 12))

        btns = tk.Frame(win, bg='#1C1E22')
        btns.pack()
        tk.Button(btns, text='Принять', command=lambda: self._answer_incoming(call),
                  bg='#2E7D32', fg='white', bd=0, padx=14, pady=6,
                  activebackground='#256428', activeforeground='white',
                  font=('Segoe UI', 10, 'bold')).pack(side='left', padx=6)
        tk.Button(btns, text='Отклонить',
                  command=lambda: self._reject_incoming(call, 486),
                  bg='#B71C1C', fg='white', bd=0, padx=14, pady=6,
                  activebackground='#8A1515', activeforeground='white',
                  font=('Segoe UI', 10, 'bold')).pack(side='left', padx=6)

        win.protocol('WM_DELETE_WINDOW',
                     lambda: self._reject_incoming(call, 486))
        try:
            win.attributes('-topmost', True)
            win.after(1000, lambda: self._drop_topmost(win))
            win.lift()
            win.focus_force()
        except Exception:
            pass

    def _drop_topmost(self, win):
        try:
            if win.winfo_exists():
                win.attributes('-topmost', False)
        except Exception:
            pass

    def _answer_incoming(self, call):
        self._close_incoming_window()
        if self.incoming_call is not call:
            return
        self.incoming_call = None
        if self.current_call is not None:
            self._reject_incoming(call, 486)
            return
        try:
            prm = pj.CallOpParam()
            prm.statusCode = 200
            call.answer(prm)
            self.current_call = call
            self.status_label.configure(text="● Соединение…", fg='#FF9B00')
            self.log("[SIP] ✓ Вызов принят")
        except Exception as e:
            self.log(f"[ANSWER] FAIL: {swig_err(e)}")
            try:
                self._reject_incoming(call, 486)
            except Exception:
                pass
        self._refresh_call_controls()

    def _reject_incoming(self, call, code=486):
        try:
            prm = pj.CallOpParam()
            prm.statusCode = code
            call.hangup(prm)
        except Exception as e:
            self.log(f"[REJECT] {swig_err(e)}")
        if self.incoming_call is call:
            self.incoming_call = None
            self._close_incoming_window()
        if self.current_call is None and self.incoming_call is None:
            self._set_idle_status()
        self._refresh_call_controls()

    def _close_incoming_window(self):
        win = self._incoming_win
        self._incoming_win = None
        if win is not None:
            try:
                if win.winfo_exists():
                    win.destroy()
            except Exception:
                pass

    # ==================================================================
    # МИКРОФОН
    # ==================================================================
    def _toggle_mic_mute(self):
        self._mic_muted = not self._mic_muted
        for call in self._iter_calls():
            try:
                call.set_mic_muted(self._mic_muted)
            except Exception:
                logger.exception('Переключение микрофона')
        if self._mic_muted:
            self.mic_btn.configure(text='🔇  Микрофон', bg='#B71C1C')
            self.log("[AUDIO] Микрофон выключен")
        else:
            self.mic_btn.configure(text='🎤  Микрофон', bg='#505258')
            self.log("[AUDIO] Микрофон включён")

    # ==================================================================
    # ТРЕЙ
    # ==================================================================
    def _build_tray(self):
        menu = pystray.Menu(
            item('Открыть', self._tray_show, default=True),
            item('Настройки', self._tray_settings),
            item('Профиль ПК', self._tray_hw_profile),
            pystray.Menu.SEPARATOR,
            item('Автор', self._tray_author),
            pystray.Menu.SEPARATOR,
            item('Выход', self._tray_quit),
        )
        self.tray_icon = pystray.Icon(
            name='vsip', icon=make_tray_icon(self._tray_color),
            title=self._tray_tooltip, menu=menu)

    def _tray_worker(self):
        try:
            self.tray_icon.run()
        except Exception:
            logger.exception('Ошибка трея')
            self._post('tray_failed')

    def _start_tray(self):
        if self.tray_icon is None:
            self._build_tray()
        if self.tray_thread is None or not self.tray_thread.is_alive():
            self.tray_thread = threading.Thread(
                target=self._tray_worker, daemon=True, name='vsip-tray')
            self.tray_thread.start()

    def _update_tray(self, color=None, tooltip=None):
        if color is not None:
            self._tray_color = color
        if tooltip is not None:
            self._tray_tooltip = tooltip
        if self.tray_icon is not None:
            try:
                self.tray_icon.icon = make_tray_icon(self._tray_color)
                self.tray_icon.title = self._tray_tooltip
            except Exception:
                pass

    def _tray_show(self, icon=None, item_=None):
        self._post('restore')

    def _tray_settings(self, icon=None, item_=None):
        self._post('settings')

    def _tray_hw_profile(self, icon=None, item_=None):
        self._post('show_hw')

    def _tray_author(self, icon=None, item_=None):
        try:
            webbrowser.open(AUTHOR_VK_URL, new=2)
        except Exception:
            pass

    def _tray_quit(self, icon=None, item_=None):
        self._post('quit')

    def _on_minimize(self, event=None):
        try:
            if self.root.state() == 'iconic':
                self._hide_to_tray()
        except Exception:
            pass

    def _hide_to_tray(self):
        if self._in_tray:
            return
        self._in_tray = True
        self.root.withdraw()
        try:
            self._start_tray()
        except Exception:
            logger.exception('Не удалось запустить трей')
            self._restore_from_tray()

    def _restore_from_tray(self):
        self._in_tray = False
        self.root.deiconify()
        self.root.state('normal')
        self.root.lift()
        self.root.focus_force()

    def _on_close(self):
        # Закрытие окна завершает приложение; сворачивание — в трей.
        self._quit()

    # ==================================================================
    # НАСТРОЙКИ
    # ==================================================================
    def open_settings(self):
        if (hasattr(self, '_settings_win')
                and self._settings_win.winfo_exists()):
            self._settings_win.lift()
            return
        win = tk.Toplevel(self.root)
        self._settings_win = win
        win.title('Настройки')
        win.geometry('440x600')
        win.configure(bg='#2E3035')
        win.transient(self.root)

        f = tk.Frame(win, bg='#2E3035')
        f.pack(fill='x', padx=10, pady=10)

        def row(r, label, key, show=None):
            tk.Label(f, text=label, bg='#2E3035', fg='#E0E2E8',
                     font=('Segoe UI', 10)).grid(
                         row=r, column=0, sticky='w', padx=8, pady=4)
            var = tk.StringVar(value=getattr(self.cfg, key))
            tk.Entry(f, textvariable=var, width=28,
                     font=('Segoe UI', 10), show=show,
                     bg='#505258', fg='white',
                     insertbackground='white', bd=0).grid(
                         row=r, column=1, padx=8, pady=4)
            return var

        v_server = row(0, 'Сервер:', 'server')
        v_port = row(1, 'Порт сервера:', 'port')
        v_user = row(2, 'Логин:', 'user')
        v_pass = row(3, 'Пароль:', 'password', show='*')
        v_local = row(4, 'Локальный IP:', 'local_ip')
        v_lport = row(5, 'Локальный порт:', 'local_port')

        chk = tk.Frame(f, bg='#2E3035')
        chk.grid(row=6, column=0, columnspan=2, sticky='w',
                 padx=8, pady=(8, 2))
        v_voice = tk.BooleanVar(value=self.cfg.voice)
        v_beep = tk.BooleanVar(value=self.cfg.beep)
        v_auto = tk.BooleanVar(value=self.cfg.auto_register)
        chk_style = dict(bg='#2E3035', fg='#E0E2E8', selectcolor='#505258',
                         activebackground='#2E3035',
                         activeforeground='#E0E2E8',
                         font=('Segoe UI', 9), highlightthickness=0, bd=0)
        tk.Checkbutton(chk, text='Озвучка', variable=v_voice,
                       **chk_style).pack(side='left', padx=(0, 10))
        tk.Checkbutton(chk, text='Бипер', variable=v_beep,
                       **chk_style).pack(side='left', padx=(0, 10))
        tk.Checkbutton(chk, text='Авто-регистрация', variable=v_auto,
                       **chk_style).pack(side='left')

        v_volume = tk.IntVar(value=int(round(self.cfg.volume * 100)))
        v_mic = tk.IntVar(value=int(round(self.cfg.mic_gain * 100)))
        scale_style = dict(bg='#2E3035', fg='#E0E2E8',
                           troughcolor='#505258', highlightthickness=0,
                           activebackground='#606268', orient='horizontal',
                           length=200, from_=0, to=100)
        tk.Label(f, text='Громкость:', bg='#2E3035', fg='#E0E2E8',
                 font=('Segoe UI', 10)).grid(
                     row=7, column=0, sticky='w', padx=8, pady=4)
        tk.Scale(f, variable=v_volume, **scale_style).grid(
            row=7, column=1, sticky='w', padx=8, pady=4)
        tk.Label(f, text='Микрофон:', bg='#2E3035', fg='#E0E2E8',
                 font=('Segoe UI', 10)).grid(
                     row=8, column=0, sticky='w', padx=8, pady=4)
        tk.Scale(f, variable=v_mic, **scale_style).grid(
            row=8, column=1, sticky='w', padx=8, pady=4)

        hint = tk.Label(
            f,
            text=("Локальный IP — адрес компьютера в Wi-Fi/Ethernet "
                  "(например, 192.168.1.101). Пусто — автоопределение по "
                  "маршруту к серверу. Локальный порт по умолчанию 5060; "
                  "0 — выбрать автоматически. Изменение локального IP/порта "
                  "требует перезапуска."),
            bg='#2E3035', fg='#7A7C82', font=('Segoe UI', 8),
            wraplength=400, justify='left')
        hint.grid(row=9, column=0, columnspan=2, sticky='w',
                  padx=8, pady=(6, 4))

        tk.Label(f, text=f"Конфиг: {CONFIG_FILE}",
                 bg='#2E3035', fg='#7A7C82', font=('Segoe UI', 8),
                 wraplength=400, justify='left').grid(
                     row=10, column=0, columnspan=2, sticky='w',
                     padx=8, pady=(0, 8))

        def save():
            server = v_server.get().strip()
            user = v_user.get().strip()
            try:
                sport = int(v_port.get().strip())
                lport = int(v_lport.get().strip())
                if not (1 <= sport <= 65535) or not (0 <= lport <= 65535):
                    raise ValueError
            except ValueError:
                messagebox.showerror(
                    "Ошибка",
                    "Порт сервера: 1–65535, локальный порт: 0–65535.")
                return None

            old_local = (self.cfg.local_ip, self.cfg.local_port)
            self.cfg.server = server
            self.cfg.port = str(sport)
            self.cfg.user = user
            self.cfg.password = v_pass.get().strip()
            self.cfg.local_ip = v_local.get().strip()
            self.cfg.local_port = str(lport)
            self.cfg.voice = bool(v_voice.get())
            self.cfg.beep = bool(v_beep.get())
            self.cfg.auto_register = bool(v_auto.get())
            try:
                self.cfg.volume = max(0, min(100, int(v_volume.get()))) / 100.0
                self.cfg.mic_gain = max(0, min(100, int(v_mic.get()))) / 100.0
            except Exception:
                self.cfg.volume = 1.0
                self.cfg.mic_gain = 1.0
            self.cfg.save()
            self.speaker.set_enabled(self.cfg.voice)
            self.beeper.set_enabled(self.cfg.beep)
            self._apply_audio_levels()
            self.log("[Config] Сохранено")
            return old_local

        def save_and_register():
            old_local = save()
            if old_local is None:
                return
            win.destroy()
            if old_local != (self.cfg.local_ip, self.cfg.local_port):
                messagebox.showinfo(
                    "Перезапуск",
                    "Локальный IP или порт изменены.\n"
                    "Закройте и снова откройте клиент, затем подключитесь.")
                return
            self.register_account()

        btns = tk.Frame(win, bg='#2E3035')
        btns.pack(pady=10)
        tk.Button(btns, text='Сохранить и подключиться',
                  command=save_and_register,
                  bg='#2E7D32', fg='white', bd=0, padx=10, pady=6,
                  activebackground='#256428', activeforeground='white',
                  font=('Segoe UI', 10)).pack(side='left', padx=4)
        tk.Button(btns, text='Сохранить', command=save,
                  bg='#505258', fg='white', bd=0, padx=10, pady=6,
                  activebackground='#606268', activeforeground='white',
                  font=('Segoe UI', 10)).pack(side='left', padx=4)
        tk.Button(btns, text='Закрыть', command=win.destroy,
                  bg='#505258', fg='white', bd=0, padx=10, pady=6,
                  activebackground='#606268', activeforeground='white',
                  font=('Segoe UI', 10)).pack(side='left', padx=4)

    # ==================================================================
    # ПРОФИЛЬ ПК
    # ==================================================================
    def show_hw_profile(self):
        if self.hw_profile is None:
            messagebox.showinfo("Профиль ПК",
                                "Профиль не собран. Перезапустите.")
            return
        win = tk.Toplevel(self.root)
        win.title('Аппаратный профиль')
        win.geometry('600x500')
        win.configure(bg='#2E3035')
        txt = tk.Text(win, bg='#0E1014', fg='#C8CAD0',
                      font=('Consolas', 10), wrap='word', bd=0)
        txt.pack(fill='both', expand=True, padx=10, pady=10)

        p = self.hw_profile
        scanning = (self._hw_scan_thread is not None
                    and self._hw_scan_thread.is_alive())
        lines = [
            f"Профиль v{p.version}",
            f"Fingerprint: {p.fingerprint}",
            f"Bound IP: {self._bound_ip or '—'}",
            "",
            "── АУДИО ──",
            f"Захват:      {hw_detect._dev_str(p.audio_capture)}",
            f"Воспроизв.:  {hw_detect._dev_str(p.audio_playback)}",
            "",
            "── ВИДЕО ──",
        ]
        if scanning:
            lines.append("Сканирование камер ещё идёт…")
        if not p.cameras:
            lines.append("Камеры не обнаружены")
        for c in p.cameras:
            lines.append(f"Камера #{c.index}: {c.max_width}x{c.max_height} "
                         f"@ {c.max_fps}fps")
        lines.append("")
        lines.append("── АУДИОКОДЕКИ ──")
        lines.extend(f"  {c}" for c in p.audio_codecs)
        lines.append("")
        lines.append("── ВИДЕОКОДЕКИ ──")
        if not p.video_codecs:
            lines.append("  (недоступны в сборке PJSIP)")
        lines.extend(f"  {c}" for c in p.video_codecs)
        if p.warnings:
            lines.append("")
            lines.append("── ПРЕДУПРЕЖДЕНИЯ ──")
            lines.extend(f"  ⚠ {w}" for w in p.warnings)

        txt.insert('1.0', '\n'.join(lines))
        txt.configure(state='disabled')

        btns = tk.Frame(win, bg='#2E3035')
        btns.pack(pady=(0, 10))
        tk.Button(btns, text='Пересканировать',
                  command=lambda: (win.destroy(), self._redetect_hw()),
                  bg='#505258', fg='white', bd=0, padx=14, pady=6,
                  activebackground='#606268', activeforeground='white',
                  font=('Segoe UI', 10)).pack(side='left', padx=6)
        tk.Button(btns, text='Закрыть', command=win.destroy,
                  bg='#505258', fg='white', bd=0, padx=14, pady=6,
                  activebackground='#606268', activeforeground='white',
                  font=('Segoe UI', 10)).pack(side='left', padx=6)

    def _redetect_hw(self):
        if self._has_active_call():
            self.log("[HW] Пересканирование невозможно во время звонка")
            return
        try:
            self.hw_profile = hw_detect.HardwareDetector(
                self.ep).detect_audio_only()
            self._apply_hardware_profile()
            self._start_hw_scan(force=True)
        except Exception as e:
            messagebox.showerror("Ошибка", str(e))
            logger.exception('Пересканирование')

    # ==================================================================
    # ПРОВЕРКА ВИДЕО
    # ==================================================================
    def open_video_test(self):
        if not _HAS_CV2:
            messagebox.showwarning("Видео", "OpenCV не установлен.")
            return
        win = tk.Toplevel(self.root)
        win.title("Проверка камеры")
        win.geometry('700x600')
        win.configure(bg='#2E3035')

        preview = tk.Label(win, bg='#0E1014', fg='#888',
                           text='Нажмите «Начать»',
                           font=('Segoe UI', 12))
        preview.pack(fill='both', expand=True, padx=10, pady=10)

        state = {
            'cap': None, 'photo': None, 'after': None,
            'thread': None, 'running': False, 'frame': None,
            'lock': threading.Lock(),
        }

        def reader(cap):
            try:
                while state['running'] and state['cap'] is cap:
                    ok, frame = cap.read()
                    if ok and frame is not None:
                        with state['lock']:
                            state['frame'] = frame
                    else:
                        time.sleep(0.01)
            except Exception:
                logger.debug('Предпросмотр камеры остановлен',
                             exc_info=True)
            finally:
                if state['cap'] is cap:
                    state['cap'] = None
                try:
                    cap.release()
                except Exception:
                    pass

        def update():
            frame = None
            with state['lock']:
                if state['frame'] is not None:
                    frame = state['frame']
                    state['frame'] = None
            if frame is not None:
                try:
                    rgb = cv2.cvtColor(frame, cv2.COLOR_BGR2RGB)
                    img = Image.fromarray(rgb)
                    img.thumbnail((680, 500), Image.LANCZOS)
                    state['photo'] = ImageTk.PhotoImage(img)
                    preview.configure(image=state['photo'], text='')
                except Exception:
                    logger.debug('Отрисовка кадра', exc_info=True)
            try:
                if win.winfo_exists():
                    state['after'] = win.after(33, update)
            except Exception:
                state['after'] = None

        def start():
            if state['cap'] is not None:
                return
            cap = cv2.VideoCapture(0, cv2.CAP_DSHOW)
            if not cap.isOpened():
                preview.configure(text='Камера недоступна')
                return
            state['cap'] = cap
            state['running'] = True
            state['thread'] = threading.Thread(
                target=reader, args=(cap,), daemon=True,
                name='vsip-cam-preview')
            state['thread'].start()
            update()

        def stop():
            state['running'] = False
            if state['after'] is not None:
                try:
                    win.after_cancel(state['after'])
                except Exception:
                    pass
                state['after'] = None
            thread = state['thread']
            state['thread'] = None
            if thread is not None:
                thread.join(timeout=1.5)
            with state['lock']:
                state['frame'] = None
            preview.configure(image='', text='Остановлено')

        def on_close():
            stop()
            win.destroy()

        win.protocol('WM_DELETE_WINDOW', on_close)
        btns = tk.Frame(win, bg='#2E3035')
        btns.pack(pady=(0, 10))
        tk.Button(btns, text='▶ Начать', command=start,
                  bg='#2E7D32', fg='white', bd=0, padx=14, pady=6,
                  activebackground='#256428', activeforeground='white',
                  font=('Segoe UI', 10)).pack(side='left', padx=6)
        tk.Button(btns, text='■ Стоп', command=stop,
                  bg='#505258', fg='white', bd=0, padx=14, pady=6,
                  activebackground='#606268', activeforeground='white',
                  font=('Segoe UI', 10)).pack(side='left', padx=6)
        tk.Button(btns, text='Закрыть', command=on_close,
                  bg='#505258', fg='white', bd=0, padx=14, pady=6,
                  activebackground='#606268', activeforeground='white',
                  font=('Segoe UI', 10)).pack(side='left', padx=6)

    # ==================================================================
    # ЗАВЕРШЕНИЕ
    # ==================================================================
    def _quit(self):
        if self._quitting:
            return
        self._quitting = True
        try:
            self.cfg.save()
        except Exception:
            pass
        if self._tick_id is not None:
            try:
                self.root.after_cancel(self._tick_id)
            except Exception:
                pass
            self._tick_id = None
        if self.tray_icon is not None:
            try:
                self.tray_icon.stop()
            except Exception:
                pass
        try:
            self.speaker.stop()
        except Exception:
            pass
        try:
            self.beeper.stop()
        except Exception:
            pass
        try:
            self.shutdown()
        except Exception as e:
            logger.exception('Ошибка shutdown: %s', swig_err(e))
        try:
            self.root.destroy()
        except Exception:
            pass

    def shutdown(self):
        self.log("[SHUTDOWN] Начинаем...")
        for call in self._iter_calls():
            try:
                call.hangup(pj.CallOpParam())
            except Exception:
                pass
        try:
            if self.ep is not None:
                for _ in range(5):
                    self.ep.libHandleEvents(50)
        except Exception:
            pass
        try:
            if self.ep is not None:
                self.ep.audDevManager().closeDev()
        except Exception:
            pass
        if self.acc is not None:
            try:
                self.acc.shutdown()
            except Exception:
                pass
            self.acc = None
        try:
            if self.ep is not None:
                for _ in range(5):
                    self.ep.libHandleEvents(50)
        except Exception:
            pass
        if self.ep is not None:
            try:
                self.ep.libDestroy()
            except Exception:
                pass
            self.ep = None


# ======================================================================
# ЗАПУСК
# ======================================================================
def _report_callback_exception(exc, val, tb):
    logger.error('Необработанное исключение в UI',
                 exc_info=(exc, val, tb))


def main():
    applog.setup_logging(
        level=logging.DEBUG if DEBUG else logging.INFO)
    applog.prepare_pjsip_log()
    logger.info("=" * 60)
    logger.info("vSIP Client %s", APP_VERSION)
    logger.info("=" * 60)

    ico_path = resource_path('app.ico')
    if not os.path.exists(ico_path):
        ico_path = ensure_ico_file('app.ico')

    root = tk.Tk()
    root.report_callback_exception = _report_callback_exception
    if os.path.exists(ico_path):
        try:
            root.iconbitmap(default=ico_path)
        except Exception:
            logger.debug('iconbitmap', exc_info=True)

    SipClient(root)
    root.mainloop()


if __name__ == '__main__':
    main()
