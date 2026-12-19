# Adapted from Muse Gadget Everywhere test assets. See NOTICE.
"""Run by RuntimeDeviceTest inside the app's packaged Python, not on the host.

The Android wheels of cryptography are linked to whichever OpenSSL Chaquopy
ships, and Chaquopy loads CA certificates its own way, so host tests cannot
show that pairing, Noise and the SDK's startup checks work here.
"""
import base64
import hashlib
import json
import ssl

# Same fingerprint as scripts/check_apk.py; here it checks what Python loads.
EMSIGN_ECC_G3 = "86a1ecba089c4a8d3bbe2734c612ba341d813e043cf9e8a862cd5c57a36bbe6b"


def unb64(text):
    return base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))


def check_pairing(vectors_json):
    """Upstream's known-answer vector through the real setup session."""
    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    from musegadget.pairing import PairingSession

    vector = next(v for v in json.loads(vectors_json)["vectors"] if v["name"] == "community_app_v5")
    key = ec.derive_private_key(int(vector["device_private_scalar_hex"], 16), ec.SECP256R1())
    point = key.public_key().public_bytes(
        serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint)
    assert point == unb64(vector["device_pub"]), "P-256 public key"
    session = PairingSession(
        node_id=vector["node_id"], device_id=vector["device_id"], mac=vector["mac"],
        firmware_version=vector["firmware_version"], sdk_token=None,
        generate_key=lambda: key, random_bytes=lambda size: unb64(vector["device_nonce"]),
    )
    session.handle_hello({
        "action": "pairing_client_hello", "version": 5, "pairing_auth": "none",
        "pairing_policy": "confirm_app", "mobile_pub": vector["mobile_pub"],
        "mobile_nonce": vector["mobile_nonce"],
    })
    command = json.loads(session.decrypt({
        "action": "pairing_encrypted", "session_id": vector["session_id"], "counter": "0",
        "ciphertext": vector["client_finished_ciphertext"], "tag": vector["client_finished_tag"],
    }))
    generation = session.handle_client_finished(command)
    assert generation, "pairing confirmation"
    # Open the device's reply as the phone would, with the vector's own key.
    reply = session.encrypt_status("pairing_confirmed", generation)
    counter = int(reply["counter"])
    plain = AESGCM(bytes.fromhex(vector["mobile_rx_key_hex"])).decrypt(
        bytes([1, 0, 0, 0]) + counter.to_bytes(8, "big"),
        unb64(reply["ciphertext"]) + unb64(reply["tag"]),
        f"hatch-link ble setup v1|{vector['session_id']}|d2m|{counter}".encode(),
    )
    assert b"pairing_confirmed" in plain, "encrypted setup reply"


def check_noise():
    """A full Noise XX handshake, then traffic both ways and a tampered record."""
    from musegadget.noise.noise_xx import NoiseXXInitiator, NoiseXXResponder

    device, server = NoiseXXInitiator(), NoiseXXResponder()
    device.initialize()
    server.initialize()
    device.read_message2(server.read_message1_and_write_message2(device.write_message1()))
    server.read_message3(device.write_message3())
    assert device.handshake_hash() == server.handshake_hash(), "handshake hash"
    device_send, device_recv = device.split()
    server_send, server_recv = server.split()
    for size in (0, 1, 60000):
        data = bytes(size)
        assert server_recv.decrypt_with_ad(b"", device_send.encrypt_with_ad(b"", data)) == data
        assert device_recv.decrypt_with_ad(b"", server_send.encrypt_with_ad(b"", data)) == data
    sealed = bytearray(device_send.encrypt_with_ad(b"", b"command"))
    sealed[0] ^= 1
    try:
        server_recv.decrypt_with_ad(b"", bytes(sealed))
    except Exception:
        return
    raise AssertionError("a tampered Noise record was accepted")


def check_trust_store():
    """The roots Python actually loads, including after an in-place update."""
    roots = ssl.create_default_context().get_ca_certs(binary_form=True)
    assert len(roots) > 50, f"only {len(roots)} roots loaded"
    assert EMSIGN_ECC_G3 not in {hashlib.sha256(root).hexdigest() for root in roots}, \
        "Python still trusts emSign ECC Root CA - G3"



def check_stopping_service():
    """Use a private copy of the packaged adapter so no live connection can be touched."""
    import asyncio
    import importlib.util
    from types import SimpleNamespace

    spec = importlib.util.find_spec("androidtv.service")
    adapter = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(adapter)
    called = []

    async def record(session):
        called.append(session)
        return "ok"

    async def probe():
        stop = asyncio.Event()
        session = object()
        adapter._service = SimpleNamespace(_stop=stop, stop=stop.set, _current=session)
        adapter._loop = asyncio.get_running_loop()
        adapter._live = lambda service: service._current
        assert await asyncio.to_thread(adapter.with_session, record, 3) == "ok"

        clock = [0.0]
        adapter.time = SimpleNamespace(monotonic=lambda: clock[0])

        def expire_during_lookup(service):
            clock[0] += 5.0
            return service._current

        def reconnect_during_lookup(service):
            service._current = object()
            return service._current

        def stop_during_lookup(service):
            adapter.stop()
            return service._current

        for lookup in (expire_during_lookup, reconnect_during_lookup, stop_during_lookup, lambda service: service._current):
            adapter._live = lookup
            try:
                await asyncio.to_thread(adapter.with_session, record, 3)
            except (ConnectionError, TimeoutError):
                pass
            else:
                raise AssertionError("service accepted a stale call")
        assert called == [session]

    asyncio.run(probe())


