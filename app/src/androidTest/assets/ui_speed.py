"""Measure local SDK dispatch through Android accessibility. No Muse account or network."""
import asyncio
import json
import time
import statistics

PKG = "io.github.yamichi77.musedroid.fixture"


def pick(screen, action, label=None):
    assert screen["package"] == PKG
    matches = [node["id"] for node in screen["nodes"] if action in node.get("actions", [])
               and (label is None or node.get("text") == label)]
    assert len(matches) == 1, (action, label, matches)
    return matches[0]


def seen(screen, expected):
    return any(n.get("text") == expected for n in screen["nodes"])


async def measure(invoke, mode, loops):
    fast = mode == "fast"
    report = {}
    calls = size = 0

    async def call(command, **params):
        nonlocal calls, size
        result, length = await invoke(command, params)
        calls += 1
        size += length
        return result

    async def read():
        screen = await call("ui.read", **({"detail":"compact"} if fast else {}))
        assert screen["package"] == PKG
        return screen

    async def verify(result, expected):
        state = result.get("after", {}).get("data")
        for _ in range(12):
            if state is not None and seen(state, expected):
                return state
            state = await read()
        raise AssertionError(("effect missing", expected, result.get("then_click"),
                              result.get("after", {}).get("status"), result.get("after", {}).get("reason")))

    screen = await read()
    # Warm up with the same input, button and read path used below.
    for task in ("counter", "form"):
        durations, counts, lengths = [], [], []
        for i in range(loops+2):
            calls = size = 0
            t = time.perf_counter()
            if task == "counter":
                result = await call("ui.click", frame=screen["frame"], id=pick(screen,"click","+1"))
                screen = await verify(result,"回数 " + str(i+1))
            else:
                msg = "検証" + str(i+1)
                params = dict(frame=screen["frame"], id=pick(screen,"type"), text=msg)
                if fast:
                    params["then_click"] = pick(screen,"click","反映")
                result = await call("ui.type", **params)
                if not fast:
                    screen = await verify(result,msg)
                    result = await call("ui.click",frame=screen["frame"],id=pick(screen,"click","反映"))
                screen = await verify(result,"入力結果 " + msg)
            elapsed = (time.perf_counter()-t)*1000
            if i>=2:
                counts.append(calls)
                lengths.append(size)
                durations.append(round(elapsed,2))
        report[task] = dict(calls=sum(counts), response_bytes=sum(lengths), samples_ms=durations,
                            median_ms=round(statistics.median(durations),2), total_ms=round(sum(durations),2))
    return report


async def checks(invoke):
    async def call(name, ok=True, **params):
        return (await invoke(name, params, ok))[0]

    def readback(out):
        assert out["state"]=="dispatched" and out["after"]["ok"], out.get("after",{}).get("reason")
        screen = out["after"]["data"]
        assert screen["package"] == PKG
        return screen

    def target(screen, action, text=None):
        return {"frame":screen["frame"],"id":pick(screen,action,text)}

    s = await call("ui.read",detail="state")
    assert all("bounds" in item for item in s["nodes"])
    await call("ui.read",False,detail="bad")
    await call("ui.click",False,**target(s,"click","+1"),after="invalid")
    await call("ui.type",False,**target(s,"type"),text="bad",then_click=5000)
    s = await call("ui.read")
    assert not seen(s,"bad") and all(n.keys() <= {"id","actions","text","label"} for n in s["nodes"])
    previous = target(s,"click","+1")
    out = await call("ui.click",**previous,after="state")
    s = readback(out)
    assert seen(s,"回数 1") and all("bounds" in n for n in s["nodes"])
    await call("ui.click",False,**previous)
    s = await call("ui.read")
    assert seen(s,"回数 1")
    out = await call("ui.click",**target(s,"click","遅延"))
    s = readback(out)
    assert seen(s,"遅延結果 2") and out["after"]["status"]=="changed"
    out = await call("ui.click",**target(s,"click","変更なし"))
    s = readback(out)
    assert out["after"]["status"]=="unchanged"
    out = await call("ui.type",**target(s,"type"),text="変更テスト",then_click=pick(s,"click","反映"))
    s = readback(out)
    assert out["then_click"]=="not_run" and seen(s,"別のボタン") and seen(s,"遅延結果 2")
    out = await call("ui.type",**target(s,"type"),text="通常",after="none")
    assert out["next"]=="ui.read" and "after" not in out
    s = await call("ui.read")
    out = await call("ui.type",**target(s,"type"),text="動作確認",then_click=pick(s,"click","反映"))
    s = readback(out)
    assert out["then_click"]=="dispatched" and seen(s,"入力結果 動作確認")
    out = await call("ui.type", **target(s, "type"), text="遅い入力", then_click=pick(s, "click", "反映"))
    s = readback(out)
    assert out["then_click"] == "dispatched" and seen(s, "入力結果 遅い入力"), out["then_click"]
    out = await call("ui.type", **target(s, "type"), text="期限ゼロ", then_click=pick(s, "click", "反映"), wait_ms=0)
    s = readback(out)
    assert out["then_click"] == "not_run" and seen(s, "入力結果 遅い入力")
    out = await call("ui.scroll",**target(s,"scroll"),direction="forward")
    s = readback(out)
    assert not seen(s,"反映") and out["after"]["status"]=="changed"
    s = readback(await call("ui.scroll",**target(s,"scroll"),direction="backward"))
    assert seen(s,"反映")
    s = readback(await call("ui.click",**target(s,"click","保護画面")))
    assert seen(s,"機密情報テスト") and not any("type" in n["actions"] for n in s["nodes"])
    await call("ui.batch",False,package=PKG,keys=["+1"])
    s = await call("ui.read")
    assert seen(s,"機密情報テスト")
    out = await call("ui.click",**target(s,"click","画面移動"))
    after = out["after"]
    assert out["state"]=="dispatched" and (after.get("data",{}).get("package") in (None, PKG))
    reported = (after.get("status"), after.get("reason"), len(after.get("data",{}).get("nodes",[])))
    await asyncio.sleep(.45)
    out = await call("apps.open",package=PKG)
    s = readback(out)
    assert s["nodes"] and out["after"]["status"]=="opened"
    # The launcher may resume the old task or start a fresh fixture.
    assert seen(s,"準備完了") or seen(s,"機密情報テスト")
    expected = "回数 1" if seen(s,"準備完了") else "回数 3"
    await asyncio.sleep(.18)
    s = readback(await call("ui.click",**target(s,"click","+1")))
    assert seen(s,expected)
    return {"checks":"passed","transition":reported}


def run(mode, loops):
    from androidtv import service
    from musegadget.link_client import LinkSession, encode_message
    from uuid import uuid4

    async def local():
        runtime = service._service
        sess = LinkSession(noise_host="invalid.invalid", vm_id="local", vm_auth_token="",
                           device=runtime.describe(), run_command=runtime.run_command)
        service._bind_session(sess, runtime.executor)
        replies = []
        async def respond(message):
            replies.append(message)
        sess.send = respond
        async def invoke(name, args, ok=True):
            key = str(uuid4())
            await sess._invoke({"id":key, "method":"link.invoke", "command":name, "params":args})
            result = replies.pop()
            assert result["id"]==key and result["ok"]==ok, (name,result.get("error"))
            return result.get("payload"), len(encode_message(result))
        if mode=="checks":
            return await checks(invoke)
        if mode=="batch_checks":
            return await keypad_checks(invoke)
        if mode in ("previous","batch"):
            return await keypad_measure(invoke,mode,loops)
        return await measure(invoke,mode,loops)
    return json.dumps(asyncio.run(local()), separators=(",",":"))
