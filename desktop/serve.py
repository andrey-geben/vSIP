#!/usr/bin/env python3
"""Serve the vSIP Desktop preview on localhost only."""

from __future__ import annotations

import argparse
import http.server
import os
import shutil
import subprocess
import threading
import webbrowser
from functools import partial
from pathlib import Path


HERE = Path(__file__).resolve().parent


def find_chromium_browser():
    """Return Edge/Chrome executable, preferring the user's override."""
    candidates = []
    override = os.environ.get("VSIP_BROWSER")
    if override:
        candidates.append(override)
    if os.name == "nt":
        for base in (
            os.environ.get("PROGRAMFILES"),
            os.environ.get("PROGRAMFILES(X86)"),
            os.environ.get("LOCALAPPDATA"),
        ):
            if not base:
                continue
            candidates.extend(
                [
                    os.path.join(base, "Microsoft", "Edge", "Application", "msedge.exe"),
                    os.path.join(base, "Google", "Chrome", "Application", "chrome.exe"),
                ]
            )
    else:
        for name in ("microsoft-edge", "google-chrome", "chromium", "chromium-browser"):
            found = shutil.which(name)
            if found:
                candidates.append(found)
    for candidate in candidates:
        if candidate and os.path.isfile(candidate):
            return candidate
    return None


def open_preview(url):
    """Open a separate Chromium window that exposes local ICE candidates.

    Chrome/Edge normally replace LAN addresses in WebRTC candidates with
    random .local mDNS names. Android's native WebRTC may not resolve them.
    The dedicated profile and the feature flag keep host candidates usable
    for a same-room phone test without touching the user's normal browser.
    """
    browser = find_chromium_browser()
    if not browser:
        print("Chromium-браузер не найден; открываю системный браузер.", flush=True)
        webbrowser.open(url)
        return
    if os.name == "nt":
        base = os.environ.get("LOCALAPPDATA") or str(Path.home())
        profile = Path(base) / "vSIP Desktop Preview" / "profile"
    else:
        profile = Path.home() / ".local" / "share" / "vsip-desktop-preview" / "profile"
    profile.mkdir(parents=True, exist_ok=True)
    try:
        subprocess.Popen(
            [
                browser,
                f"--app={url}",
                "--disable-features=WebRtcHideLocalIpsWithMdns",
                f"--user-data-dir={profile}",
                "--no-first-run",
                "--no-default-browser-check",
                "--window-size=1000,1100",
            ],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        print("Открываю отдельное окно Chromium…", flush=True)
    except OSError as error:
        print(f"Не удалось открыть Chromium: {error}; открываю системный браузер.", flush=True)
        webbrowser.open(url)


class Handler(http.server.SimpleHTTPRequestHandler):
    extensions_map = {
        **http.server.SimpleHTTPRequestHandler.extensions_map,
        ".html": "text/html; charset=utf-8",
        ".css": "text/css; charset=utf-8",
        ".js": "text/javascript; charset=utf-8",
        ".mjs": "text/javascript; charset=utf-8",
        ".svg": "image/svg+xml",
    }

    def end_headers(self) -> None:
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Referrer-Policy", "no-referrer")
        super().end_headers()


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--no-browser", action="store_true")
    args = parser.parse_args()

    handler = partial(Handler, directory=str(HERE))
    server = http.server.ThreadingHTTPServer(("127.0.0.1", args.port), handler)
    server.daemon_threads = True
    url = f"http://127.0.0.1:{args.port}/"
    print(f"vSIP Desktop preview: {url}")
    print("Только локальный адрес. Для остановки нажмите Ctrl+C.")
    if not args.no_browser:
        threading.Timer(0.4, lambda: open_preview(url)).start()
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nОстановлено.")
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
