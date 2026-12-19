"""Host-only checks. No emulator, ADB process or external packages required."""
import base64
import io
import json
from pathlib import Path
import subprocess
import sys
from threading import Event
import unittest
from unittest.mock import MagicMock, patch

if __package__:
    from . import android_use as pc
else:
    import android_use as pc
from androidtv.commands import Runtime


def call(tool, arguments=None):
    req = {"jsonrpc": "2.0", "id": 1, "method": "tools/call",
           "params": {"name": tool, "arguments": arguments or {}}}
    result = pc.dispatch(req, "unused", "host-only")["result"]
    return result["isError"], json.loads(result["content"][0]["text"])


def bundle(answer):
    encoded = base64.urlsafe_b64encode(json.dumps(answer).encode())
    return b"Result: Bundle[{result=" + encoded + b"}]\r\n"


def show(key):
    return json.dumps({"jsonrpc": "2.0", "id": key, "method": "tools/call",
                       "params": {"name": "screen_show", "arguments": {"text": str(key)}}})


GRANT = "11223344-5566-4788-99aa-bbccddeeff00"
NEW_GRANT = "99887766-5544-4321-baaa-0123456789ab"
ACCEPTED = {"ok": True, "payload": {}, "pc_grant": GRANT}


class ProtocolTest(unittest.TestCase):
    def test_stdio_recovers_from_bad_input_and_ignores_notifications(self):
        lines = [b"not json", b'{"jsonrpc":"2.0","method":"notifications/initialized"}',
                 b'{"jsonrpc":"2.0","method":"initialize","id":0,"params":{"protocolVersion":"2025-06-18"}}',
                 '{"jsonrpc":"2.0","method":"ping","id":"確認"}'.encode()]
        proc = subprocess.run([sys.executable, "-B", str(Path(pc.__file__)), "--adb", "unused", "--serial", "host-only"],
                              input=b"\n".join(lines) + b"\n", capture_output=True, timeout=5, check=True)
        error, init, pong = map(json.loads, proc.stdout.splitlines())
        self.assertEqual(error["error"]["code"], -32700)
        self.assertEqual(init["result"]["protocolVersion"], "2025-06-18")
        self.assertEqual(pong, {"jsonrpc": "2.0", "id": "確認", "result": {}})

    @patch.object(pc, "invoke")
    def test_invalid_or_missing_id_cannot_dispatch(self, invoke):
        req = {"jsonrpc": "2.0", "method": "tools/call", "params": {"name": "screen_clear"}}
        self.assertIsNone(pc.dispatch(req, "unused", "host-only"))
        for invalid in (None, True, {}, 2.5):
            error = pc.dispatch({**req, "id": invalid}, "unused", "host-only")["error"]
            self.assertEqual(error["code"], -32600)
        invoke.assert_not_called()

    @patch.object(pc, "invoke")
    def test_ping_while_adb_is_stalled_keeps_cancellation_live(self, invoke):
        started, release, pong = Event(), Event(), Event()
        replies = []

        def device(*args):
            started.set()
            self.assertTrue(release.wait(5))
            return {"ok": True, "payload": {}}

        def emit(reply):
            replies.append(reply)
            if reply["id"] == "ping":
                pong.set()

        def lines():
            try:
                yield show(1)
                self.assertTrue(started.wait(3))
                yield show(2)
                yield '{"jsonrpc":"2.0","method":"ping","id":"ping"}'
                self.assertTrue(pong.wait(1), "ping was stuck behind the Android call")
                yield '{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":2}}'
            finally:
                release.set()

        invoke.side_effect = device
        pc.serve(lines(), emit, "unused", "host-only")
        invoke.assert_called_once()
        self.assertEqual([r["id"] for r in replies], ["ping", 1])
        self.assertEqual(replies[0]["result"], {})

    @patch.object(pc.subprocess, "Popen")
    def test_cancellation_drops_only_the_queued_write(self, popen):
        running, release = Event(), Event()
        sent, replies = [], []

        def device(argv, **kwargs):
            req = json.loads(base64.urlsafe_b64decode(argv[-1]))
            sent.append((req["arguments"]["text"], req.get("pc_grant")))
            running.set()
            self.assertTrue(release.wait(3))
            return MagicMock(stdout=io.BytesIO(bundle(ACCEPTED)))

        def lines():
            yield show(1)
            self.assertTrue(running.wait(3))
            yield show(2)
            yield '{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":2}}'
            yield '{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":1}}'
            yield show(3)
            release.set()

        popen.side_effect = device
        pc.serve(lines(), replies.append, "unused", "host-only")
        self.assertEqual(sent, [("1", None), ("3", GRANT)])
        self.assertEqual([reply["id"] for reply in replies], [1, 3])

    @patch.object(pc.subprocess, "Popen")
    def test_expired_queue_entry_is_never_sent(self, popen):
        running, release = Event(), Event()
        clock, sent, replies = [100.0], [], []

        def device(argv, **kwargs):
            req = json.loads(base64.urlsafe_b64decode(argv[-1]))
            sent.append((req["arguments"]["text"], req.get("pc_grant")))
            running.set()
            self.assertTrue(release.wait(3))
            return MagicMock(stdout=io.BytesIO(bundle(ACCEPTED)))

        def lines():
            yield show(1)
            self.assertTrue(running.wait(3))
            yield show(2)
            clock[0] += pc._REPLY_TIMEOUT
            yield show(3)
            release.set()

        popen.side_effect = device
        with patch.object(pc, "monotonic", side_effect=lambda: clock[0]):
            pc.serve(lines(), replies.append, "unused", "host-only")
        self.assertEqual(sent, [("1", None), ("3", GRANT)])
        self.assertEqual([r["id"] for r in replies], [1, 2, 3])
        self.assertTrue(replies[1]["result"]["isError"])
        self.assertIn("not sent", replies[1]["result"]["content"][0]["text"])

    def queued_calls(self, first=ACCEPTED, second=ACCEPTED):
        running, release, drained = Event(), Event(), Event()
        sent, replies = [], []

        def device(argv, **kwargs):
            req = json.loads(base64.urlsafe_b64decode(argv[-1]))
            key = int(req["arguments"]["text"])
            sent.append((key, req.get("pc_grant")))
            running.set()
            self.assertTrue(release.wait(3))
            answer = {1: first, 2: second, 3: ACCEPTED, 4: {**ACCEPTED, "pc_grant": NEW_GRANT}}[key]
            return MagicMock(stdout=io.BytesIO(answer if isinstance(answer, bytes) else bundle(answer)))

        def lines():
            yield show(1)
            self.assertTrue(running.wait(3))
            yield show(2)
            yield show(3)
            release.set()
            # A ping may overtake device calls. tools/list still runs on the ordered worker.
            yield '{"jsonrpc":"2.0","method":"tools/list","id":"drained"}'
            self.assertTrue(drained.wait(3))
            yield show(4)

        def emit(reply):
            if reply["id"] == "drained":
                drained.set()
            else:
                replies.append(reply)

        with patch.object(pc.subprocess, "Popen", side_effect=device):
            pc.serve(lines(), emit, "unused", "host-only")
        self.assertEqual([r["id"] for r in replies], [1, 2, 3, 4])
        for private in ("pc_grant", GRANT, NEW_GRANT):
            self.assertNotIn(private, json.dumps(replies))
        self.assertFalse(replies[-1]["result"]["isError"])
        return sent, [r["result"] for r in replies]

    def test_overlapping_calls_use_the_same_grant_without_extra_probes(self):
        sent, results = self.queued_calls()
        self.assertEqual(sent, [(1, None), (2, GRANT), (3, GRANT), (4, None)])
        self.assertFalse(any(r["isError"] for r in results))

    def test_legacy_reply_completes_only_the_first_call(self):
        sent, results = self.queued_calls(first={"ok": True, "payload": {}})
        self.assertEqual(sent, [(1, None), (4, None)])
        self.assertEqual([r["isError"] for r in results], [False, True, True, False])

    def test_changed_or_uncertain_access_blocks_the_rest_of_the_queue(self):
        for second, failed in (({"ok": False, "error": "PC access changed"}, True),
                               (b"broken reply", True), ({**ACCEPTED, "pc_grant": NEW_GRANT}, True),
                               ({"ok": True, "payload": {}}, True), ({**ACCEPTED, "pc_grant": 1}, True),
                               ({**ACCEPTED, "payload": {"unconfirmed": True}}, False),
                               ({**ACCEPTED, "payload": {"then_click": "unconfirmed"}}, False)):
            with self.subTest(second=second):
                sent, results = self.queued_calls(second=second)
                self.assertEqual(sent, [(1, None), (2, GRANT), (4, None)])
                self.assertEqual(results[1]["isError"], failed)
                self.assertTrue(results[2]["isError"])
                self.assertIn("not sent", results[2]["content"][0]["text"])

    @patch.object(pc, "invoke", return_value={"ok": True, "payload": {}})
    def test_closed_output_stops_following_writes(self, invoke):
        lines = [json.dumps({"jsonrpc": "2.0", "id": i, "method": "tools/call", "params": {"name": "screen_clear"}})
                 for i in (1, 2)]
        with self.assertRaises(BrokenPipeError):
            pc.serve(lines, MagicMock(side_effect=BrokenPipeError), "unused", "host-only")
        invoke.assert_called_once()

    @patch.object(pc, "invoke")
    def test_broken_ping_output_cancels_queued_writes(self, invoke):
        started, release = Event(), Event()

        def device(*args):
            started.set()
            self.assertTrue(release.wait(5))
            return {"ok": True, "payload": {}}

        def lines():
            try:
                yield show(1)
                self.assertTrue(started.wait(3))
                yield show(2)
                yield '{"jsonrpc":"2.0","method":"ping","id":"ping"}'
            finally:
                release.set()

        invoke.side_effect = device
        emit = MagicMock(side_effect=BrokenPipeError)
        with self.assertRaises(BrokenPipeError):
            pc.serve(lines(), emit, "unused", "host-only")
        invoke.assert_called_once()
        emit.assert_called_once_with({"jsonrpc": "2.0", "id": "ping", "result": {}})

    def test_catalog_keeps_pc_review_and_sdk_semantics_separate(self):
        reply = pc.dispatch({"jsonrpc": "2.0", "method": "tools/list", "id": "list"}, "unused", "host-only")
        tools = {t["name"]: t for t in reply["result"]["tools"]}
        self.assertEqual(set(tools), set(pc.TOOLS))
        for name in ("camera", "location"):
            self.assertIn("always require review", tools[name + "_request"]["description"])
            self.assertIn("Automatic", pc.SPECS[name + ".request"]["description"])
        self.assertEqual(tools["media_volume"]["inputSchema"]["properties"]["percent"]["maximum"], 75)
        self.assertEqual(tools["screen_brightness"]["inputSchema"]["properties"]["percent"]["minimum"], 10)
        self.assertEqual(tools["note_create"]["inputSchema"]["properties"]["text"]["maxLength"], 4000)

    @patch.object(pc.subprocess, "Popen")
    def test_invalid_arguments_rejected_before_dispatch(self, popen):
        native = MagicMock()
        runtime = Runtime(native)
        for tool, args in (("note_create", {"name": "../x.txt", "text": "test"}),
                           ("note_create", {"name": "x.txt", "text": "x" * 4001}),
                           ("speech_say", {"text": "\ud800"}), ("media_volume", {"percent": True}),
                           ("screen_brightness", {"percent": 9}), ("media_volume", {"percent": 76}),
                           ("ui_click", {"package": "pkg", "label": "A", "id": 1}),
                           ("ui_batch", {"package": "pkg", "keys": ["1"], "wait_ms": 2001})):
            self.assertTrue(call(tool, args)[0], tool)
            self.assertFalse(runtime.run(pc.TOOLS[tool], args)["ok"], tool)
        native.execute.assert_not_called()
        self.assertTrue(call("note_create", {"name": "x.txt", "text": "a" + "\x01" * 3999})[0])
        with self.assertRaises(ValueError):
            pc.invoke("unused", "", "screen.clear", {})
        popen.assert_not_called()

    @patch.object(pc.subprocess, "Popen")
    def test_long_unicode_note_is_one_encoded_argument(self, popen):
        args = {"name": "𠮷" * 52 + ".txt", "text": "😀" * 4000}
        popen.return_value.stdout = io.BytesIO(bundle({"ok": True, "payload": {"created": args["name"]}}))
        failed, result = call("note_create", args)
        self.assertFalse(failed)
        self.assertEqual(result["payload"]["created"], args["name"])
        popen.assert_called_once()
        argv = popen.call_args.args[0]
        self.assertEqual(argv[1:6], ["-s", "host-only", "shell", "content", "call"])
        self.assertLessEqual(len(argv[-1]), 32000)
        self.assertEqual(json.loads(base64.urlsafe_b64decode(argv[-1]))["arguments"], args)

    @patch.object(pc.subprocess, "Popen")
    def test_missing_or_damaged_reply_is_never_success_or_replayed(self, popen):
        success = bundle({"ok": True, "payload": {}})
        for raw in (b"", b"Result: Bundle[{result=bad}]\n", bundle({"ok": True}),
                    success[:-3], success.rstrip() + b"trailing junk\n", b"Result: broken\n" + success,
                    b"." * (1024 * 1024) + b"\n" + success,
                    bundle({"ok": True, "payload": None}), bundle({"ok": False})):
            popen.return_value = MagicMock(stdout=io.BytesIO(raw))
            failed, result = call("screen_clear")
            self.assertTrue(failed)
            self.assertIn("Inspect state", result["error"])
            popen.assert_called_once()
            popen.reset_mock()
        denied = {"ok": False, "error": "Enable PC access on the Android device"}
        popen.return_value = MagicMock(stdout=io.BytesIO(bundle(denied)))
        self.assertEqual(call("screen_clear"), (True, denied))

    def test_split_reply_can_span_diagnostics_and_multiple_reads(self):
        class Fragmented(io.BytesIO):
            def read1(self, size):
                return super().read1(min(13, size))

        answer = {"ok": True, "payload": {"text": "日本語と🌕" * 1000}}
        stream = Fragmented(b"diagnostic\r\nother\n" + bundle(answer).rstrip())
        self.assertEqual(pc._device_answer(stream), answer)


