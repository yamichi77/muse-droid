"""Fetch the paired Muse still over its existing authenticated Gadget API stream."""
import asyncio
import hashlib
import json
import re

IDENTITY = "/api/gadget/identity"
MAX_IMAGE = 2 * 1024 * 1024


def target(data, *, rendition=True):
    result = data["result"]
    avatar = result.get("avatar") or {}
    image = avatar.get("image") or {}
    for key in ("dark", "light"):
        url = image.get(key)
        if (isinstance(url, str) and url.startswith(IDENTITY + "/avatar?")
                and 0 < len(url.split("?", 1)[1]) and len(url) <= 1024
                and re.fullmatch(r"[!-~]+", url) and "#" not in url and chr(92) not in url):
            break
    else:
        return None
    rend = avatar.get("still_renditions")
    if not rendition or not isinstance(rend, dict):
        rend = {}
    sizes = rend.get("sizes")
    formats = rend.get("formats")
    sizes = [s for s in sizes if type(s) is int and 0 < s <= 2048] if isinstance(sizes, list) else []
    if sizes and isinstance(formats, list) and "webp" in formats:
        size = min((s for s in sizes if s >= 512), default=max(sizes))
        url += f"&size={size}&format=webp"
    rev = result.get("updated_ms")
    return url, hashlib.sha256(f"{url}:{rev}".encode()).hexdigest() if rev else ""


async def fetch(session, path, limit):
    async with session.stream_http("GET", path, service="gadget", max_buffer_bytes=limit) as stream:
        if stream.status != 200:
            return stream.status, None
        body = bytearray()
        async for chunk in stream:
            if len(body) + len(chunk) > limit:
                raise ValueError("oversize")
            body.extend(chunk)
        return 200, bytes(body)


async def sync(session, native, live):
    if not live():
        return "offline"
    status, data = await fetch(session, IDENTITY, 65536)
    if not live():
        return "offline"
    if status != 200:
        return f"identity_{status}"
    identity = json.loads(data)
    source = target(identity)
    if not source:
        return "pending"
    url, rev = source
    if rev and native.avatarRevision() == rev:
        return "current"
    pending = 0
    while True:
        if not live():
            return "offline"
        status, blob = await fetch(session, url, MAX_IMAGE)
        if not live():
            return "offline"
        if status in (400, 406, 415, 422):
            # A server may advertise WebP before its renderer supports this size.
            # Use only the original path from the same identity, never retry a denial.
            original = target(identity, rendition=False)[0]
            if original != url:
                url = original
                continue
        if status != 202 or pending == 3:
            break
        pending += 1
        await asyncio.sleep(5)
    if status != 200:
        return f"image_{status}"
    ok = await asyncio.to_thread(native.acceptAvatar, blob, rev)
    return "current" if ok else "decode_error"


async def watch(service, native, live_session):
    last = None
    due = 0
    retry = 30
    loop = asyncio.get_running_loop()
    while not service._stop.is_set():
        try:
            session = live_session(service)
            if session is not last:
                last, due, retry = session, 0, 30
                if session is None:
                    native.avatarStatus("offline")
            if session and (native.takeAvatarRefresh() or loop.time() >= due):
                def live():
                    return not service._stop.is_set() and live_session(service) is session

                native.avatarStatus("syncing")
                try:
                    result = await asyncio.wait_for(sync(session, native, live), 45)
                    if not live():
                        result = "offline"
                except asyncio.CancelledError:
                    native.avatarStatus("offline")
                    raise
                except Exception:
                    result = "retry"
                native.avatarStatus(result)
                due = loop.time() + (900 if result == "current" else retry)
                retry = 30 if result == "current" else min(900, retry * 2)
        except Exception:
            due = loop.time() + retry
        await asyncio.sleep(2)
