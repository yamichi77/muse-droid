# Adapted for Android Use from Muse Gadget Everywhere, Apache-2.0. See NOTICE.
"""Android lifecycle adapter for upstream, with real status and graceful stop."""
from __future__ import annotations

import asyncio
import concurrent.futures
import json
import threading
import time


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


def invoke(command: str, params_json: str, pc=False, link=None) -> str:
    with _guard:
        runtime = None if _stop_requested else _runtime
    if runtime is None:
        return json.dumps({"ok": False, "error": "Start the gadget service first"})
    return json.dumps(runtime.run(command, json.loads(params_json), pc=pc, link=link),
                      ensure_ascii=False, allow_nan=False)


def _live(service):
    """The registered session whose pairing is still the saved one (upstream's Service._routable)."""
    if _stop_requested or service._stop.is_set():
        return None
    from musegadget import config
    session = service._current
    if session is None or session._closed or session.registered_at is None or not config.pairing_is(service._owner):
        return None
    return session


def with_session(fn, timeout: float):
    """Run ``await fn(session)`` on the service loop with the live session, from any thread."""
    return with_service(lambda _service, session: fn(session), timeout)


def with_service(fn, timeout: float):
    """Like ``with_session``, but runs ``await fn(service, session)``."""
    deadline = time.monotonic() + timeout

    async def call(service, expected):
        session = _live(service)
        # A stop can overtake a queued call or arrive while the pairing is being checked.
        with _guard:
            if (session is None or session is not expected or session is not service._current
                    or _stop_requested or service is not _service or service._stop.is_set()):
                raise ConnectionError("Not connected to Muse")
            if time.monotonic() >= deadline:
                raise TimeoutError("Request expired before it could start")
        return await fn(service, session)

    # Enqueue under the same lock as teardown, but never wait for the loop while holding it.
    with _guard:
        if _stop_requested or _loop is None or _service is None:
            raise ConnectionError("Not connected to Muse")
        job = call(_service, _service._current)
        try:
            future = asyncio.run_coroutine_threadsafe(job, _loop)
        except RuntimeError:
            job.close()
            raise ConnectionError("Not connected to Muse") from None
    try:
        return future.result(max(0.0, deadline - time.monotonic()))
    except concurrent.futures.TimeoutError:
        future.cancel()
        raise TimeoutError("The Muse did not answer in time") from None



def _bind_session(session, runtime):
    """Pin each remote command, including every step of a batch, to one live connection."""
    from java.util.concurrent.atomic import AtomicBoolean
    from androidtv.commands import COMMAND_LIMIT_MS
    alive = AtomicBoolean(True)

    def closed():
        # Immediate, even when Android's main thread is still dispatching a previous tap.
        alive.set(False)
        if session.registered_at is not None:
            runtime.native.linkClosed()

    session.command_limit_ms = COMMAND_LIMIT_MS
    session.on_closed = closed
    session._run_command = lambda name, params, ms: runtime.run(name, params, ms, link=alive)


class _AndroidLifecycle:
    """Stop connecting promptly, without interrupting an SDK token rotation or an established link's cleanup."""
    _connection = None

    async def _maybe_refresh(self, pairing, force=False):
        if _stop_requested or self._stop.is_set():
            return None
        # A running refresh must save any replacement token before the next start.
        updated = await super()._maybe_refresh(pairing, force)
        return None if _stop_requested or self._stop.is_set() else updated

    def stop(self):
        super().stop()
        if self._connection is not None:
            session, task = self._connection
            if session.registered_at is None and not session._closed:
                self._connection = None  # Repeated stops must not cancel the cleanup too.
                task.cancel()

    async def serve(self, session, vm, stop):
        from musegadget.link_client import Outcome

        # The SDK's session waits on stop only after opening the control stream.
        # Keep cancellation scoped to this child and await its finally block.
        task = asyncio.create_task(self._connect(session, vm, stop))
        self._connection = session, task
        try:
            return await task
        except asyncio.CancelledError:
            if not self._stop.is_set():
                raise
            return Outcome.STOPPED
        finally:
            self._connection = None

    async def _connect(self, session, vm, stop):
        from musegadget.link_client import Outcome
        if _stop_requested or self._stop.is_set() or stop.is_set():
            return Outcome.STOPPED
        _bind_session(session, self.executor)
        return await super().serve(session, vm, stop)


def main(files_dir, cache_dir, display_name, native, proxy="", no_proxy=""):
    if _stop_requested:
        return
    from androidtv.env import configure
    configure(files_dir, cache_dir, proxy, no_proxy)
    from musegadget import config, identity
    from musegadget.service import Service
    from androidtv.commands import Runtime, GUIDE, MODEL_ID, MODEL_NAME
    class AndroidService(_AndroidLifecycle, Service):
        pass

    runtime = Runtime(native)
    service = AndroidService(identity=identity.load_or_create(), executor=runtime,
                      sdk_token=config.sdk_token(), display_name=display_name,
                      model_id=MODEL_ID, model_name=MODEL_NAME, guide=GUIDE)
    asyncio.run(_serve(service, runtime))


async def _serve(service, runtime):
    global _loop, _service, _runtime
    from androidtv.avatar import watch
    with _guard:
        if _stop_requested:
            service.stop()
            return
        _loop, _service, _runtime = asyncio.get_running_loop(), service, runtime
    avatar = asyncio.create_task(watch(service, runtime.native, _live))
    monitor = asyncio.create_task(_observe(service, runtime))
    try:
        await service.run()
    finally:
        with _guard:
            _runtime, _service, _loop = None, None, None
        monitor.cancel()
        avatar.cancel()
        await asyncio.gather(monitor, avatar, return_exceptions=True)


async def _observe(service, runtime):
    from musegadget import config
    previous = None
    while not service._stop.is_set():
        try:
            session = _live(service)
            if session is not None:
                state = "connected"
            elif not config.load_json(config.PAIRING_FILE):
                state = "unpaired"
            else:
                state = "reconnecting"
            if (state, session) != previous:
                runtime.native.updateState(state)
                previous = (state, session)
        except Exception:
            runtime.native.updateState("error")
            previous = None
        await asyncio.sleep(0.6)


def post(text, jpeg, allowed):
    """Used for reviewed messages, opt-in device events and opt-in Muse sharing."""
    from musegadget.link_client import acknowledgement

    async def send(session):
        image = bytes(jpeg) if jpeg is not None else None
        # Pairing lookup and loop scheduling may have outlived the Android confirmation.
        if not allowed.getAsBoolean():
            return False
        if image is not None:
            result = await session.send_image(image, "image/jpeg", message=text)
        else:
            result = await session.send_chat(text)
        acknowledgement(result)
        return True

    try:
        return with_session(send, 40)
    except Exception:
        return False

