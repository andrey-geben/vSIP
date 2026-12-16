"""
applog.py — единая настройка файлового логирования приложения.

Логи пишутся в %LOCALAPPDATA%\\SipClient\\logs:
  * vsip.log  — журнал приложения (с ротацией);
  * pjsip.log — журнал SIP-стека (ротация при запуске).

При запуске из консоли (python vsip_client.py) сообщения также идут в stderr.
В собранном exe с console=False остаётся только файл.
"""

import logging
import os
import sys
from logging.handlers import RotatingFileHandler


APP_DIR_NAME = 'SipClient'
LOG_DIR = os.path.join(
    os.environ.get('LOCALAPPDATA')
    or os.environ.get('APPDATA')
    or os.path.expanduser('~'),
    APP_DIR_NAME,
    'logs',
)
APP_LOG_FILE = os.path.join(LOG_DIR, 'vsip.log')
PJSIP_LOG_FILE = os.path.join(LOG_DIR, 'pjsip.log')

_FORMAT = '%(asctime)s [%(levelname)s] %(name)s: %(message)s'


def setup_logging(level=logging.INFO):
    """Настраивает корневой логгер. Повторный вызов безопасен."""
    os.makedirs(LOG_DIR, exist_ok=True)
    root = logging.getLogger()
    if getattr(root, '_vsip_logging_configured', False):
        return LOG_DIR

    root.setLevel(level)
    formatter = logging.Formatter(_FORMAT)

    file_handler = RotatingFileHandler(
        APP_LOG_FILE, maxBytes=2 * 1024 * 1024, backupCount=3,
        encoding='utf-8', delay=True)
    file_handler.setFormatter(formatter)
    root.addHandler(file_handler)

    # В windowed-сборке sys.stderr может отсутствовать.
    if sys.stderr is not None:
        console_handler = logging.StreamHandler(sys.stderr)
        console_handler.setFormatter(formatter)
        root.addHandler(console_handler)

    root._vsip_logging_configured = True
    return LOG_DIR


def prepare_pjsip_log(max_bytes=5 * 1024 * 1024):
    """Ротирует pjsip.log при запуске и возвращает его путь."""
    os.makedirs(LOG_DIR, exist_ok=True)
    try:
        if (os.path.exists(PJSIP_LOG_FILE)
                and os.path.getsize(PJSIP_LOG_FILE) > max_bytes):
            backup = PJSIP_LOG_FILE + '.old'
            try:
                if os.path.exists(backup):
                    os.remove(backup)
            except OSError:
                pass
            os.replace(PJSIP_LOG_FILE, backup)
    except OSError:
        pass
    return PJSIP_LOG_FILE


def get_logger(name):
    return logging.getLogger(name)
