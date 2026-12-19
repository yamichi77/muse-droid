# Adapted for Android Use from Muse Gadget Everywhere, Apache-2.0. See NOTICE.
"""Android lifecycle adapter for upstream, with real status and graceful stop."""
from __future__ import annotations

import asyncio
import concurrent.futures
import json
import threading


_guard = threading.Lock()
_loop = None
_service = None
_runtime = None
_stop_requested = False


def prepare_start():
    global _stop_requested
    with _guard:
        _stop_requested = False


def stop():
    global _stop_requested
    with _guard:
        _stop_requested = True
        if _loop is not None and _service is not None:
            _loop.call_soon_threadsafe(_service.stop)


def invoke(command: str, params_json: str, pc=False) -> str:
    with _guard:
        runtime = _runtime
    if runtime is None:
        return json.dumps({"ok": False, "error": "Start the gadget service first"})
    return json.dumps(runtime.run(command, json.loads(params_json), pc=pc), allow_nan=False)


def _running():
    with _guard:
        return _loop, _service


def _live(service):
    """The registered session whose pairing is still the saved one (upstream's Service._routable)."""
    from musegadget import config
    session = service._current
    if session is None or session.registered_at is None or not config.pairing_is(service._owner):
        return None
    return session


def with_session(fn, timeout: float):
    """Run ``await fn(session)`` on the service loop with the live session, from any thread."""
    return with_service(lambda _service, session: fn(session), timeout)


def with_service(fn, timeout: float):
    """Like ``with_session``, but runs ``await fn(service, session)``."""
    loop, service = _running()
    if loop is None or service is None:
        raise ConnectionError("Not connected to Muse")

    async def call():
        session = _live(service)
        if session is None:
            raise ConnectionError("Not connected to Muse")
        return await fn(service, session)

    try:
        future = asyncio.run_coroutine_threadsafe(call(), loop)
    except RuntimeError:   # the loop closed as the service stopped
        raise ConnectionError("Not connected to Muse") from None
    try:
        return future.result(timeout)
    except concurrent.futures.TimeoutError:
        future.cancel()
        raise TimeoutError("The Muse did not answer in time") from None



def main(files_dir, cache_dir, display_name, native, proxy="", no_proxy=""):
    from androidtv.env import configure
    configure(files_dir, cache_dir, proxy, no_proxy)
    from musegadget import config, identity
    from musegadget.service import Service
    from androidtv.commands import Runtime, GUIDE, MODEL_ID, MODEL_NAME
    runtime = Runtime(native)
    service = Service(identity=identity.load_or_create(), executor=runtime,
                      sdk_token=config.sdk_token(), display_name=display_name,
                      model_id=MODEL_ID, model_name=MODEL_NAME, guide=GUIDE)
    asyncio.run(_serve(service, runtime))


async def _serve(service, runtime):
    global _loop, _service, _runtime
    with _guard:
        _loop, _service, _runtime = asyncio.get_running_loop(), service, runtime
        if _stop_requested:
            service.stop()
    from androidtv.avatar import watch
    avatar = asyncio.create_task(watch(service, runtime.native, _live))
    monitor = asyncio.create_task(_observe(service, runtime))
    try:
        await service.run()
    finally:
        monitor.cancel()
        avatar.cancel()
        await asyncio.gather(monitor, avatar, return_exceptions=True)
        with _guard:
            _runtime, _service, _loop = None, None, None


async def _observe(service, runtime):
    from musegadget import config
    previous = None
    while not service._stop.is_set():
        try:
            if _live(service):
                state = "connected"
            elif not config.load_json(config.PAIRING_FILE):
                state = "unpaired"
            else:
                state = "reconnecting"
            if state != previous:
                runtime.native.updateState(state)
                previous = state
        except Exception:
            runtime.native.updateState("error")
            previous = None
        await asyncio.sleep(0.6)


def post(text, jpeg=None):
    """Used for reviewed messages, opt-in device events and opt-in Muse sharing."""
    from musegadget.link_client import acknowledgement

    async def send(session):
        if jpeg is not None:
            result = await session.send_image(bytes(jpeg), "image/jpeg", message=text)
        else:
            result = await session.send_chat(text)
        acknowledgement(result)
        return True

    try:
        return with_session(send, 40)
    except Exception:
        return False

