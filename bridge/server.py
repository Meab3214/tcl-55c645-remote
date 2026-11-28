"""Local Wi-Fi bridge for the TCL 55C645 Google TV remote web UI.

The Android TV Remote v2 library is community-maintained and the protocol is
not a published TCL API. This service stays on the user's local network.
"""
from __future__ import annotations

import asyncio
import ipaddress
import json
import os
import re
from pathlib import Path
from typing import Any

from fastapi import FastAPI, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse
from androidtvremote2 import AndroidTVRemote, CannotConnect, ConnectionClosed, InvalidAuth

ROOT = Path(__file__).resolve().parents[1]
STATE_DIR = Path(os.environ.get("TCL_REMOTE_STATE", str(Path.home() / ".tcl_55c645_remote")))
STATE_DIR.mkdir(parents=True, exist_ok=True)
app = FastAPI(title="TCL 55C645 Local Remote Bridge")

KEYS = {
    "mute": "MUTE", "power": "POWER", "channel_list": "TV", "assistant": "SEARCH",
    "settings": "SETTINGS", "up": "DPAD_UP", "down": "DPAD_DOWN", "left": "DPAD_LEFT",
    "right": "DPAD_RIGHT", "ok": "DPAD_CENTER", "back": "BACK", "home": "HOME",
    "epg": "GUIDE", "input": "TV_INPUT", "volume_up": "VOLUME_UP", "volume_down": "VOLUME_DOWN",
    "channel_up": "CHANNEL_UP", "channel_down": "CHANNEL_DOWN", "options": "MENU",
}
APP_LINKS = {
    "netflix": "https://www.netflix.com/title",
    "prime_video": "https://app.primevideo.com",
    "youtube": "https://www.youtube.com",
    # The remote protocol accepts app IDs. TCL names can vary by region.
    "guard": "com.tcl.guard",
    "media": "com.tcl.ui_mediaCenter",
    "tcl_channel": "com.tcl.waterfall.overseas",
}


def clean_host(value: str) -> str:
    host = value.strip()
    address = ipaddress.ip_address(host)
    if not address.is_private:
        raise ValueError("يجب أن يكون عنوان التلفزيون من الشبكة المحلية")
    return str(address)


def cert_paths(host: str) -> tuple[Path, Path]:
    safe = re.sub(r"[^a-zA-Z0-9_.-]", "_", host)
    folder = STATE_DIR / safe
    folder.mkdir(parents=True, exist_ok=True)
    return folder / "client.pem", folder / "client-key.pem"


@app.get("/")
async def home() -> FileResponse:
    return FileResponse(ROOT / "index.html")


@app.get("/manifest.webmanifest")
async def manifest() -> FileResponse:
    return FileResponse(ROOT / "manifest.webmanifest", media_type="application/manifest+json")


@app.get("/sw.js")
async def service_worker() -> FileResponse:
    return FileResponse(ROOT / "sw.js", media_type="application/javascript")


@app.websocket("/ws")
async def websocket_remote(socket: WebSocket) -> None:
    await socket.accept()
    remote: AndroidTVRemote | None = None
    try:
        while True:
            message = json.loads(await socket.receive_text())
            kind = message.get("type")
            if kind == "hello":
                await socket.send_json({"type": "status", "connected": False, "transport": "Wi-Fi", "model": "TCL 55C645"})
            elif kind == "pair_start":
                host = clean_host(str(message.get("host", "")))
                cert, key = cert_paths(host)
                remote = AndroidTVRemote("TCL 55C645 Web Remote", str(cert), str(key), host, enable_voice=False)
                if cert.exists() and key.exists():
                    await remote.async_connect()
                    remote.keep_reconnecting()
                    await socket.send_json({"type": "paired", "connected": True, "transport": "Wi-Fi"})
                else:
                    await remote.async_generate_cert_if_missing()
                    name, mac = await remote.async_get_name_and_mac()
                    await remote.async_start_pairing()
                    await socket.send_json({"type": "pairing_required", "name": name, "mac": mac, "host": host})
            elif kind == "pair_finish":
                if remote is None:
                    raise ValueError("ابدأ الاقتران أولًا")
                code = str(message.get("code", "")).strip().upper()
                if not re.fullmatch(r"[0-9A-F]{6}", code):
                    raise ValueError("أدخل رمز الاقتران المكوّن من 6 خانات كما يظهر على التلفزيون")
                await remote.async_finish_pairing(code)
                await remote.async_connect()
                remote.keep_reconnecting()
                await socket.send_json({"type": "paired", "connected": True, "transport": "Wi-Fi"})
            elif kind == "command":
                if remote is None:
                    raise ValueError("لم يتم إقران الشاشة")
                command = str(message.get("command", ""))
                payload: dict[str, Any] = message.get("payload") or {}
                if command in KEYS:
                    remote.send_key_command(KEYS[command])
                elif command == "type_text":
                    text = str(payload.get("text", ""))
                    if not text or len(text) > 500:
                        raise ValueError("النص فارغ أو أطول من الحد المسموح")
                    remote.send_text(text)
                elif command in APP_LINKS:
                    remote.send_launch_app_command(APP_LINKS[command])
                elif command == "keyboard":
                    await socket.send_json({"type": "info", "message": "استخدم لوحة المفاتيح في الصفحة لإرسال النص"})
                elif command in {"tcl_home", "quick_panel"}:
                    await socket.send_json({"type": "error", "message": "هذا اختصار خاص ببرنامج TCL ولا يملك أمرًا قياسيًا مؤكدًا ضمن Android TV Remote"})
                else:
                    await socket.send_json({"type": "error", "message": f"الأمر غير مدعوم: {command}"})
            else:
                await socket.send_json({"type": "error", "message": "نوع الطلب غير معروف"})
    except WebSocketDisconnect:
        pass
    except (ValueError, CannotConnect, ConnectionClosed, InvalidAuth, OSError) as exc:
        try:
            await socket.send_json({"type": "error", "message": str(exc) or "تعذر الاتصال بالتلفزيون"})
        except RuntimeError:
            pass
    except Exception as exc:  # keep the client informed without leaking internals
        try:
            await socket.send_json({"type": "error", "message": f"تعذر إكمال الطلب: {type(exc).__name__}"})
        except RuntimeError:
            pass
    finally:
        if remote is not None:
            try:
                remote.disconnect()
            except Exception:
                pass
