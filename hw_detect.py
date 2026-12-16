"""
hw_detect.py — определение аппаратных возможностей ПК.

Аудиоустройства перечисляются через PJSIP (быстро), камеры — через OpenCV
(медленно, поэтому полное сканирование камер можно запускать в фоне).

Профиль кэшируется в %LOCALAPPDATA%\\SipClient.
"""

import json
import logging
import os
import platform
import socket
import threading
import time
from dataclasses import dataclass, field, asdict
from typing import Optional, List


logger = logging.getLogger(__name__)

HW_PROFILE_VERSION = 3

CANDIDATE_RESOLUTIONS = [
    (320, 240), (640, 480), (800, 600), (1280, 720), (1920, 1080),
]


def _cache_dir() -> str:
    base = (os.environ.get('LOCALAPPDATA')
            or os.environ.get('APPDATA')
            or os.path.expanduser('~'))
    path = os.path.join(base, 'SipClient')
    try:
        os.makedirs(path, exist_ok=True)
    except OSError:
        pass
    return path


def _profile_path() -> str:
    user = (os.environ.get('USERNAME')
            or os.environ.get('USER')
            or 'default')
    # Убираем потенциально опасные символы из имени пользователя
    user_safe = ''.join(c if c.isalnum() or c in '-_.' else '_' for c in user)
    return os.path.join(_cache_dir(), f'hw_profile_{user_safe}.json')


def _fingerprint(endpoint=None) -> str:
    """Отпечаток окружения и подключённых аудио/видеоустройств."""
    parts = [
        platform.system(),
        platform.release(),
        platform.machine(),
        socket.gethostname(),
        os.environ.get('PROCESSOR_IDENTIFIER', ''),
    ]
    if endpoint is not None:
        try:
            names = sorted(
                str(d.name) for d in endpoint.audDevManager().enumDev2())
            parts.append('audio=' + ';'.join(names))
        except Exception as e:
            logger.debug('Не удалось получить список аудиоустройств: %s', e)
        try:
            names = sorted(
                str(d.name) for d in endpoint.vidDevManager().enumDev2())
            parts.append('video=' + ';'.join(names))
        except Exception as e:
            logger.debug('Не удалось получить список видеоустройств: %s', e)
    return '|'.join(parts)


@dataclass
class AudioDevice:
    id: int
    name: str
    driver: str
    input_count: int
    output_count: int
    is_default: bool = False

    @property
    def can_capture(self) -> bool:
        return self.input_count > 0

    @property
    def can_playback(self) -> bool:
        return self.output_count > 0


@dataclass
class CameraInfo:
    index: int
    name: str = ''
    max_width: int = 0
    max_height: int = 0
    supported_resolutions: List[str] = field(default_factory=list)
    max_fps: int = 0
    available: bool = True
    error: str = ''


@dataclass
class HardwareProfile:
    version: int = HW_PROFILE_VERSION
    detected_at: float = 0.0
    fingerprint: str = ''

    audio_capture: Optional[AudioDevice] = None
    audio_playback: Optional[AudioDevice] = None
    audio_devices: List[AudioDevice] = field(default_factory=list)

    cameras: List[CameraInfo] = field(default_factory=list)

    audio_codecs: List[str] = field(default_factory=list)
    video_codecs: List[str] = field(default_factory=list)

    has_audio: bool = False
    has_video: bool = False

    warnings: List[str] = field(default_factory=list)


def _safe_str(s) -> str:
    """Убирает суррогатные символы (кривая кодировка Windows)."""
    if not isinstance(s, str):
        return str(s)
    try:
        return s.encode('utf-8', errors='replace').decode('utf-8')
    except Exception:
        return ''.join(c for c in s if 0 < ord(c) < 0x110000)


