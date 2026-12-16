# -*- mode: python ; coding: utf-8 -*-
"""
PyInstaller spec для VSipClient.

Текущая сборка — SIP-клиент с аудио через PJSIP, треем, TTS и
аппаратным профилем. P2P-видео в коде ещё не реализовано; при
добавлении WebRTC-стека список PACKAGES нужно будет расширить
(aiortc, av, sounddevice, aioice, pylibsrtp и т. д.).

Сборка: pyinstaller vsip_client.spec --clean
"""

from PyInstaller.utils.hooks import collect_all
import os


# ======================================================================
# СБОР ЗАВИСИМОСТЕЙ
# ======================================================================
datas = []
binaries = []
hiddenimports = []

# Пакеты, которые нужно собрать целиком (модули + бинарники + метаданные).
# cv2, PIL и numpy подключаются штатными hook'ами PyInstaller через обычный
# анализ импортов; collect_all для них тянет лишние .pyi и тесты.
PACKAGES = [
    'pjsua2',   # _pjsua2.pyd + runtime DLL (своего hook у пакета нет)
    'pystray',  # бэкенды трея
]

for pkg in PACKAGES:
    try:
        d, b, h = collect_all(pkg)
        datas += d
        binaries += b
        hiddenimports += h
        print(f"[Spec] OK {pkg}: datas={len(d)}, binaries={len(b)}, hidden={len(h)}")
    except Exception as e:
        print(f"[Spec] WARN {pkg}: {e}")


# Явные hidden-imports (Windows COM для SAPI TTS и т. д.).
hiddenimports += [
    'win32com',
    'win32com.client',
    'win32timezone',
    'pythoncom',
    'pywintypes',
    'asyncio',
    'queue',
    'struct',
    'zlib',
]


# Ресурсы (иконка).
if os.path.exists('app.ico'):
    datas += [('app.ico', '.')]
    print("[Spec] app.ico добавлен")

if os.path.isdir('assets'):
    datas += [('assets', 'assets')]
    print("[Spec] assets/ добавлена")


# ======================================================================
# ANALYSIS
# ======================================================================
a = Analysis(
    ['vsip_client.py'],
    pathex=[],
    binaries=binaries,
    datas=datas,
    hiddenimports=hiddenimports,
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=[
        # Исключаем то, что точно не нужно, чтобы уменьшить exe.
        'matplotlib',
        'pandas',
        'scipy',
        'IPython',
        'jupyter',
        'notebook',
        'pytest',
        'tkinter.test',
        'test',
        'unittest',
        'unittest.mock',
        'numpy.testing',
        'numpy.f2py',
        'PIL.ImageQt',
        'PyQt5',
        'PyQt6',
        'PySide2',
        'PySide6',
    ],
    noarchive=False,
)

pyz = PYZ(a.pure)


# ======================================================================
# EXE
# ======================================================================
exe = EXE(
    pyz,
    a.scripts,
    a.binaries,
    a.datas,
    [],
    name='VSipClient',
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=True,
    upx_exclude=[
        'vcruntime140.dll',
        'python312.dll',
        'avcodec-*.dll',
        'avformat-*.dll',
        'avutil-*.dll',
        'swscale-*.dll',
        'portaudio_x64.dll',
    ],
    runtime_tmpdir=None,
    console=False,
    disable_windowed_traceback=False,
    argv_emulation=False,
    target_arch=None,
    codesign_identity=None,
    entitlements_file=None,
    icon='app.ico' if os.path.exists('app.ico') else None,
)
