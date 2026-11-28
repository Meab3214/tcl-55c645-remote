"""Android TV Remote v2 client used by the native Android application."""
from __future__ import annotations

import asyncio
import ipaddress
import json
import re
import threading
from pathlib import Path
from typing import Any

from androidtvremote2 import AndroidTVRemote

_loop: asyncio.AbstractEventLoop | None = None
_thread: threading.Thread | None = None
_remote: AndroidTVRemote | None = None
_host: str | None = None
_state_dir = Path(".")
_guard = threading.RLock()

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
    "guard": "com.tcl.guard",
    "media": "com.tcl.ui_mediaCenter",
    "tcl_channel": "com.tcl.waterfall.overseas",
}


def configure(storage_path: str) -> None:
    global _state_dir
    _state_dir = Path(storage_path) / "tcl_remote_pairing"
    _state_dir.mkdir(parents=True, exist_ok=True)


def start_event_loop() -> None:
    global _loop, _thread
    if _loop is not None:
        return
    ready = threading.Event()

    def worker() -> None:
        global _loop
        loop = asyncio.new_event_loop()
        asyncio.set_event_loop(loop)
        _loop = loop
        ready.set()
        loop.run_forever()

    _thread = threading.Thread(target=worker, name="TCL-TV-Remote-Loop", daemon=True)
    _thread.start()
    ready.wait(timeout=5)
    if _loop is None:
        raise RuntimeError("تعذر تشغيل محرك الاتصال")


def _json(value: dict[str, Any]) -> str:
    return json.dumps(value, ensure_ascii=False)


def _paths(host: str) -> tuple[Path, Path]:
    safe = re.sub(r"[^a-zA-Z0-9_.-]", "_", host)
    folder = _state_dir / safe
    folder.mkdir(parents=True, exist_ok=True)
    return folder / "client.pem", folder / "client-key.pem"


def _submit(coro: Any, timeout: float = 30) -> Any:
    start_event_loop()
    assert _loop is not None
    return asyncio.run_coroutine_threadsafe(coro, _loop).result(timeout=timeout)


async def _connect_wifi(host_value: str) -> dict[str, Any]:
    global _remote, _host
    try:
        host = str(ipaddress.ip_address(host_value.strip()))
    except ValueError:
        return {"type": "error", "message": "أدخل عنوان IP صحيحًا للتلفزيون"}
    if not ipaddress.ip_address(host).is_private:
        return {"type": "error", "message": "اتصل بعنوان التلفزيون داخل الشبكة المحلية"}

    with _guard:
        if _remote is not None:
            try:
                _remote.disconnect()
            except Exception:
                pass
            _remote = None

    cert, key = _paths(host)
    remote = AndroidTVRemote("TCL 55C645 Android Remote", str(cert), str(key), host, enable_voice=False)
    _remote, _host = remote, host
    if cert.exists() and key.exists():
        try:
            await remote.async_connect()
            remote.keep_reconnecting()
            return {"type": "paired", "connected": True, "transport": "Wi-Fi"}
        except Exception as exc:
            return {"type": "error", "message": f"تعذر إعادة الاتصال: {str(exc)[:180]}"}

    try:
        await remote.async_generate_cert_if_missing()
        await remote.async_get_name_and_mac()
        await remote.async_start_pairing()
        return {"type": "pairing_required", "host": host}
    except Exception as exc:
        return {"type": "error", "message": f"تعذر بدء الاقتران: {str(exc)[:180]}"}


async def _finish_pairing(code_value: str) -> dict[str, Any]:
    global _remote
    code = code_value.strip().upper()
    if not re.fullmatch(r"[0-9A-F]{6}", code):
        return {"type": "error", "message": "أدخل رمز التلفزيون المكوّن من 6 خانات"}
    if _remote is None:
        return {"type": "error", "message": "ابدأ الاقتران أولًا"}
    try:
        await _remote.async_finish_pairing(code)
        await _remote.async_connect()
        _remote.keep_reconnecting()
        return {"type": "paired", "connected": True, "transport": "Wi-Fi"}
    except Exception as exc:
        return {"type": "error", "message": f"تعذر إكمال الاقتران: {str(exc)[:180]}"}


async def _send(command: str, payload_json: str) -> dict[str, Any]:
    if _remote is None:
        return {"type": "error", "message": "اتصل بالتلفزيون أولًا"}
    try:
        payload: dict[str, Any] = json.loads(payload_json or "{}")
        if command in KEYS:
            _remote.send_key_command(KEYS[command])
        elif command == "type_text":
            text = str(payload.get("text", ""))
            if not text or len(text) > 500:
                return {"type": "error", "message": "النص فارغ أو أطول من الحد المسموح"}
            _remote.send_text(text)
        elif command in APP_LINKS:
            _remote.send_launch_app_command(APP_LINKS[command])
        elif command == "keyboard":
            return {"type": "info", "message": "استخدم لوحة المفاتيح في التطبيق لإرسال النص"}
        else:
            return {"type": "error", "message": "هذا الزر غير مدعوم عبر Wi-Fi"}
        return {"type": "sent", "command": command}
    except Exception as exc:
        return {"type": "error", "message": f"تعذر إرسال الأمر: {str(exc)[:180]}"}


def connect_wifi(host: str) -> str:
    try:
        return _json(_submit(_connect_wifi(host)))
    except Exception as exc:
        return _json({"type": "error", "message": f"تعذر الاتصال: {str(exc)[:180]}"})


def finish_pairing(code: str) -> str:
    try:
        return _json(_submit(_finish_pairing(code)))
    except Exception as exc:
        return _json({"type": "error", "message": f"تعذر إكمال الاقتران: {str(exc)[:180]}"})


def send_command(command: str, payload_json: str = "{}") -> str:
    try:
        return _json(_submit(_send(command, payload_json), timeout=5))
    except Exception as exc:
        return _json({"type": "error", "message": f"تعذر إرسال الأمر: {str(exc)[:180]}"})