def camera_count() -> int:
    """Быстро определяет число доступных камер. -1 — OpenCV недоступен."""
    try:
        import cv2
    except ImportError:
        return -1
    count = 0
    for idx in range(5):
        cap = None
        try:
            cap = cv2.VideoCapture(idx, cv2.CAP_DSHOW)
            if cap.isOpened():
                count += 1
        except Exception:
            pass
        finally:
            if cap is not None:
                try:
                    cap.release()
                except Exception:
                    pass
    return count


class HardwareDetector:
    def __init__(self, endpoint=None):
        self.ep = endpoint
        self._lock = threading.RLock()

    # ---------- АУДИО ----------
    def _extract_dev_id(self, dev, fallback: int) -> int:
        """
        Извлекает числовой id из AudioDevInfo.
        В pjsua2-wheel d.id может быть SWIG-указателем, а не числом.
        """
        try:
            id_obj = dev.id
            if isinstance(id_obj, int):
                return int(id_obj)
            if hasattr(id_obj, 'value'):
                try:
                    v = int(id_obj.value)
                    if 0 <= v < 1000:
                        return v
                except Exception:
                    pass
            if hasattr(id_obj, 'getValue'):
                try:
                    v = int(id_obj.getValue())
                    if 0 <= v < 1000:
                        return v
                except Exception:
                    pass
            try:
                v = int(id_obj)
                if 0 <= v < 1000:
                    return v
            except Exception:
                pass
        except Exception:
            pass
        return fallback

    def detect_audio_devices(self) -> List[AudioDevice]:
        if self.ep is None:
            return []
        result: List[AudioDevice] = []
        try:
            mgr = self.ep.audDevManager()
            devs = mgr.enumDev2()
            for idx, d in enumerate(devs):
                did = self._extract_dev_id(d, fallback=idx)
                name = _safe_str(getattr(d, 'name', '') or '')
                driver = _safe_str(getattr(d, 'driver', '') or '')
                try:
                    in_cnt = int(getattr(d, 'inputCount', 0))
                except Exception:
                    in_cnt = 0
                try:
                    out_cnt = int(getattr(d, 'outputCount', 0))
                except Exception:
                    out_cnt = 0
                result.append(AudioDevice(
                    id=did,
                    name=name,
                    driver=driver,
                    input_count=in_cnt,
                    output_count=out_cnt,
                ))
                logger.debug('audio #%s: %r [%s] in=%s out=%s',
                             did, name, driver, in_cnt, out_cnt)
        except Exception as e:
            logger.warning('Перечисление аудиоустройств: %s', e)
        return result

    def _pick_audio(self, devices: List[AudioDevice]):
        """
        Выбирает capture и playback. Пропускает Wave mapper
        (сломан на Windows 10/11) по имени.
        """
        cap = None
        play = None
        for d in devices:
            name_l = d.name.lower()
            if 'wave mapper' in name_l:
                continue
            if 'wave-mapper' in name_l:
                continue
            if 'маппер' in name_l or 'mapпер' in name_l:
                continue
            if cap is None and d.can_capture:
                cap = d
            if play is None and d.can_playback:
                play = d
        return cap, play

    # ---------- ВИДЕО ----------
    def detect_cameras(self) -> List[CameraInfo]:
        try:
            import cv2
        except ImportError:
            return []
        cameras: List[CameraInfo] = []
        for idx in range(5):
            info = self._probe_camera(cv2, idx)
            if info is not None:
                cameras.append(info)
        return cameras

    def _probe_camera(self, cv2, index: int) -> Optional[CameraInfo]:
        try:
            cap = cv2.VideoCapture(index, cv2.CAP_DSHOW)
        except Exception:
            return None
        if not cap.isOpened():
            try:
                cap.release()
            except Exception:
                pass
            return None
        info = CameraInfo(index=index, available=True)
        supported = []
        max_w, max_h = 0, 0
        for w, h in CANDIDATE_RESOLUTIONS:
            try:
                cap.set(cv2.CAP_PROP_FRAME_WIDTH, w)
                cap.set(cv2.CAP_PROP_FRAME_HEIGHT, h)
                ok, frame = cap.read()
                if ok and frame is not None:
                    fh, fw = frame.shape[:2]
                    supported.append(f"{fw}x{fh}")
                    if fw * fh > max_w * max_h:
                        max_w, max_h = fw, fh
            except Exception as e:
                info.error = str(e)
        try:
            fps = cap.get(cv2.CAP_PROP_FPS)
            info.max_fps = int(fps) if fps and fps > 0 else 0
        except Exception:
            pass
        try:
            cap.release()
        except Exception:
            pass
        if not supported:
            return None
        info.max_width = max_w
        info.max_height = max_h
        info.supported_resolutions = sorted(set(supported))
        return info

    # ---------- КОДЕКИ ----------
    def detect_audio_codecs(self) -> List[str]:
        if self.ep is None:
            return []
        try:
            return [str(c.codecId) for c in self.ep.codecEnum2()
                    if c.priority > 0]
        except Exception as e:
            logger.warning('Аудиокодеки: %s', e)
            return []

    def detect_video_codecs(self) -> List[str]:
        if self.ep is None:
            return []
        try:
            return [str(c.codecId) for c in self.ep.videoCodecEnum2()
                    if c.priority > 0]
        except Exception as e:
            logger.debug('Видеокодеки: %s', e)
            return []

    # ---------- ЧАСТИЧНОЕ СКАНИРОВАНИЕ ----------
    def detect_audio_only(self) -> HardwareProfile:
        """Быстрая часть профиля: аудио и кодеки, без камер."""
        with self._lock:
            p = HardwareProfile()
            p.detected_at = time.time()
            p.fingerprint = _fingerprint(self.ep)

            p.audio_devices = self.detect_audio_devices()
            cap, play = self._pick_audio(p.audio_devices)
            p.audio_capture = cap
            p.audio_playback = play
            p.has_audio = (cap is not None) or (play is not None)
            if cap is None:
                p.warnings.append("Нет рабочего устройства захвата звука")
            if play is None:
                p.warnings.append("Нет рабочего устройства воспроизведения")

            p.audio_codecs = self.detect_audio_codecs()
            p.video_codecs = self.detect_video_codecs()
            return p

    # ---------- ПОЛНОЕ СКАНИРОВАНИЕ ----------
    def detect_all(self) -> HardwareProfile:
        with self._lock:
            p = self.detect_audio_only()
            p.cameras = self.detect_cameras()
            p.has_video = len(p.cameras) > 0
            if not p.has_video:
                p.warnings.append("Видеокамеры не обнаружены")
            return p


