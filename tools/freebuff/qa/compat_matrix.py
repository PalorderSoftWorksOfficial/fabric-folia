#!/usr/bin/env python3
"""Mod compatibility matrix: FabricFolia + Fabric API + one target mod.

One command (run from the repo root):
    py -3 tools/freebuff/qa/compat_matrix.py [--only lithium,krypton] [--tps-floor 10]

For each target (plus a FabricFolia+Fabric API baseline first): fresh world,
stage exactly the needed jars into fabric/run/mods, boot :fabric:runServer,
require `Done (` with no mixin errors, drive a scripted session (protocol
bot join + walk + place/break, RCON setblock/fill, teleport to fresh land,
TPS sample, /folia status), then a clean RCON stop.

Verdict per target, printed loudly:
    COMPAT_PASS <mod>  tps=.. flags=..
    COMPAT_FAIL <mod>: <exact reason>
Exit code is 1 if any target fails. A rerun downloads any missing jars
from the pinned Modrinth URLs below.
"""

import argparse
import faulthandler
import os
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import concurrent.futures
import time

faulthandler.dump_traceback_later(1500, exit=True)

REPO = os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))))
RUN_DIR = os.path.join(REPO, "fabric", "run")
MODS_DIR = os.path.join(RUN_DIR, "mods")
WORLD = os.path.join(RUN_DIR, "override-smoke-world")
CACHE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "compat-mods")
TMP = tempfile.gettempdir()
JAR = os.path.join(REPO, "fabric", "build", "libs", "fabric-folia-0.1.0.jar")
BASH = "C:\\Program Files\\Git\\bin\\bash.exe"
BASH_REPO = "/d/fabric-folia"
HOST, MC_PORT, RCON_PORT, RCON_PASS = "127.0.0.1", 25901, 25902, "foliapass"

MODS = [
    # (name, version label, cache file, download url, log id to prove it loaded)
    ("lithium", "mc26.2-0.25.3-fabric", "01-lithium.jar",
     "https://cdn.modrinth.com/data/gvQqBUqZ/versions/f7vZ0VWU/lithium-fabric-0.25.3%2Bmc26.2.jar", "lithium"),
    ("krypton", "0.3.1", "02-krypton.jar",
     "https://cdn.modrinth.com/data/fQEb0iXm/versions/5WeL0Nkz/krypton-0.3.1.jar", "krypton"),
    ("ferritecore", "9.0.0-fabric", "03-ferritecore.jar",
     "https://cdn.modrinth.com/data/uXXizFIs/versions/d5ddUdiB/ferritecore-9.0.0-fabric.jar", "ferrite"),
    ("carpet", "26.2 (fabric-carpet-26.2+v260616)", "04-carpet.jar",
     "https://cdn.modrinth.com/data/TQTTVgYE/versions/bGrLxJ8v/fabric-carpet-26.2%2Bv260616.jar", "carpet"),
    ("spark", "1.10.199-fabric", "05-spark.jar",
     "https://cdn.modrinth.com/data/l6YH9Als/versions/9no1HuPN/spark-1.10.199-fabric.jar", "spark"),
    ("chunky", "1.5.116", "06-chunky.jar",
     "https://cdn.modrinth.com/data/fALzjamp/versions/4TTPJJVn/Chunky-Fabric-1.5.116.jar", "chunky"),
    ("c2me", "0.4.2-alpha.0.73+26.2", "07-c2me.jar",
     "https://cdn.modrinth.com/data/VSNURh3q/versions/LUiKaxGQ/c2me-fabric-mc26.2-0.4.2-alpha.0.73.jar", "c2me"),
    ("vmp", "0.2.0+beta.7.236+26.2", "08-vmp.jar",
     "https://cdn.modrinth.com/data/wnEe9KBa/versions/d6FfpWFI/vmp-fabric-mc26.2-0.2.0%2Bbeta.7.236-all.jar", "vmp"),
]
FAPI = ("00-fabric-api.jar",
        "https://cdn.modrinth.com/data/P7dR8mSH/versions/DObWGuFb/fabric-api-0.161.2%2B26.2.jar")
FAPI_VERSION = "0.161.2+26.2"

