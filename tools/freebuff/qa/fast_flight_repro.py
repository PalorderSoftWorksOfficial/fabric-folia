#!/usr/bin/env python3
"""Fast-flight watchdog repro: teleport a real protocol bot far into fresh
terrain and watch TPS. Fails loudly on crawl trajectory or watchdog kill.

One command (run from the repo root):
    py -3 tools/freebuff/qa/fast_flight_repro.py [--teleports N] [--step S]

Fresh world each run: stops any dev server on 25901/25902, deletes
fabric/run/override-smoke-world, boots :fabric:runServer, waits for Done.
Then joins the recovered protocol bot (real ServerPlayer path), RCON-teleports
it far (+step blocks per hop, y=200 to stay above terrain), samples TPS with
time query gametime deltas, and collects stall-probes/stall-crawl-*.log.

Verdict:
    REPRO_FAIL  sustained TPS < 2.0 over the 30s crawl window (kill trajectory),
                or RCON loss / process death / crash report (watchdog killed it)
    REPRO_PASS  server survives the storm and TPS recovers to >= 18

No gameplay defaults are changed; max-tick-time stays 60s.
"""

import argparse
import os
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import concurrent.futures
import time

REPO = os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))))
RUN_DIR = os.path.join(REPO, "fabric", "run")
WORLD = os.path.join(RUN_DIR, "override-smoke-world")
TMP = tempfile.gettempdir()
SERVER_LOG = os.path.join(TMP, "ff-repro-server.log")
BOT_FILE = os.path.join(TMP, "ff-repro-bot.py")
OUT_LOG = os.path.join(TMP, "ff-repro-out.log")
# Host quirk: Windows CreateProcess cannot run gradlew.bat via cwd-relative
# shell=True, and cmd.exe hangs from some launchers; route all Gradle/GUI
# lifecycle through Git Bash, which handles ./gradlew natively.
BASH = "C:\\Program Files\\Git\\bin\\bash.exe"
BASH_REPO = "/d/fabric-folia"
HOST, MC_PORT, RCON_PORT, RCON_PASS = "127.0.0.1", 25901, 25902, "foliapass"
RE_GAMETIME = re.compile(r"(\d+)")


def sh(cmd, **kw):
    if os.name == "nt":
        return subprocess.run(
            [BASH, "-c", "cd %s && %s" % (BASH_REPO, " ".join(cmd))],
            capture_output=True, text=True, timeout=kw.get("timeout", 120))
    return subprocess.run(cmd, cwd=REPO, capture_output=True, text=True, timeout=kw.get("timeout", 120))


def rcon(cmd, timeout=20):
    from mcrcon import MCRcon
    def _call():
        with _RCON_LOCK:
            with MCRcon(HOST, RCON_PASS, port=RCON_PORT) as m:
                return m.command(cmd)
    return _EXEC.submit(_call).result(timeout=timeout)


_RCON_LOCK = threading.Lock()
_EXEC = concurrent.futures.ThreadPoolExecutor(max_workers=1)


def gametime():
    out = rcon("time query gametime")
    gametime.last_raw = out
    m = RE_GAMETIME.search(out)
    if not m:
        raise RuntimeError("gametime parse failed: %r" % out)
    return int(m.group(1))
gametime.last_raw = ""


def tps_over(seconds):
    t0, w0 = gametime(), time.time()
    time.sleep(seconds)
    t1, w1 = gametime(), time.time()
    return (t1 - t0) / max(w1 - w0, 0.001)


def port_busy(port):
    import socket
    s = socket.socket()
    s.settimeout(2)
    try:
        s.connect((HOST, port))
        return True
    except OSError:
        return False
    finally:
        s.close()


