#!/usr/bin/env python3
"""Headless PJSIP bridge for the vSIP Desktop sidebar.

The Electron main process starts this script/executable and exchanges
newline-delimited JSON with it over stdin/stdout.  SIP audio is handled by
PJSIP directly (not by WebRTC); the Electron UI is only the control surface.
"""

from __future__ import annotations

import json
import os
import queue
import sys
import threading
import time
import uuid
from pathlib import Path


ROOT = Path(__file__).resolve().parent.parent
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

import pjsua2 as pj  # noqa: E402

from config import SipConfig  # noqa: E402


STATE_NAMES = {
    0: "null",
    1: "calling",
    2: "incoming",
    3: "early",
    4: "connecting",
    5: "confirmed",
    6: "disconnected",
}


class BridgeCall(pj.Call):
    def __init__(self, account, call_id=pj.PJSUA_INVALID_ID, direction="out"):
        super().__init__(account, call_id)
        self.bridge = account.bridge
        self.direction = direction
        self.uid = uuid.uuid4().hex
        self.state = None
        self._media_lock = threading.RLock()
        self._audio_media = None
        self._capture = None
        self._playback = None
        self._audio_index = None
        self._audio_connected = False
        self._mic_muted = False
        self._held = False
        self.answered_at = None
        self.bridge.calls[self.uid] = self

    def call_info(self):
        try:
            info = self.getInfo()
            state = int(info.state)
            last_code = int(getattr(info, "lastStatusCode", 0) or 0)
            last_reason = str(getattr(info, "lastReason", "") or "")
            state_text = str(info.stateText or "")
            return {
                "id": self.uid,
                "direction": self.direction,
                "state": STATE_NAMES.get(state, "unknown"),
                "remote": str(info.remoteUri or ""),
                "remoteName": str(getattr(info, "remoteName", "") or ""),
                "reason": last_reason if state == pj.PJSIP_INV_STATE_DISCONNECTED and last_reason else state_text,
                "statusCode": last_code,
                "muted": bool(self._mic_muted),
                "held": bool(self._held),
            }
        except Exception:
            return {
                "id": self.uid,
                "direction": self.direction,
                "state": STATE_NAMES.get(self.state, "unknown"),
                "remote": "",
                "remoteName": "",
                "reason": "",
                "statusCode": 0,
                "muted": bool(self._mic_muted),
                "held": bool(self._held),
            }

    def emit_state(self, extra=None):
        payload = self.call_info()
        if extra:
            payload.update(extra)
        self.bridge.emit("call", **payload)

    def onCallState(self, prm):
        try:
            info = self.getInfo()
            self.state = int(info.state)
            if self.state == pj.PJSIP_INV_STATE_CONFIRMED and self.answered_at is None:
                self.answered_at = time.time()
            if self.state == pj.PJSIP_INV_STATE_DISCONNECTED:
                self._teardown_audio()
            self.emit_state()
            if self.state == pj.PJSIP_INV_STATE_DISCONNECTED:
                self.bridge.on_call_disconnected(self)
        except Exception as error:
            self.bridge.emit("error", message=f"call state: {error}")

    def onCallMediaState(self, prm):
        try:
            ci = self.getInfo()
            active_index = None
            for media in ci.media:
                if (
                    media.type == pj.PJMEDIA_TYPE_AUDIO
                    and media.status == pj.PJSUA_CALL_MEDIA_ACTIVE
                ):
                    active_index = media.index
                    break
            self._sync_audio(active_index)
        except Exception as error:
            self.bridge.emit("error", message=f"media state: {error}")

    def _sync_audio(self, media_index):
        with self._media_lock:
            if media_index is None:
                self._teardown_audio_locked()
                return
            if self._audio_connected and self._audio_index == media_index:
                return
            self._teardown_audio_locked()
            try:
                ep = self.bridge.ep or pj.Endpoint.instance()
                manager = ep.audDevManager()
                capture = manager.getCaptureDevMedia()
                playback = manager.getPlaybackDevMedia()
                audio_media = self.getAudioMedia(media_index)
                if not self._mic_muted:
                    capture.startTransmit(audio_media)
                audio_media.startTransmit(playback)
                self._audio_media = audio_media
                self._capture = capture
                self._playback = playback
                self._audio_index = media_index
                self._audio_connected = True
                self.bridge.emit("audio", id=self.uid, connected=True)
            except Exception as error:
                self._teardown_audio_locked()
                self.bridge.emit("error", message=f"audio connect: {error}")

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
            if (
                self._audio_connected
                and self._capture is not None
                and self._audio_media is not None
            ):
                try:
                    if muted:
                        self._capture.stopTransmit(self._audio_media)
                    else:
                        self._capture.startTransmit(self._audio_media)
                except Exception as error:
                    self.bridge.emit("error", message=f"mute: {error}")
            self.bridge.emit("state", muted=bool(muted))