class CleanupTest(unittest.TestCase):
    def child(self, output):
        code = f"import sys,time;sys.stdout.buffer.write({output!r});sys.stdout.flush();time.sleep(10)"
        proc = subprocess.Popen([sys.executable, "-B", "-c", code], stdout=subprocess.PIPE,
                                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        self.addCleanup(proc.wait, timeout=3)
        self.addCleanup(proc.kill)
        return proc

    def test_silent_command_is_killed_and_never_resent(self):
        proc = self.child(b"")
        with patch.object(pc.subprocess, "Popen", return_value=proc) as start, patch.object(pc, "_REPLY_TIMEOUT", .1):
            failed, result = call("screen_clear")
            self.assertTrue(failed)
            self.assertIn("Unconfirmed", result["error"])
            start.assert_called_once()
            proc.wait(timeout=1)

    def test_valid_reply_releases_reader_despite_lingering_process(self):
        answer = {"ok": True, "payload": {"cleared": True}}
        proc = self.child(b"diagnostic\r\n" + bundle(answer))
        with patch.object(pc.subprocess, "Popen", return_value=proc) as start:
            self.assertEqual(call("screen_clear"), (False, answer))
            start.assert_called_once()
            proc.wait(timeout=1)

    def test_complete_bundle_without_line_ending_does_not_wait_for_eof(self):
        answer = {"ok": True, "payload": {"cleared": True}}
        proc = self.child(bundle(answer).rstrip())
        with patch.object(pc.subprocess, "Popen", return_value=proc) as start, patch.object(pc, "_REPLY_TIMEOUT", 2):
            self.assertEqual(call("screen_clear"), (False, answer))
            start.assert_called_once()
            proc.wait(timeout=1)


if __name__ == "__main__":
    unittest.main()