def check_commands():
    """Loop one synthetic invocation through the original SDK and the live Android bridge."""
    import asyncio
    from androidtv import service, voice, pairing
    from androidtv.commands import SPECS
    from musegadget.link_client import LinkSession, encode_message, MAX_CONTROL_MESSAGE_BYTES
    from uuid import uuid4

    runtime = service._service
    desc = runtime.describe()
    params = desc.register_params()
    assert params["device_family"] == "gadget" and params["model_id"] == "android-use"
    assert set(params["commands_v2"]) == set(SPECS) | {"device.guide"}
    assert len(encode_message(desc.register_message("sample"))) < MAX_CONTROL_MESSAGE_BYTES

    async def local():
        sess = LinkSession(noise_host="invalid.invalid", vm_id="local", vm_auth_token="",
                           device=desc, run_command=runtime.run_command)
        service._bind_session(sess, runtime.executor)
        replies = []
        async def respond(message):
            replies.append(message)
        sess.send = respond
        async def invoke(name, args=None, success=True):
            key = str(uuid4())
            await sess._invoke({"id": key, "method": "link.invoke", "command": name, "params": args or {}})
            result = replies.pop()
            assert result["id"] == key and result["method"] == "link.result"
            assert result["ok"] == success, (name, result)
            return result.get("payload")
        guide = (await invoke("device.guide"))["guide"]
        assert "Android Use" in guide and "ui.batch" in guide and len(guide.encode()) <= 4096
        assert params["commands_v2"]["ui.batch"]["required"]["keys"]["type"] == "array"
        assert (await invoke("device.status"))["connection"] == "unpaired"
        assert (await invoke("sensors.read"))["battery"]["percent"] >= 0
        await invoke("screen.show", {"text": "日本語のテスト"})
        for _ in range(25):
            if (await invoke("screen.status"))["rendered"]:
                break
            await asyncio.sleep(.1)
        else:
            raise AssertionError("card was not rendered")
        await invoke("screen.clear")
        assert not (await invoke("screen.status"))["rendered"]
        name = "test-" + str(uuid4()) + ".txt"
        await invoke("note.create", {"name": name, "text": "記録"})
        assert (await invoke("note.read", {"name": name}))["text"] == "記録"
        await invoke("note.create", {"name": name, "text": "上書き"}, False)
        await invoke("note.read", {"name": "../sdk_token"}, False)
        await invoke("system.run", {"command": "id"}, False)
        await invoke("file.read", {"path": "../pairing.json"}, False)
        await invoke("screen.show", {"text": "x", "extra": 1}, False)
        await invoke("apps.open", {"package": "com.android.settings"}, False)
        await invoke("ui.read", {}, False)
        await invoke("ui.batch", {"package":"io.github.yamichi77.musedroid.fixture", "keys":["1"]}, False)
        await invoke("media.volume", {"percent": True}, False)
        await invoke("speech.say", {"text": "hello"}, False)
        assert (await invoke("camera.request"))["state"] == "waiting_for_owner"
        await invoke("location.request", {}, False)
        # Hold the only slot until the timeout is spent. No stale work may reach Android.
        sess._invokes = asyncio.Semaphore(0)
        expired = asyncio.create_task(sess._invoke({"id": "late", "command": "screen.clear", "timeout_ms": 100}))
        await asyncio.sleep(.15)
        sess._invokes.release()
        await expired
        assert replies.pop()["error"] == "command expired before execution"

        # Disconnect while ownership verification is already running in a shielded worker.
        import threading
        checking, resume = threading.Event(), threading.Event()
        def guard():
            checking.set()
            return resume.wait(5)
        sess._owner_guard = guard
        pending = asyncio.create_task(sess._invoke({"id": "old", "command": "screen.clear"}))
        try:
            assert await asyncio.to_thread(checking.wait, 3)
            run = sess._run_command
            sess._mark_closed()
            pending.cancel()
        finally:
            resume.set()
        await asyncio.gather(pending, return_exceptions=True)
        await asyncio.wait_for(sess._invokes.acquire(), 3)
        assert not replies
        # A command already past the SDK queue still carries its invalidated Android flag.
        old = await asyncio.to_thread(run, "screen.clear", {}, 2000)
        assert not old["ok"] and "inactive" in old["error"]
    asyncio.run(local())


def check_avatar(native, jpeg):
    import asyncio
    import json
    from contextlib import asynccontextmanager
    from androidtv.avatar import sync, target, IDENTITY
    url = IDENTITY + "/avatar?file=still"
    data = {"result": {"updated_ms": 1, "avatar": {"image": {"dark": url},
        "still_renditions": {"sizes": [256, 512, 1024], "formats": ["webp"]}}}}
    assert target(data)[0] == url + "&size=512&format=webp"
    for bad in ("https://invalid.example/avatar", "/api/gadget/other", url+"\r\n"):
        assert target({"result":{"avatar":{"image":{"dark":bad}}}}) is None
    class Reply:
        def __init__(self, body):
            self.body = body
            self.status = 200
        async def __aiter__(self):
            yield self.body[:12]
            yield self.body[12:]
    class Session:
        reads = 0
        photo = bytes(jpeg)
        @asynccontextmanager
        async def stream_http(self, method, path, **kwargs):
            assert method == "GET" and kwargs["service"] == "gadget"
            if path == IDENTITY:
                yield Reply(json.dumps(data).encode())
            else:
                assert path == target(data)[0]
                self.reads += 1
                yield Reply(self.photo)
    async def probe():
        session = Session()
        for _ in range(2):
            assert await sync(session, native, lambda: True) == "current"
        assert session.reads == 1
        data["result"]["updated_ms"] += 1
        session.photo = b"invalid"
        assert await sync(session, native, lambda: True) == "decode_error"
        assert await sync(session, native, lambda: False) == "offline"
    asyncio.run(probe())