class BridgeAccount(pj.Account):
    def __init__(self, bridge):
        super().__init__()
        self.bridge = bridge

    def onRegState(self, prm):
        try:
            info = self.getInfo()
            code = int(info.regStatus)
            self.bridge.emit(
                "registration",
                status="registered" if code == 200 and info.regIsActive else "failed",
                code=code,
                reason=str(info.regStatusText or ""),
                active=bool(info.regIsActive),
            )
        except Exception as error:
            self.bridge.emit("error", message=f"registration: {error}")

    def onIncomingCall(self, prm):
        self.bridge.on_incoming(prm)


class SipBridge:
    def __init__(self):
        self.cfg = SipConfig()
        self.ep = None
        self.acc = None
        self.domain = self.cfg.server
        self.reg_port = self.cfg.port
        self.calls = {}
        self.current_call = None
        self.incoming_call = None
        self._out_lock = threading.Lock()
        self._commands = queue.Queue()
        self._stopped = False
        self._register_requested = False
        self.transport_name = os.environ.get("VSIP_SIP_TRANSPORT", "UDP").upper()
        self.transport_id = None

    def emit(self, event, **payload):
        line = json.dumps({"event": event, **payload}, ensure_ascii=False)
        with self._out_lock:
            print(line, flush=True)

    def send_config(self):
            self.emit(
                "config",
            server=self.cfg.server,
            port=str(self.cfg.port),
            localPort=str(self.cfg.local_port),
            user=self.cfg.user,
            hasPassword=bool(self.cfg.password),
                transport=self.transport_name,
            localIp=self.cfg.local_ip,
        )

    def initialize(self):
        try:
            self.ep = pj.Endpoint()
            self.ep.libCreate()
            ep_cfg = pj.EpConfig()
            ep_cfg.uaConfig.userAgent = "vSIP Desktop SIP bridge/0.1"
            ep_cfg.uaConfig.threadCnt = 0
            ep_cfg.uaConfig.mainThreadOnly = True
            ep_cfg.logConfig.consoleLevel = 0
            ep_cfg.logConfig.level = int(os.environ.get("VSIP_SIP_LOG_LEVEL", "3"))
            try:
                logs = Path(os.environ.get("LOCALAPPDATA", str(Path.home()))) / "vSIP Desktop" / "logs"
                logs.mkdir(parents=True, exist_ok=True)
                ep_cfg.logConfig.filename = str(logs / "pjsip.log")
            except Exception:
                pass
            try:
                med = ep_cfg.medConfig
                q = self.cfg.qos
                med.noVad = bool(q.get("no_vad", True))
                med.clockRate = int(q.get("clock_rate", 8000))
                med.sndClockRate = int(q.get("snd_clock_rate", med.clockRate))
                med.jbInit = int(q.get("jb_init", 80))
                med.jbMinPre = int(q.get("jb_min_pre", 40))
                med.jbMaxPre = int(q.get("jb_max_pre", 400))
                med.jbMax = int(q.get("jb_max", 800))
                med.ecTailLen = int(q.get("ec_tail_len", 300))
                med.sndRecLatency = int(q.get("snd_rec_latency", 50))
                med.sndPlayLatency = int(q.get("snd_play_latency", 50))
            except Exception as error:
                self.emit("error", message=f"audio config: {error}")
            self.ep.libInit(ep_cfg)
            local_port = int(self.cfg.local_port or 5060)
            transport_type = pj.PJSIP_TRANSPORT_UDP
            if self.transport_name == "TCP":
                transport_type = pj.PJSIP_TRANSPORT_TCP
            elif self.transport_name == "TLS":
                transport_type = pj.PJSIP_TRANSPORT_TLS
            last_error = None
            for port in (local_port, 0):
                try:
                    tc = pj.TransportConfig()
                    tc.port = port
                    if transport_type == pj.PJSIP_TRANSPORT_TLS:
                        # FreePBX often uses a self-signed certificate; the
                        # media is still DTLS-SRTP encrypted by PJSIP.
                        tc.tlsConfig.verifyServer = False
                    self.transport_id = self.ep.transportCreate(transport_type, tc)
                    last_error = None
                    break
                except Exception as error:
                    last_error = error
            if last_error is not None:
                raise last_error
            self.ep.libStart()
            self.emit("ready", version="0.1")
            self.send_config()
            return True
        except Exception as error:
            self.emit("error", message=f"PJSIP init: {error}")
            return False

    def register(self, settings=None):
        if settings:
            for key in ("server", "port", "local_port", "local_ip", "user"):
                if key in settings and settings[key] is not None:
                    setattr(self.cfg, key, str(settings[key]).strip())
            if settings.get("password"):
                self.cfg.password = str(settings["password"])
            self.domain = self.cfg.server
            self.reg_port = str(self.cfg.port)
            self.send_config()
        if not self.ep:
            self.emit("error", message="PJSIP is not initialized")
            return
        if not (self.cfg.server and self.cfg.user and self.cfg.password):
            self.emit("error", message="SIP settings are incomplete")
            return
        if self.current_call is not None or self.incoming_call is not None:
            self.emit("error", message="Cannot re-register during a call")
            return
        try:
            if self.acc is not None:
                try:
                    self.acc.shutdown()
                except Exception:
                    pass
                self.acc = None
            port = int(str(self.cfg.port).strip())
            hostport = self._host_port(self.cfg.server, port)
            self.domain = self.cfg.server
            self.reg_port = str(port)
            self.emit("registration", status="registering", code=0, reason="", active=False)
            acc_cfg = pj.AccountConfig()
            if self.transport_id is not None:
                acc_cfg.sipConfig.transportId = self.transport_id
            acc_cfg.idUri = f"sip:{self.cfg.user}@{hostport}"
            acc_cfg.regConfig.registrarUri = f"sip:{hostport}"
            acc_cfg.sipConfig.authCreds.append(
                pj.AuthCredInfo("digest", "*", self.cfg.user, 0, self.cfg.password)
            )
            try:
                acc_cfg.rtpConfig.rtcpXrEnabled = 0
            except Exception:
                pass
            nat = acc_cfg.natConfig
            nat.contactRewriteUse = 1
            nat.contactRewriteMethod = 1
            nat.viaRewriteUse = 1
            nat.sipOutboundUse = 1
            self.acc = BridgeAccount(self)
            self.acc.create(acc_cfg)
            try:
                self.cfg.save()
            except Exception:
                pass
        except Exception as error:
            self.emit("error", message=f"register: {error}")

    @staticmethod
    def _host_port(host, port):
        host = str(host).strip()
        if ":" in host and not host.startswith("["):
            return f"[{host}]:{port}"
        return f"{host}:{port}"

    def _target_uri(self, target):
        target = str(target).strip()
        if target.lower().startswith(("sip:", "sips:")):
            return target
        if target.isdigit() or target.startswith(("+", "*", "#")):
            host = self.domain or self.cfg.server
            return f"sip:{target}@{self._host_port(host, self.reg_port)}"
        return f"sip:{target}"

    def make_call(self, target):
        if self.acc is None:
            self.emit("error", message="SIP account is not registered")
            return
        if self.current_call is not None or self.incoming_call is not None:
            self.emit("error", message="Already in a call")
            return
        try:
            call = BridgeCall(self.acc, direction="out")
            self.current_call = call
            prm = pj.CallOpParam(True)
            prm.opt.audioCount = 1
            prm.opt.videoCount = 0
            try:
                prm.opt.textCount = 0
            except Exception:
                pass
            call.makeCall(self._target_uri(target), prm)
            call.emit_state()
        except Exception as error:
            self.emit("error", message=f"call: {error}")
            if "call" in locals():
                self.current_call = None
                self.calls.pop(call.uid, None)

    def on_incoming(self, prm):
        try:
            if self.current_call is not None or self.incoming_call is not None:
                call = BridgeCall(self.acc, prm.callId, direction="in")
                self.calls.pop(call.uid, None)
                try:
                    reject = pj.CallOpParam()
                    reject.statusCode = 486
                    call.hangup(reject)
                except Exception:
                    pass
                return
            call = BridgeCall(self.acc, prm.callId, direction="in")
            self.incoming_call = call
            call.emit_state()
        except Exception as error:
            self.emit("error", message=f"incoming: {error}")

    def on_call_disconnected(self, call):
        if self.current_call is call:
            self.current_call = None
        if self.incoming_call is call:
            self.incoming_call = None
        self.calls.pop(call.uid, None)

    def active_call(self):
        return self.current_call or self.incoming_call

    def answer(self):
        call = self.incoming_call
        if call is None:
            self.emit("error", message="No incoming call")
            return
        try:
            prm = pj.CallOpParam()
            prm.statusCode = 200
            call.answer(prm)
            self.incoming_call = None
            self.current_call = call
        except Exception as error:
            self.emit("error", message=f"answer: {error}")

    def hangup(self):
        call = self.active_call()
        if call is None:
            return
        try:
            prm = pj.CallOpParam()
            if call is self.incoming_call:
                prm.statusCode = 486
            call.hangup(prm)
        except Exception as error:
            self.emit("error", message=f"hangup: {error}")

    def set_muted(self, muted):
        call = self.active_call()
        if call is None:
            return
        call.set_mic_muted(bool(muted))

    def set_hold(self, held):
        call = self.current_call
        if call is None:
            return
        try:
            try:
                call.setHold(bool(held))
            except TypeError:
                prm = pj.CallOpParam()
                call.setHold(bool(held), prm)
            call._held = bool(held)
            call.emit_state()
        except Exception as error:
            self.emit("error", message=f"hold: {error}")

    def dtmf(self, digits):
        call = self.current_call
        if call is None or not digits:
            return
        try:
            call.dialDtmf(str(digits))
        except Exception as error:
            self.emit("error", message=f"DTMF: {error}")

    def transfer(self, target):
        call = self.current_call
        if call is None or not target:
            return
        try:
            call.xfer(self._target_uri(target))
        except Exception as error:
            self.emit("error", message=f"transfer: {error}")

    def handle_command(self, cmd):
        name = cmd.get("cmd")
        if name == "register":
            self.register(cmd.get("settings"))
        elif name == "unregister":
            if self.acc is not None:
                try:
                    self.acc.shutdown()
                except Exception:
                    pass
                self.acc = None
            self.emit("registration", status="unregistered", code=0, reason="", active=False)
        elif name == "call":
            self.make_call(cmd.get("target", ""))
        elif name == "answer":
            self.answer()
        elif name == "hangup":
            self.hangup()
        elif name == "mute":
            self.set_muted(cmd.get("muted", True))
        elif name == "hold":
            self.set_hold(cmd.get("held", True))
        elif name == "dtmf":
            self.dtmf(cmd.get("digits", ""))
        elif name == "transfer":
            self.transfer(cmd.get("target", ""))
        elif name == "ping":
            self.emit("pong")
        elif name == "quit":
            self._stopped = True
        else:
            self.emit("error", message=f"Unknown command: {name}")

    def _read_stdin(self):
        try:
            for line in sys.stdin:
                line = line.strip()
                if not line:
                    continue
                try:
                    self._commands.put(json.loads(line))
                except Exception as error:
                    self.emit("error", message=f"bad command: {error}")
        except Exception:
            pass
        finally:
            self._commands.put(None)

    def run(self):
        if not self.initialize():
            return 1
        reader = threading.Thread(target=self._read_stdin, daemon=True)
        reader.start()
        while not self._stopped:
            try:
                if self.ep is not None:
                    self.ep.libHandleEvents(20)
            except Exception as error:
                self.emit("error", message=f"event loop: {error}")
            while True:
                try:
                    cmd = self._commands.get_nowait()
                except queue.Empty:
                    break
                if cmd is None:
                    self._stopped = True
                    break
                try:
                    self.handle_command(cmd)
                except Exception as error:
                    self.emit("error", message=f"command: {error}")
        try:
            self.hangup()
        except Exception:
            pass
        try:
            if self.acc is not None:
                self.acc.shutdown()
        except Exception:
            pass
        try:
            if self.ep is not None:
                self.ep.libDestroy()
        except Exception:
            pass
        return 0


def main():
    try:
        sys.stdout.reconfigure(encoding="utf-8")
        sys.stdin.reconfigure(encoding="utf-8")
    except Exception:
        pass
    bridge = SipBridge()
    raise SystemExit(bridge.run())


if __name__ == "__main__":
    main()