def set_experiment_flags(budget):
    import re
    cfg = os.path.join(RUN_DIR, "config", "fabric-folia.yml")
    if not os.path.isfile(cfg):
        print("REPRO_FAIL experiment flags need %s (boot once first)" % cfg, flush=True)
        raise SystemExit(2)
    with open(cfg, errors="replace") as f:
        text = f.read()
    if budget:
        updated, n = re.subn(r"(?m)^(\s*)move-chunk-budget:.*$", r"\1move-chunk-budget: true", text)
        if n == 0:
            updated, m = re.subn(r"(?m)^gameplay:\s*$", "gameplay:\n  move-chunk-budget: true", updated, count=1)
            if m == 0:
                print("REPRO_FAIL no gameplay: section in %s" % cfg, flush=True)
                raise SystemExit(2)
        text = updated
    else:
        updated, n = re.subn(r"(?m)^(\s*)move-chunk-budget:.*$", r"\1move-chunk-budget: false", text)
        text = updated
    updated, p = re.subn(r"(?m)^(\s*)stage-player-path:.*$", r"\1stage-player-path: false", text)
    if p == 0:
        updated, m = re.subn(r"(?m)^gameplay:\s*$", "gameplay:\n  stage-player-path: false", updated, count=1)
    with open(cfg, "w", newline="\n") as f:
        f.write(updated)
    print("[repro] experiment flags: gameplay.move-chunk-budget: %s," % ("true" if budget else "false")
          + " gameplay.stage-player-path: false (server-thread movement path)", flush=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--teleports", type=int, default=20)
    ap.add_argument("--step", type=int, default=3000)
    ap.add_argument("--hop-wait", type=float, default=1.0)
    ap.add_argument("--rapid", action="store_true",
                      help="back-to-back teleports with per-command latency (sustained load)")
    ap.add_argument("--hop-interval", type=float, default=0.3)
    ap.add_argument("--boot-timeout", type=int, default=420)
    ap.add_argument("--stage", choices=["all", "storm"], default="all",
                      help="all: fresh world + boot + storm; storm: bot + storm only (server already up)")
    ap.add_argument("--budget", action="store_true",
                      help="enable gameplay.move-chunk-budget in the dev config before boot (all stage only)")
    args = ap.parse_args()

    # 1. fresh world: stop any dev server, delete the smoke world (skipped in storm stage)
    if args.stage == "all":
        if port_busy(RCON_PORT):
            print("[repro] stopping previous dev server...", flush=True)
            try:
                rcon("stop")
            except Exception as e:
                print("[repro] RCON stop failed: %s" % e, flush=True)
            for _ in range(30):
                if not port_busy(RCON_PORT):
                    break
                time.sleep(2)
        sh(["./gradlew", "--stop"], timeout=180)
        set_experiment_flags(args.budget)
        if os.path.isdir(WORLD):
            print("[repro] deleting fresh world: %s" % WORLD, flush=True)
            shutil.rmtree(WORLD, ignore_errors=True)
        probe_dir = os.path.join(RUN_DIR, "stall-probes")
        if os.path.isdir(probe_dir):
            for f in os.listdir(probe_dir):
                if f.startswith("stall-crawl-") or f.startswith("stall-drift-"):
                    os.remove(os.path.join(probe_dir, f))

    # 2. boot (skipped in storm stage: server is already up on a fresh world)
    if args.stage == "storm":
        if not port_busy(RCON_PORT):
            print("REPRO_FAIL storm stage needs a running server on 25902", flush=True)
            return 2
        print("[repro] storm stage: server already up, skipping boot", flush=True)
    else:
        print("[repro] booting :fabric:runServer...", flush=True)
        if os.path.exists(SERVER_LOG):
            os.remove(SERVER_LOG)
        with open(SERVER_LOG, "w") as log:
            log.write("")
        if os.name == "nt":
            subprocess.Popen(
                [BASH, "-c",
                 "cd %s && rm -f /tmp/ff-repro-server.log && "
                 "(nohup ./gradlew :fabric:runServer > /tmp/ff-repro-server.log 2>&1 & echo $!)" % BASH_REPO])
        else:
            with open(SERVER_LOG, "w") as log:
                subprocess.Popen(["./gradlew", ":fabric:runServer"], cwd=REPO,
                                 stdout=log, stderr=subprocess.STDOUT,
                                 start_new_session=True)
        done, deadline = False, time.time() + args.boot_timeout
        while time.time() < deadline:
            time.sleep(5)
            try:
                with open(SERVER_LOG, errors="replace") as f:
                    tail = f.read()[-20000:]
                if "Done (" in tail:
                    done = True
                    break
                if "FAILED" in tail and "runServer" in tail:
                    break
            except OSError:
                pass
        if not done:
            print("REPRO_FAIL boot never reached Done; see %s" % SERVER_LOG, flush=True)
            return 2
        print("[repro] boot Done; waiting 10s for spawn settle...", flush=True)
        time.sleep(10)

    # 3. join the real protocol bot (idles; server teleports drive the load)
    cp = sh(["git", "show", "1325fdd:compat/probe_bot.py"], timeout=60)
    if not cp.stdout:
        print("REPRO_FAIL cannot recover probe_bot.py from 1325fdd", flush=True)
        return 2
    with open(BOT_FILE, "w", newline="\n") as f:
        f.write(cp.stdout)
    idle = os.path.join(TMP, "ff-repro-idle.py")
    with open(idle, "w", newline="\n") as f:
        f.write("import sys, time\nsys.path.insert(0, %r)\n"
                "import importlib.util\nspec = importlib.util.spec_from_file_location('ffbot', %r)\n"
                "ffbot = importlib.util.module_from_spec(spec)\nspec.loader.exec_module(ffbot)\n"
                "bot = ffbot.Bot(name='ProbeBot')\nbot.handshake()\nbot.login()\nbot.configure()\n"
                "bot.play_loop(4)\nprint('[idle-bot] spawned at', bot.pos, flush=True)\n"
                "end = time.time() + %d\n"
                "while time.time() < end:\n    bot.play_loop(1)\nprint('[idle-bot] done', flush=True)\n" % (TMP, BOT_FILE, args.teleports * 6 + 120))
    bot_log = os.path.join(TMP, "ff-repro-bot.log")
    with open(bot_log, "w") as log:
        bot_proc = subprocess.Popen([sys.executable, idle], stdout=log,
                                    stderr=subprocess.STDOUT, start_new_session=True)
    time.sleep(15)
    if bot_proc.poll() is not None:
        print("REPRO_FAIL bot died during join; see %s" % bot_log, flush=True)
        return 2
    try:
        print("[repro] bot joined: %s" % rcon("list").strip(), flush=True)
    except Exception as e:
        print("REPRO_FAIL RCON list failed after bot join: %s" % e, flush=True)
        return 2

    # 4. teleport storm into fresh terrain + TPS sampling
    # Rapid mode: back-to-back teleports (sustained per-tick chunk-gen load,
    # like continuous fast flight) with per-command latency. RCON commands run
    # on the server thread, so a slow tp IS a slow tick. A parallel sampler
    # records gametime every second for honest TPS incl. catch-up bursts.
    print("[repro] storm: %d hops of +%d blocks%s..." % (
        args.teleports, args.step, " RAPID" if args.rapid else ""), flush=True)
    samples = []
    tp_lat = []
    killed = False
    gap_marks = []
    sampler_stop = [False]
    def sampler():
        try:
            last_t, last_w = gametime(), time.time()
            while not sampler_stop[0]:
                time.sleep(1)
                try:
                    t, w = gametime(), time.time()
                except Exception as e:
                    gap_marks.append("RCON-loss@%.0f" % time.time())
                    return
                if t < last_t:
                    gap_marks.append("time-backwards last=%d now=%d raw=%r" % (last_t, t, gametime.last_raw))
                samples.append(max((t - last_t) / max(w - last_w, 0.001), -999.0))
                last_t, last_w = t, w
        except Exception as e:
            gap_marks.append("sampler-dead:%s" % e)
    try:
        base_tps = tps_over(10)
        print("[repro] baseline TPS before storm: %.2f" % base_tps, flush=True)
        st = threading.Thread(target=sampler, daemon=True)
        st.start()
        x = 0
        for i in range(args.teleports):
            x += args.step
            t0 = time.time()
            try:
                rcon("tp ProbeBot %d 200 0" % x)
            except Exception as e:
                print("[repro] RCON tp failed at hop %d: %s" % (i, e), flush=True)
                killed = True
                break
            dt = time.time() - t0
            tp_lat.append(dt)
            print("[repro] hop %d x=%d tp_lat=%.2fs" % (i, x, dt), flush=True)
            if dt > 5.0:
                print("[repro] STALL hop %d blocked RCON %.1fs (server thread stalled)" % (i, dt), flush=True)
            if args.rapid:
                time.sleep(args.hop_interval)
            else:
                time.sleep(args.hop_wait)
                try:
                    t = tps_over(5)
                except Exception as e:
                    print("[repro] gametime sample failed at hop %d: %s" % (i, e), flush=True)
                    killed = True
                    break
                samples.append(t)
                print("[repro] hop %d x=%d TPS(5s)=%.2f" % (i, x, t), flush=True)
        sampler_stop[0] = True
        st.join(timeout=10)
    except KeyboardInterrupt:
        pass
    if tp_lat:
        print("[repro] tp latency: max=%.2f p50=%.2f n_gt2s=%d/%d" % (
            max(tp_lat), sorted(tp_lat)[len(tp_lat) // 2],
            sum(1 for d in tp_lat if d > 2.0), len(tp_lat)), flush=True)
    if samples:
        capped = [min(s, 20.0) for s in samples]
        print("[repro] sampler: n=%d min=%.2f avg_capped=%.2f gaps=%s" % (
            len(samples), min(samples), sum(capped) / len(capped), gap_marks), flush=True)

    # 5. verdict
    crash_reports = []
    cr_dir = os.path.join(RUN_DIR, "crash-reports")
    if os.path.isdir(cr_dir):
        crash_reports = sorted(os.listdir(cr_dir))[-3:]
    crawl_dumps = sorted(f for f in os.listdir(os.path.join(RUN_DIR, "stall-probes"))
                         if f.startswith("stall-crawl-")) if os.path.isdir(os.path.join(RUN_DIR, "stall-probes")) else []
    print("[repro] crash-reports tail: %s" % crash_reports, flush=True)
    print("[repro] crawl dumps: %s" % crawl_dumps, flush=True)
    for d in crawl_dumps:
        p = os.path.join(RUN_DIR, "stall-probes", d)
        print("--- %s (server-thread frames) ---" % d, flush=True)
        try:
            with open(p, errors="replace") as f:
                txt = f.read()
            i = txt.find("SERVER THREAD")
            print(txt[i:i + 2000] if i >= 0 else txt[:2000], flush=True)
        except OSError as e:
            print("unreadable: %s" % e, flush=True)

    alive = port_busy(RCON_PORT)
    fail = killed or not alive
    hard_gaps = [g for g in gap_marks if g.startswith("RCON-loss") or g.startswith("sampler-dead")]
    if hard_gaps:
        print("REPRO_FAIL RCON gaps during storm (server thread unresponsive): %s" % hard_gaps, flush=True)
        fail = True
    consec = 0
    for s in samples:
        consec = consec + 1 if s < 2.0 else 0
        if consec >= 6:
            break
    if consec >= 6:
        print("REPRO_FAIL sustained crawl (<2 TPS for 6+ consecutive seconds, kill trajectory)", flush=True)
        fail = True
    worst_stall = max(tp_lat) if tp_lat else 0.0
    if worst_stall > 20.0:
        print("REPRO_FAIL single RCON command blocked %.1fs (deep server-thread stall)" % worst_stall, flush=True)
        fail = True
    if not fail:
        rec = min(tps_over(15), 20.0)
        print("[repro] recovery TPS(15s)=%.2f" % rec, flush=True)
        if rec < 18.0:
            print("REPRO_FAIL TPS did not recover (%.2f < 18)" % rec, flush=True)
            fail = True
    if not fail:
        print("REPRO_PASS server survived %d hops, TPS recovered" % args.teleports, flush=True)

    # 6. clean shutdown
    try:
        rcon("stop", timeout=10)
    except Exception:
        pass
    time.sleep(10)
    sh(["./gradlew", "--stop"], timeout=180)
    _EXEC.shutdown(wait=False, cancel_futures=True)
    try:
        bot_proc.terminate()
    except Exception:
        pass
    return 1 if fail else 0


if __name__ == "__main__":
    sys.exit(main())
