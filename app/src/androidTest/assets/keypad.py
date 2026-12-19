"""Calculator scenarios for the local SDK and opt-in PC bridge on the isolated emulator."""
import asyncio
import statistics
import time

APP = "io.github.yamichi77.musedroid.fixture"
EXPR = "10×20+30="
VIEWS = dict(zip("0123×+=", ["digit_0", "digit_1", "digit_2", "digit_3", "op_mul", "op_add", "eq"]))


def display(screen, row=0):
    assert screen["package"] == APP
    return screen["nodes"][row].get("text", "")


def button(screen, label):
    assert screen["package"] == APP
    hits = [item["id"] for item in screen["nodes"] if "click" in item["actions"] and item.get("text") == label]
    assert len(hits) == 1, (label, hits)
    return dict(frame=screen["frame"], id=hits[0])


def merge(screen, data):
    if "nodes" in data:
        assert "changed" not in data and "base" not in data
        return data
    assert screen["frame"] == data["base"] and screen["package"] == data["package"]
    rows = screen["nodes"].copy()
    for item in data["changed"]:
        assert rows[item["id"]]["id"] == item["id"]
        rows[item["id"]] = item
    return dict(frame=data["frame"], package=data["package"], nodes=rows)


def outcome(screen, p):
    assert p["state"] == "dispatched" and p["after"]["ok"], (p.get("reason"), p.get("after", {}).get("reason"))
    return merge(screen, p["after"]["data"])


async def keypad_measure(invoke, mode, loops):
    s, _ = await invoke("ui.read", {"detail": "compact"})
    assert display(s) == "0"
    kinds = ["single"] if mode == "previous" else ["single", "batch", "delta"]
    results = {k: dict(samples_ms=[], calls=0, response_bytes=0) for k in kinds}
    for trial in range(loops + 2):
        offset = trial % len(kinds)
        for kind in kinds[offset:] + kinds[:offset]:
            if display(s) != "0":
                p, _ = await invoke("ui.click", button(s, "AC"))
                s = outcome(s, p)
            assert display(s) == "0"
            count = size = 0
            t = time.perf_counter()
            if kind == "single":
                for j, label in enumerate(EXPR):
                    p, length = await invoke("ui.click", button(s, label))
                    count += 1
                    size += length
                    s = outcome(s, p)
                    assert display(s) == EXPR[:j + 1]
            else:
                args = dict(package=APP, keys=list(EXPR))
                if kind == "delta":
                    args["since"] = s["frame"]
                p, size = await invoke("ui.batch", args)
                count = 1
                assert p["dispatched"] == p["observed"] == len(EXPR), p.get("reason")
                if kind == "delta":
                    assert "changed" in p["after"]["data"]
                s = outcome(s, p)
            assert display(s) == EXPR and display(s, 1) == "230"
            elapsed = (time.perf_counter() - t) * 1000
            if trial >= 2:
                results[kind]["samples_ms"].append(round(elapsed, 2))
                results[kind]["calls"] += count
                results[kind]["response_bytes"] += size
    for row in results.values():
        row["median_ms"] = round(statistics.median(row["samples_ms"]), 2)
    return results


