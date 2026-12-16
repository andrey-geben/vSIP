"""
utils.py — вспомогательные функции общего назначения.
"""

import os
import re
import sys

from constants import GRADIENT_STOPS


# ======================================================================
# ОШИБКИ SWIG
# ======================================================================
def swig_err(e):
    """Извлекает настоящее сообщение из SWIG-исключения pjsua2."""
    if e is None:
        return "(None)"
    for attr in ('info', 'what'):
        try:
            v = getattr(e, attr, None)
            if callable(v):
                try:
                    v = v()
                except Exception:
                    continue
            if v:
                return str(v)
        except Exception:
            pass
    s = str(e)
    if s:
        return s
    return f"{type(e).__name__}"


# ======================================================================
# РЕСУРСЫ
# ======================================================================
def resource_path(relative: str) -> str:
    base = getattr(sys, '_MEIPASS', os.path.dirname(os.path.abspath(__file__)))
    return os.path.join(base, relative)


# ======================================================================
# РЕЧЬ
# ======================================================================
DIGITS_RE = re.compile(r'^[0-9*#]*$')

DIGIT_WORDS = {
    '0': 'ноль', '1': 'один', '2': 'два', '3': 'три', '4': 'четыре',
    '5': 'пять', '6': 'шесть', '7': 'семь', '8': 'восемь',
    '9': 'девять', '*': 'звёздочка', '#': 'решётка',
}


def number_to_speech(number: str) -> str:
    if not number:
        return "номер пуст"
    return " ".join(DIGIT_WORDS.get(ch, ch) for ch in number)


# ======================================================================
# ГЕОМЕТРИЯ / ЦВЕТА
# ======================================================================
def rounded_rect_points(x1, y1, x2, y2, r):
    return [
        x1 + r, y1, x2 - r, y1, x2, y1, x2, y1 + r,
        x2, y2 - r, x2, y2, x2 - r, y2, x1 + r, y2,
        x1, y2, x1, y2 - r, x1, y1 + r, x1, y1,
    ]


def gradient_color(t: float):
    if t <= GRADIENT_STOPS[0][0]:
        return GRADIENT_STOPS[0][1]
    if t >= GRADIENT_STOPS[-1][0]:
        return GRADIENT_STOPS[-1][1]
    for i in range(len(GRADIENT_STOPS) - 1):
        t0, c0 = GRADIENT_STOPS[i]
        t1, c1 = GRADIENT_STOPS[i + 1]
        if t0 <= t <= t1:
            k = (t - t0) / (t1 - t0)
            return tuple(int(c0[j] + (c1[j] - c0[j]) * k) for j in range(3))
    return GRADIENT_STOPS[-1][1]


def rgb_to_hex(rgb):
    return '#{:02X}{:02X}{:02X}'.format(*rgb)