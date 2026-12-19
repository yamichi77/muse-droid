"""Exercise call cancellation without the app's real service, network or microphone."""
import importlib.util
import json
import threading
from types import SimpleNamespace


def check_setup(voice):
    voice.config = SimpleNamespace(
        PAIRING_FILE="unused",
        load_json=lambda _: {"access_token": "offline"},
        pairing_owner=lambda _: "fixture",
        pairing_is=lambda owner: owner == "fixture",
    )
    voice.identity = SimpleNamespace(load_or_create=lambda: SimpleNamespace(paired_node_id=lambda _: "fixture"))
    voice.api_root = lambda _: ""

    def disconnected(*_):
        raise ConnectionError

    for phase in ("registration", "lookup"):
        started, release, finished = threading.Event(), threading.Event(), threading.Event()
        results = []

        def blocked(*_):
            started.set()
            release.wait(10)
            finished.set()

        def lookup(*_):
            assert phase == "lookup"
            blocked()
            return [], 503

        voice.service = SimpleNamespace(with_session=blocked if phase == "registration" else lambda *_: None)
        voice.fetch_vms_with_status = lookup

        def run():
            results.append(json.loads(voice.start(object(), None, "{}")))

        worker = threading.Thread(target=run)
        worker.start()
        try:
            assert started.wait(3)
            assert voice.active() and voice.hang_up()
            worker.join(2)
            assert not voice.active() and not worker.is_alive() and not finished.is_set()
            assert results == [{"ok": True, "reason": "hung_up"}]
            # Redial can check registration while the cancelled operation winds down.
            voice.service = SimpleNamespace(with_session=disconnected)
            run()
            assert results[-1] == {"ok": False, "error": voice.NOT_CONNECTED}
        finally:
            release.set()
            worker.join(3)
        assert finished.wait(3) and not voice.active()


def run_checks():
    spec = importlib.util.find_spec("androidtv.voice")
    voice = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(voice)
    try:
        check_setup(voice)
    finally:
        voice._setup.shutdown(wait=True, cancel_futures=True)