async def keypad_checks(invoke):
    async def call(name, ok=True, **args):
        p, _ = await invoke(name, args, ok)
        return p

    async def tap(label, **args):
        return await call("ui.click", package=APP, label=label, **args)

    s = await call("ui.read", detail="state")
    assert s["nodes"][button(s, "1")["id"]]["view"] == APP + ":id/digit_1"
    for keys in [[], ["1"] * 13, [1], ["id:"], ["1", "not on screen"]]:
        await call("ui.batch", False, package=APP, keys=keys)
    await call("ui.batch", False, package=APP, keys=["1"], expect=["1", "2"])
    await call("ui.batch", False, package=APP, keys=["1"], after="none")
    await call("ui.batch", False, package="other.package", keys=["1"])
    await call("ui.click", False, package=APP, label="1", view="digit_1")
    await call("ui.click", False, package=APP, label="1", wait_ms=2001)
    await call("ui.click", False, package=APP, label="1", **button(s, "1"))
    s = await call("ui.read")
    assert display(s) == "0" and all(n.keys() <= {"id", "actions", "text", "label"} for n in s["nodes"])
    p = await call("ui.click", **button(s, "1"), after="delta")
    assert "changed" in p["after"]["data"]
    s = outcome(s, p)
    assert display(s) == "1"
    p = await call("ui.click", package=APP, view=APP + ":id/digit_0", since=s["frame"])
    s = outcome(s, p)
    assert display(s) == "10"
    data = await call("ui.read", since=s["frame"])
    assert data["changed"] == []
    s = merge(s, data)
    assert "nodes" in await call("ui.read", since="stale")
    await tap("AC")
    p = await tap("Banner")
    s = outcome(s, p)
    await asyncio.sleep(.24)
    await call("ui.click", False, **button(s, "1"))
    p = await call("ui.click", package=APP, view="digit_1")
    s = outcome(s, p)
    assert display(s) == "1" and display(s, 2) == "Loaded"
    await tap("AC")
    keys = ["id:" + VIEWS[c] for c in EXPR]
    expected = [EXPR[:i+1] for i in range(len(EXPR))]
    p = await call("ui.batch", package=APP, keys=keys, expect=expected)
    s = outcome(s, p)
    assert p["observed"] == p["dispatched"] == 9 and display(s, 1) == "230"
    assert s["nodes"] == (await call("ui.read"))["nodes"]
    await tap("AC")
    stopped = {}
    for target in ("Rename", "Double", "Disable"):
        s = outcome(s, await tap(target))
        p = await call("ui.batch", package=APP, keys=["1", "0"], since=s["frame"])
        assert p["state"] == "stopped" and p["dispatched"] == 1
        if target == "Disable":
            assert "nodes" in p["after"]["data"]  # changed action list invalidates the layout
        stopped[target] = p["reason"]
        await call("ui.click", False, package=APP, label="0")
        assert display(await call("ui.read")) == "1"
        await tap("AC")
    p = await call("ui.batch", package=APP, keys=["1", "2"], expect=["wrong", "12"])
    assert p["state"] == "stopped" and p["dispatched"] == 1 and p["observed"] == 0
    assert display(await call("ui.read")) == "1"
    await tap("AC")
    p = await call("ui.batch", package=APP, keys=["Idle", "1"])
    assert p["state"] == "stopped" and p["after"]["status"] == "unchanged"
    assert p["dispatched"] == 1 and p["observed"] == 0
    assert display(await call("ui.read")) == "0"
    p = await call("ui.batch", package=APP, keys=["Slow", "1"], expect=["Done", "1"])
    s = outcome(s, p)
    assert display(s) == "1" and display(s, 2) == "Done" and p["observed"] == 2
    await tap("AC")
    p = await call("ui.batch", package=APP, keys=["Idle", "2"], wait_ms=0)
    assert p["state"] == "stopped" and p["dispatched"] == 1 and p["observed"] == 0
    # A zero wait still takes one fresh sample. A busy Android may have applied the
    # delayed output by then. Only an observed first result may trigger the next tap.
    p = await call("ui.batch", package=APP, keys=["Slow", "2"], wait_ms=0, expect=["Done", "2"])
    assert p["dispatched"] == (2 if p["observed"] else 1)
    if p["dispatched"] == 1:
        assert p["state"] == "stopped" and p["after"]["status"] == "unchanged"
    else:
        assert display(p["after"]["data"], 2) == "Done"
    await asyncio.sleep(.22)
    s = await call("ui.read")
    assert display(s) == ("0" if p["dispatched"] == 1 else "2") and display(s, 2) == "Done"
    p = await call("ui.batch", package=APP, keys=["Leave", "2"])
    assert p["state"] == "stopped" and p["dispatched"] == 1
    assert not p["after"].get("data") or p["after"]["data"]["package"] == APP
    return {"checks": "passed", "stops": stopped, "app_change": p["reason"]}