# ======================================================================
# СЕРИАЛИЗАЦИЯ
# ======================================================================
def profile_to_dict(p: HardwareProfile) -> dict:
    return asdict(p)


def profile_from_dict(d: dict) -> HardwareProfile:
    p = HardwareProfile()
    p.version = int(d.get('version', HW_PROFILE_VERSION))
    p.detected_at = float(d.get('detected_at', 0))
    p.fingerprint = str(d.get('fingerprint', ''))
    p.has_audio = bool(d.get('has_audio', False))
    p.has_video = bool(d.get('has_video', False))
    p.audio_codecs = list(d.get('audio_codecs', []))
    p.video_codecs = list(d.get('video_codecs', []))
    p.warnings = list(d.get('warnings', []))

    def _dev(x):
        return AudioDevice(**x) if x else None

    p.audio_capture = _dev(d.get('audio_capture'))
    p.audio_playback = _dev(d.get('audio_playback'))
    p.audio_devices = [_dev(x) for x in d.get('audio_devices', []) if x]
    p.cameras = [CameraInfo(**x) for x in d.get('cameras', []) if x]
    return p


def save_profile(p: HardwareProfile, path: Optional[str] = None) -> str:
    if path is None:
        path = _profile_path()
    try:
        # ensure_ascii=True — русские имена сохранятся как \uXXXX.
        with open(path, 'w', encoding='utf-8') as f:
            json.dump(profile_to_dict(p), f,
                      ensure_ascii=True, indent=2)
    except Exception as e:
        logger.warning('Сохранение профиля: %s', e)
    return path