RE_DONE = re.compile(r"Done \(")
RE_MIXIN_ERR = re.compile(r"(?i)(mixin appli.*fail|failed to apply|injection (error|fail)|critical.*mixin|mixin.*missing)")
RE_GAMETIME = re.compile(r"(\d+)")


def sh(cmd, **kw):
    if os.name == "nt":
        return subprocess.run(
            [BASH, "-c", "cd %s && %s" % (BASH_REPO, " ".join(cmd))],
            capture_output=True, text=True, timeout=kw.get("timeout", 120))
    return subprocess.run(cmd, cwd=REPO, capture_output=True, text=True, timeout=kw.get("timeout", 120))


def git_show(path):
    git = shutil.which("git")
    if git is not None:
        return subprocess.run(
            [git, "show", path],
            cwd=REPO, capture_output=True, text=True, timeout=60)
    return sh(["git", "show", path], timeout=60)


_RCON_LOCK = threading.Lock()
_EXEC = concurrent.futures.ThreadPoolExecutor(max_workers=1)


def rcon(cmd, timeout=25):
    from mcrcon import MCRcon

    def _call():
        with _RCON_LOCK:
            with MCRcon(HOST, RCON_PASS, port=RCON_PORT) as m:
                return m.command(cmd)

    return _EXEC.submit(_call).result(timeout=timeout)


def ensure_jars():
    os.makedirs(CACHE, exist_ok=True)
    import urllib.request
    for rel, url in [FAPI] + [(m[2], m[3]) for m in MODS]:
        p = os.path.join(CACHE, rel)
        if os.path.exists(p) and os.path.getsize(p) > 1000:
            continue
        print("[compat] downloading %s ..." % rel, flush=True)
        urllib.request.urlretrieve(url, p)


def ports_busy():
    import socket
    for port in (MC_PORT, RCON_PORT):
        s = socket.socket()
        s.settimeout(2)
        try:
            s.connect((HOST, port))
            return True
        except OSError:
            pass
        finally:
            s.close()
    return False


def stage_mods(target):
    for f in os.listdir(MODS_DIR):
        p = os.path.join(MODS_DIR, f)
        if os.path.isfile(p):
            os.remove(p)
    shutil.copyfile(JAR, os.path.join(MODS_DIR, "fabric-folia-under-test.jar"))
    shutil.copyfile(os.path.join(CACHE, FAPI[0]), os.path.join(MODS_DIR, FAPI[0]))
    if target is not None:
        shutil.copyfile(os.path.join(CACHE, target[2]), os.path.join(MODS_DIR, target[2]))


def boot_and_wait(logpath, timeout=420):
    if os.path.exists(logpath):
        os.remove(logpath)
    with open(logpath, "w") as log:
        if os.name == "nt":
            p = subprocess.Popen([BASH, "-c", "cd %s && ./gradlew :fabric:runServer" % BASH_REPO],
                                 stdout=log, stderr=subprocess.STDOUT)
        else:
            p = subprocess.Popen(["bash", "./gradlew", ":fabric:runServer"], cwd=REPO,
                                 stdout=log, stderr=subprocess.STDOUT)
    start = time.time()
    try:
        while time.time() - start < timeout:
            if p.poll() is not None:
                return p, "server process exited during boot (code %s)" % p.returncode
            time.sleep(5)
            try:
                with open(logpath, errors="replace") as f:
                    if RE_DONE.search(f.read()):
                        return p, None
            except OSError:
                pass
        return p, "boot timeout: no `Done (` within %ss" % timeout
    except BaseException:
        p.terminate()
        raise


def read_log(logpath):
    with open(logpath, errors="replace") as f:
        return f.read()


def gametime():
    out = rcon("time query gametime")
    m = RE_GAMETIME.search(out)
    if not m:
        raise RuntimeError("gametime parse failed: %r" % out)
    return int(m.group(1))


def tps_over(seconds):
    a = gametime()
    time.sleep(seconds)
    b = gametime()
    return (b - a) / seconds


