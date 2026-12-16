"""
config.py — конфигурация клиента: SipConfig + сохранение в JSON.

Пароли хранятся с использованием Windows DPAPI (CryptProtectData),
то есть привязаны к текущей учётной записи Windows. В старых файлах
конфигурации мог остаться base64 — он читается для совместимости и
автоматически заменяется при следующем сохранении.
"""

import base64
import json
import logging
import os

from constants import (
    AUDIO_CODECS_PRIORITY,
    VIDEO_CODECS_PRIORITY,
    QOS_DEFAULTS,
)

logger = logging.getLogger(__name__)

CONFIG_DIR = os.path.join(
    os.environ.get('APPDATA', os.path.expanduser('~')), 'SipClient')
CONFIG_FILE = os.path.join(CONFIG_DIR, 'config.json')


def _encode_secret(secret: str) -> str:
    if not secret:
        return ''
    try:
        import win32crypt
        blob = win32crypt.CryptProtectData(
            secret.encode('utf-8'), 'SipClient', None, None, None, 0)
        return 'dpapi:' + base64.b64encode(blob).decode('ascii')
    except Exception as e:
        logger.warning('DPAPI недоступен, пароль будет сохранён в base64: %s', e)
        return 'b64:' + base64.b64encode(secret.encode('utf-8')).decode('ascii')


def _decode_secret(encoded: str) -> str:
    if not encoded:
        return ''
    try:
        if encoded.startswith('dpapi:'):
            import win32crypt
            blob = base64.b64decode(encoded[6:].encode('ascii'))
            data = win32crypt.CryptUnprotectData(
                blob, None, None, None, 0)[1]
            return data.decode('utf-8')
        if encoded.startswith('b64:'):
            return base64.b64decode(encoded[4:]).decode('utf-8')
        # Совместимость со старым форматом (base64 без префикса).
        return base64.b64decode(encoded.encode('ascii')).decode('utf-8')
    except Exception as e:
        logger.warning('Не удалось расшифровать сохранённый пароль: %s', e)
        return ''


def _clamp01(value, default=1.0):
    try:
        return max(0.0, min(1.0, float(value)))
    except (TypeError, ValueError):
        return default


class SipConfig:
    def __init__(self):
        self.server = 'sip.example.com'
        # port — порт SIP-сервера (регистрара/прокси).
        self.port = '5060'
        # local_port — локальный порт, на котором слушает транспорт.
        self.local_port = '5060'
        self.user = 'alice'
        self.password = ''
        self.voice = True
        self.beep = True
        self.auto_register = False
        self.volume = 1.0          # 0.0 .. 1.0
        self.mic_gain = 1.0        # 0.0 .. 1.0
        self.local_ip = ''         # явный IP для PJSIP (пусто = авто)
        # NAT. По умолчанию выключено для совместимости с АТС;
        # при необходимости включается в config.json.
        self.stun_server = ''
        self.enable_ice = False
        self.enable_turn = False
        self.turn_server = ''
        self.turn_user = ''
        self.turn_password = ''
        self.audio_codec_priority = list(AUDIO_CODECS_PRIORITY)
        self.video_codec_priority = list(VIDEO_CODECS_PRIORITY)
        self.qos = dict(QOS_DEFAULTS)
        self.load()

    def load(self):
        if not os.path.exists(CONFIG_FILE):
            return
        try:
            with open(CONFIG_FILE, 'r', encoding='utf-8-sig') as f:
                data = json.load(f)
        except Exception as e:
            logger.error('Не удалось загрузить конфигурацию %s: %s',
                         CONFIG_FILE, e)
            return

        try:
            self.server = str(data.get('server', self.server))
            self.port = str(data.get('port', self.port))
            self.local_port = str(data.get('local_port', self.local_port))
            self.user = str(data.get('user', self.user))
            self.password = _decode_secret(
                str(data.get('password', '') or ''))
            self.voice = bool(data.get('voice', True))
            self.beep = bool(data.get('beep', True))
            self.auto_register = bool(data.get('auto_register', False))
            self.volume = _clamp01(data.get('volume', 1.0))
            self.mic_gain = _clamp01(data.get('mic_gain', 1.0))
            self.local_ip = str(data.get('local_ip', ''))

            self.stun_server = str(data.get('stun_server', ''))
            self.enable_ice = bool(data.get('enable_ice', False))
            self.enable_turn = bool(data.get('enable_turn', False))
            self.turn_server = str(data.get('turn_server', ''))
            self.turn_user = str(data.get('turn_user', ''))
            self.turn_password = _decode_secret(
                str(data.get('turn_password', '') or ''))

            ac = data.get('audio_codec_priority')
            if isinstance(ac, list) and ac:
                self.audio_codec_priority = [str(x) for x in ac]
            vc = data.get('video_codec_priority')
            if isinstance(vc, list) and vc:
                self.video_codec_priority = [str(x) for x in vc]
            qos = data.get('qos')
            if isinstance(qos, dict):
                merged = dict(QOS_DEFAULTS)
                merged.update(qos)
                self.qos = merged
        except Exception as e:
            logger.error('Ошибка разбора конфигурации %s: %s',
                         CONFIG_FILE, e)

    def save(self):
        try:
            os.makedirs(CONFIG_DIR, exist_ok=True)
            data = {
                'server': self.server,
                'port': self.port,
                'local_port': self.local_port,
                'user': self.user,
                'password': _encode_secret(self.password),
                'voice': self.voice,
                'beep': self.beep,
                'auto_register': self.auto_register,
                'volume': self.volume,
                'mic_gain': self.mic_gain,
                'local_ip': self.local_ip,
                'stun_server': self.stun_server,
                'enable_ice': self.enable_ice,
                'enable_turn': self.enable_turn,
                'turn_server': self.turn_server,
                'turn_user': self.turn_user,
                'turn_password': _encode_secret(self.turn_password),
                'audio_codec_priority': list(self.audio_codec_priority),
                'video_codec_priority': list(self.video_codec_priority),
                'qos': dict(self.qos),
            }
            tmp = CONFIG_FILE + '.tmp'
            with open(tmp, 'w', encoding='utf-8') as f:
                json.dump(data, f, ensure_ascii=False, indent=2)
            os.replace(tmp, CONFIG_FILE)
        except Exception as e:
            logger.error('Не удалось сохранить конфигурацию: %s', e)