def load_profile(path: Optional[str] = None) -> Optional[HardwareProfile]:
    if path is None:
        path = _profile_path()
    if not os.path.exists(path):
        return None
    try:
        with open(path, 'r', encoding='utf-8-sig') as f:
            data = json.load(f)
        p = profile_from_dict(data)
        if p.version != HW_PROFILE_VERSION:
            logger.info('Профиль устарел: v%s != v%s',
                        p.version, HW_PROFILE_VERSION)
            return None
        return p
    except Exception as e:
        logger.warning('Загрузка профиля: %s', e)
        return None


# ======================================================================
# ГЛАВНЫЕ ФУНКЦИИ
# ======================================================================
def complete_profile(profile: HardwareProfile, force: bool = False) -> HardwareProfile:
    """
    Дополняет аудиопрофиль данными камер и сохраняет кэш.

    Не обращается к PJSIP, поэтому безопасна для фонового потока.
    """
    cams = None
    if not force:
        cached = load_profile()
        if (cached is not None
                and cached.fingerprint == profile.fingerprint):
            current = camera_count()
            if current == len(cached.cameras):
                cams = cached.cameras
            elif current < 0:
                # OpenCV недоступен — камеры проверить нельзя.
                cams = cached.cameras
    if cams is None:
        cams = HardwareDetector(None).detect_cameras()

    profile.cameras = cams
    profile.has_video = bool(cams)
    cam_warning = "Видеокамеры не обнаружены"
    if not cams and cam_warning not in profile.warnings:
        profile.warnings.append(cam_warning)
    if cams and cam_warning in profile.warnings:
        profile.warnings.remove(cam_warning)

    save_profile(profile)
    logger.info('Профиль готов: аудио=%s, камер=%s',
                profile.has_audio, len(profile.cameras))
    return profile


def get_or_detect(endpoint, force: bool = False) -> HardwareProfile:
    """
    Синхронное полное сканирование (аудио через PJSIP + камеры).
    Вызывать из основного потока, если endpoint принадлежит PJSIP.
    В клиенте используется detect_audio_only + complete_profile в фоне.
    """
    p = HardwareDetector(endpoint).detect_audio_only()
    return complete_profile(p, force=force)


def _dev_str(d: Optional[AudioDevice]) -> str:
    if d is None:
        return "(нет)"
    return f"#{d.id} '{d.name}' [{d.driver}]"


# ======================================================================
# КОМПАКТНЫЙ ПРОФИЛЬ ДЛЯ P2P
# ======================================================================
def to_p2p_dict(p: Optional[HardwareProfile]) -> dict:
    if p is None:
        return {"available": False}
    cam = p.cameras[0] if p.cameras else None
    return {
        "available": True,
        "has_audio": p.has_audio,
        "has_video": p.has_video,
        "camera_count": len(p.cameras),
        "video_max": (
            f"{cam.max_width}x{cam.max_height}" if cam else ""
        ),
        "video_resolutions": cam.supported_resolutions if cam else [],
        "video_fps": cam.max_fps if cam else 0,
        "audio_codecs": p.audio_codecs,
        "video_codecs": p.video_codecs,
        "hostname": socket.gethostname(),
        "os": f"{platform.system()} {platform.release()}",
    }


if __name__ == '__main__':
    logging.basicConfig(level=logging.INFO)
    print("=" * 60)
    print("hw_detect — проверка модуля без PJSIP")
    print("=" * 60)
    detector = HardwareDetector(endpoint=None)
    cams = detector.detect_cameras()
    print(f"Найдено камер: {len(cams)}")
    for c in cams:
        print(f"  #{c.index}: max {c.max_width}x{c.max_height} "
              f"@ {c.max_fps}fps")
        print(f"     поддерживает: {c.supported_resolutions}")
    print(f"\nПрофиль: {_profile_path()}")
