"""Run the stdio MCP against the foreground, disposable Gadget Fixture only."""
import asyncio
import json
import runpy
from pathlib import Path
import subprocess
import sys
import time

root = Path(__file__).resolve().parents[1]
if sys.argv[1:2] != ["emulator-5580"] or sys.argv[2:] not in ([], ["base"], ["fast"], ["batch"]):
    raise SystemExit("Use the isolated emulator-5580, optionally followed by base, fast or batch")
client = subprocess.Popen([sys.executable, "-B", str(root / "pc/android_use.py"), "--serial", sys.argv[1]],
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE, encoding="utf-8")
seq = 0


def request(method, **fields):
    global seq
    seq += 1
    req = {"jsonrpc": "2.0", "id": seq, "method": method, "params": fields}
    client.stdin.write(json.dumps(req) + "\n")
    client.stdin.flush()
    reply = json.loads(client.stdout.readline())
    assert reply["id"] == seq
    return reply["result"]


def tool(name, fail=False, **args):
    result = request("tools/call", name=name, arguments=args)
    value = json.loads(result["content"][0]["text"])
    if fail:
        assert result["isError"], name
        print(name, value["error"])
        return value["error"]
    assert value["ok"], value
    return value["payload"]


def read():
    s = tool("ui_read")
    assert s["package"] == "io.github.yamichi77.musedroid.fixture"
    return s


def until(predicate):
    for _ in range(10):
        time.sleep(.35)
        state = read()
        if predicate(state["nodes"]):
            return state
    raise AssertionError("No expected change")


def pick(state, action, text=None):
    found = [n for n in state["nodes"] if action in n["actions"] and (text is None or n.get("text", "") == text)]
    assert len(found) == 1
    return {"frame": state["frame"], "id": found[0]["id"]}


def run():
    assert request("initialize", protocolVersion="2025-06-18")["protocolVersion"] == "2025-06-18"
    print("tools", len(request("tools/list")["tools"]))
    assert tool("device_status")["ui_write"]
    if len(sys.argv) == 3:
        assets = root / "app/src/androidTest/assets"
        if sys.argv[2] == "batch":
            measure = runpy.run_path(str(assets / "keypad.py"))["keypad_measure"]
        else:
            measure = runpy.run_path(str(assets / "ui_speed.py"))["measure"]

        async def invoke(name, args):
            result = request("tools/call", name=name.replace(".", "_"), arguments=args)
            payload = result["content"][0]["text"]
            value = json.loads(payload)
            assert value["ok"], value.get("error")
            return value["payload"], len(payload.encode())

        print("speed_result=" + json.dumps(asyncio.run(measure(invoke, sys.argv[2], 12))))
        return
    s = read()
    msg = "Museの動作確認"
    tool("ui_type", **pick(s, "type"), text=msg)
    assert "stale" in tool("ui_click", True, **pick(s, "click", "反映"))
    s = until(lambda nodes: any(n.get("text", "") == msg for n in nodes))
    tool("ui_click", **pick(s,"click","反映"))
    s = until(lambda nodes: any(n.get("text", "") == "入力結果 " + msg for n in nodes))
    print("read/type/click observed")
    tool("ui_scroll", **pick(s,"scroll"), direction="forward")
    s = until(lambda nodes: all(n.get("text", "") != "反映" for n in nodes))
    print("scrolled", [n.get("text", "") for n in s["nodes"]][:3])
    time.sleep(.5)
    tool("ui_scroll", **pick(read(),"scroll"), direction="backward")
    s = until(lambda nodes: any(n.get("text", "") == "保護画面" for n in nodes))
    time.sleep(.5)
    tool("ui_click", **pick(read(),"click","保護画面"))
    time.sleep(.8)
    protected = read()
    assert not any("type" in n["actions"] for n in protected["nodes"])
    assert any(n.get("text", "") == "機密情報テスト" for n in protected["nodes"])
    assert any(a["package"] == protected["package"] for a in tool("apps_list")["apps"])
    print("PASS")


try:
    run()
finally:
    client.stdin.close()
    client.wait(timeout=3)