def flag_summary():
    cfg = os.path.join(RUN_DIR, "config", "fabric-folia.yml")
    try:
        with open(cfg, errors="replace") as f:
            txt = f.read()
    except OSError:
        return "config-unreadable"
    out = []
    for key in ("stage-player-path", "move-chunk-budget", "regionized-gameplay",
                "regionized-random-ticks", "enabled"):
        m = re.search(r"(?m)^(\s*)%s:\s*(\S+)" % re.escape(key), txt)
        if m:
            out.append("%s=%s" % (key, m.group(2)))
    return ",".join(out) or "no-keys-found"


BOT_SRC = None
BOT_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "probe_bot.py")


def get_bot():
    global BOT_SRC
    if BOT_SRC is None:
        print("[compat] loading vendored probe bot", flush=True)
        with open(BOT_FILE, errors="replace") as f:
            BOT_SRC = f.read()
        if "class Bot" not in BOT_SRC:
            raise RuntimeError("vendored probe_bot.py is corrupt (no Bot class)")
    path = os.path.join(TMP, "compat-matrix-bot.py")
    with open(path, "w") as f:
        f.write(BOT_SRC)
    return path


def scripted_session(tps_floor):
    bot_path = get_bot()
    idle = os.path.join(TMP, "compat-matrix-idle.py")
    with open(idle, "w") as f:
        f.write(
            "import importlib.util\nspec = importlib.util.spec_from_file_location('cbot', %r)\n"
            "cbot = importlib.util.module_from_spec(spec)\nspec.loader.exec_module(cbot)\n"
            "bot = cbot.Bot(name='CompatBot')\nbot.handshake()\nbot.login()\nbot.configure()\n"
            "bot.play_loop(3)\nprint('[compat-bot] spawned at', bot.pos, flush=True)\n"
            "sx, sy, sz = bot.pos\n"
            "bot.walk_to(sx + 6, sz + 6)\nprint('[compat-bot] walked to', bot.pos, flush=True)\n"
            "bx, by, bz = int(bot.pos[0]), int(bot.pos[1]) - 1, int(bot.pos[2])\n"
            "bot.place_block(bx, by + 1, bz)\nbot.break_block(bx, by + 1, bz)\n"
            "print('[compat-bot] place+break done', flush=True)\n"
            "bot.play_loop(75)\n" % bot_path)
    print("[compat] launching bot: %s" % sys.executable, flush=True)
    print("[compat] TMP=%s idle=%s" % (TMP, idle), flush=True)
    out_path = os.path.join(TMP, "compat-matrix-bot-out.log")
    with open(out_path, "w") as out:
        proc = subprocess.Popen([sys.executable, "-u", idle], stdout=out, stderr=subprocess.STDOUT,
                                stdin=subprocess.DEVNULL)
    print("[compat] bot pid=%s" % proc.pid, flush=True)
    deadline = time.time() + 420
    marker_seen = False
    while time.time() < deadline:
        rc = proc.poll()
        cp_out = open(out_path, errors="replace").read()
        if "[compat-bot] place+break done" in cp_out:
            marker_seen = True
            break
        print("[compat] bot poll: rc=%s out=%dB" % (rc, len(cp_out)), flush=True)
        if rc is not None:
            break
        time.sleep(15)
    if not marker_seen:
        proc.kill()
        raise RuntimeError("bot session hung (killed after 420s); bot log tail: %s"
                           % open(out_path, errors="replace").read()[-600:])
    cp_out = open(out_path, errors="replace").read()
    if proc.poll() is not None and proc.returncode != 0:
        raise RuntimeError("bot session failed: %s" % cp_out[-600:])
    m = re.search(r"spawned at \((.*?)\)", cp_out)
    base_x = 0
    if m:
        try:
            base_x = int(float(m.group(1).split(",")[0]))
        except ValueError:
            base_x = 0
    print(rcon("execute at CompatBot run setblock ~ ~-1 ~ minecraft:stone"), flush=True)
    print(rcon("execute at CompatBot run setblock ~ ~-1 ~ minecraft:air"), flush=True)
    tp_out = rcon("tp CompatBot %d 200 0" % (base_x + 3000))
    print(tp_out, flush=True)
    if "no entity was found" in tp_out.lower():
        raise RuntimeError("teleport failed: CompatBot not online")
    time.sleep(8)
    tps = tps_over(12)
    print("[compat] TPS after fresh-land teleport: %.2f" % tps, flush=True)
    print(rcon("folia status")[:300], flush=True)
    try:
        proc.terminate()
    except OSError:
        pass
    if tps < tps_floor:
        raise RuntimeError("TPS %.2f below floor %.2f after fresh-land teleport" % (tps, tps_floor))
    return tps


