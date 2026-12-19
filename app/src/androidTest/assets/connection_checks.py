"""Offline stream and service lifecycle fixtures for Android."""
import asyncio
from contextlib import asynccontextmanager
import json
from types import SimpleNamespace

from androidtv.avatar import IDENTITY, sync, watch


def check_avatar_delivery():
    original = IDENTITY + "/avatar?file=still"
    webp = original + "&size=512&format=webp"
    metadata = {"result": {"updated_ms": 7, "avatar": {
        "image": {"dark": original}, "still_renditions": {"sizes": [512], "formats": ["webp"]}}}}

    class Stream:
        def __init__(self, status, body):
            self.status = status
            self.body = body

        async def __aiter__(self):
            yield self.body

    class Session:
        def __init__(self, status):
            self.status = status
            self.reads = []

        @asynccontextmanager
        async def stream_http(self, method, path, **kwargs):
            assert method == "GET" and kwargs["service"] == "gadget"
            self.reads.append(path)
            if path == IDENTITY:
                yield Stream(200, json.dumps(metadata).encode())
            elif path == webp:
                yield Stream(self.status, b"unreadable")
            else:
                assert path == original
                yield Stream(200, b"portrait")

    class Native:
        revision = ""
        saved = 0

        def acceptAvatar(self, blob, rev):
            if blob != b"portrait":
                return False
            self.saved += 1
            self.revision = rev
            return True

        def avatarRevision(self):
            return self.revision

    async def probe():
        for status in (415, 406):
            session, native = Session(status), Native()
            assert await sync(session, native, lambda: True) == "current"
            assert session.reads == [IDENTITY, webp, original]
            assert await sync(session, native, lambda: True) == "current"
            assert session.reads[-1] == IDENTITY and native.saved == 1
            assert await sync(session, native, lambda: False) == "offline"
        session, native = Session(403), Native()
        assert await sync(session, native, lambda: True) == "image_403"
        assert session.reads == [IDENTITY, webp] and native.saved == 0
        session = Session(200)
        assert await sync(session, native, lambda: True) == "decode_error"
        assert session.reads == [IDENTITY, webp] and native.saved == 0
        session = Session(415)
        assert await sync(session, native, lambda: len(session.reads) < 2) == "offline"
        assert session.reads == [IDENTITY, webp] and native.saved == 0

        # Stop while a reply is pending. UI status must not stay "syncing".
        waiting = asyncio.Event()
        states = []
        service = SimpleNamespace(_stop=asyncio.Event())
        @asynccontextmanager
        async def hold(*args, **kwargs):
            waiting.set()
            await service._stop.wait()
            yield Stream(200, b"")
        session.stream_http = hold
        native.avatarStatus = states.append
        native.takeAvatarRefresh = lambda: False
        task = asyncio.create_task(watch(service, native, lambda _: session))
        await asyncio.wait_for(waiting.wait(), 2)
        task.cancel()
        await asyncio.gather(task, return_exceptions=True)
        assert states == ["syncing", "offline"], states

    asyncio.run(probe())


def check_pairing_write_lifetime():
    import threading
    from concurrent.futures import ThreadPoolExecutor
    from androidtv.pairing import _PairingWrites

    opened = threading.Event()
    writing = threading.Event()
    resume = threading.Event()
    writes = _PairingWrites(SimpleNamespace(is_open=opened.is_set))
    saved = []

    def commit(save):
        return save()

    def save():
        writing.set()
        assert resume.wait(3)
        saved.append("committed")
        return True

    assert not writes.commit(commit, save) and not writing.is_set()
    opened.set()
    with ThreadPoolExecutor(2) as pool:
        active = pool.submit(writes.commit, commit, save)
        try:
            assert writing.wait(3)
            closing = pool.submit(writes.close)
            assert writes._closing.wait(3) and not closing.done()
        finally:
            resume.set()
        assert active.result(3)
        closing.result(3)
    # A late verification result cannot write even if the radio still looks open.
    assert not writes.commit(commit, save) and saved == ["committed"]


def check_connection_shutdown():
    """Exercise only a private copy of the adapter and synthetic SDK lifecycle boundaries."""
    import importlib.util
    from musegadget.link_client import Outcome

    spec = importlib.util.find_spec("androidtv.service")
    adapter = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(adapter)
    adapter._bind_session = lambda *_: None
    adapter._live = lambda _: None

    async def observe(service, runtime):
        await service._stop.wait()

    adapter._observe = observe

    class FakeSDK:
        def __init__(self, phase):
            self.phase = phase
            self.events = []
            self._stop = asyncio.Event()
            self.executor = None

        def stop(self):
            self._stop.set()

        async def _maybe_refresh(self, pairing, force=False):
            self.events.append("refresh")
            if self.phase == "refresh":
                adapter.stop()
                await asyncio.sleep(0)
            self.events.append("saved")
            return pairing

        async def run(self):
            if await self._maybe_refresh({"fake": True}) is None:
                return
            self.events.append("lookup")
            if self.phase == "lookup":
                adapter.stop()
            link = SimpleNamespace(registered_at=None, _closed=False)
            assert await self.serve(link, {}, self._stop) is Outcome.STOPPED

        async def serve(self, session, vm, stop):
            self.events.append("opening")
            if self.phase == "registered":
                session.registered_at = 1
            adapter.stop()
            try:
                if self.phase == "opening":
                    await asyncio.Event().wait()  # The SDK is not listening for stop yet.
                await stop.wait()
                self.events.append("graceful")
                return Outcome.STOPPED
            finally:
                adapter.stop()  # A second stop must not interrupt the first cleanup.
                await asyncio.sleep(0)
                self.events.append("closed")

    class Service(adapter._AndroidLifecycle, FakeSDK):
        pass

    async def probe():
        before = asyncio.all_tasks()
        for phase, expected in (
            ("early", []),
            ("refresh", ["refresh", "saved"]),
            ("lookup", ["refresh", "saved", "lookup"]),
            ("opening", ["refresh", "saved", "lookup", "opening", "closed"]),
            ("registered", ["refresh", "saved", "lookup", "opening", "graceful", "closed"]),
        ):
            adapter.prepare_start()
            if phase == "early":
                adapter.stop()
            service = Service(phase)
            await asyncio.wait_for(adapter._serve(service, SimpleNamespace(native=None)), 3)
            assert service.events == expected, (phase, service.events)
            assert service._stop.is_set() and service._connection is None
            assert adapter._service is adapter._runtime is adapter._loop is None
            assert asyncio.all_tasks() == before

    asyncio.run(probe())