def stop_server(proc):
    try:
        print(rcon("stop")[:120], flush=True)
    except Exception as e:
        print("[compat] RCON stop failed: %s" % e, flush=True)
    try:
        proc.wait(timeout=120)
    except subprocess.TimeoutExpired:
        proc.kill()
        raise RuntimeError("server did not exit within 120s of RCON stop; killed")


def run_target(name, target, log_id, tps_floor, boot_timeout):
    label = "baseline" if target is None else name
    logpath = os.path.join(TMP, "compat-matrix-%s.log" % label)
    print("=== [%s] staging mods ===" % label, flush=True)
    stage_mods(target)
    if os.path.isdir(WORLD):
        shutil.rmtree(WORLD, ignore_errors=True)
    print("=== [%s] booting ===" % label, flush=True)
    proc, err = boot_and_wait(logpath, timeout=boot_timeout)
    ok = True
    try:
        if err is not None:
            raise RuntimeError(err + " | tail: " + read_log(logpath)[-800:])
        text = read_log(logpath)
        bad = RE_MIXIN_ERR.search(text)
        if bad:
            line = [l for l in text.splitlines() if RE_MIXIN_ERR.search(l)]
            raise RuntimeError("mixin error in boot log: %s" % (line[0][:300] if line else bad.group(0)))
        for _ in range(12):
            if "Fabric Folia is ready" in text:
                break
            time.sleep(5)
            text = read_log(logpath)
        if "Fabric Folia is ready" not in text:
            raise RuntimeError("boot reached Done but 'Fabric Folia is ready' missing")
        if log_id is not None and log_id.lower() not in text.lower():
            raise RuntimeError("target mod id %r not seen in boot log (mod did not load?)" % log_id)
        print("=== [%s] scripted session ===" % label, flush=True)
        tps = scripted_session(tps_floor)
        flags = flag_summary()
        print("COMPAT_PASS %s tps=%.2f flags=[%s]" % (label, tps, flags), flush=True)
    except Exception as e:
        print("COMPAT_FAIL %s: %s: %s" % (label, type(e).__name__, e), flush=True)
        ok = False
    finally:
        try:
            stop_server(proc)
        except Exception as e:
            print("COMPAT_FAIL %s: shutdown: %s" % (label, e), flush=True)
            ok = False
        time.sleep(5)
        if ports_busy():
            print("COMPAT_FAIL %s: ports still busy after stop" % label, flush=True)
            ok = False
    return ok


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--only", default="", help="comma-separated subset incl. 'baseline'")
    ap.add_argument("--tps-floor", type=float, default=10.0)
    ap.add_argument("--boot-timeout", type=int, default=420)
    args = ap.parse_args()

    if not os.path.exists(JAR):
        print("COMPAT_FAIL harness: mod jar missing: %s (run the build first)" % JAR)
        return 2
    ensure_jars()
    if ports_busy():
        print("COMPAT_FAIL harness: ports 25901/25902 busy before start; clear strays first")
        return 2

    wanted = [w.strip() for w in args.only.split(",") if w.strip()] or None
    results = {}
    targets = [(None, None)] + [(m[0], m) for m in MODS]
    if wanted is not None:
        targets = [t for t in targets if (t[0] or "baseline") in wanted]
    for name, target in targets:
        label = "baseline" if target is None else name
        log_id = None if target is None else target[4]
        ok = run_target(name, target, log_id, args.tps_floor, args.boot_timeout)
        results[label] = ok
        time.sleep(5)

    print("=== COMPAT MATRIX ===", flush=True)
    for label, ok in results.items():
        print("  %s: %s" % (label, "PASS" if ok else "FAIL"), flush=True)
    _EXEC.shutdown(wait=False)
    return 0 if all(results.values()) else 1


if __name__ == "__main__":
    sys.exit(main())
