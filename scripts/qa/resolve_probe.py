#!/usr/bin/env python3
"""Run a resolve-only check against the LxHook "resolveTest" debug hook on an LX04.

Input: a JSON array of {"title","artist","dur","cpOrigin"} objects. The hook
resolves each item through the sandbox source and writes lx_resolve_test_result.json.
This does not play audio; use the device's actual playback/voice path to verify
rendering, duration and UI.

Environment / arguments:
  --serial  (or LX04_SERIAL)
  --adb     (or LX04_ADB, default: adb)
  --outdir  (default: ./qa_out) stores cmd_<tag>.json, bridge_<tag>.log, result_<tag>.json
  --fresh   adds scriptPath=/system/app/MicoLauncher/lx/source_star.js to the command
"""
import argparse
import json
import os
import subprocess
import sys
import time
from pathlib import Path

CMD = "/data/local/tmp/lx_play_cmd.json"
RES = "/data/data/com.xiaomi.micolauncher/files/lx_resolve_test_result.json"


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("items")
    ap.add_argument("--tag", default="run")
    ap.add_argument("--serial", default=os.environ.get("LX04_SERIAL"))
    ap.add_argument("--adb", default=os.environ.get("LX04_ADB", "adb"))
    ap.add_argument("--outdir", default="qa_out")
    ap.add_argument("--fresh", action="store_true")
    ap.add_argument("--timeout", type=int, default=120)
    args = ap.parse_args()
    if not args.serial:
        sys.exit("Missing --serial / LX04_SERIAL")
    adb = args.adb
    serial = args.serial
    outdir = Path(args.outdir)
    outdir.mkdir(parents=True, exist_ok=True)
    items = json.loads(Path(args.items).read_text(encoding="utf-8"))
    if not isinstance(items, list) or not items:
        sys.exit("items must be a non-empty JSON array")

    def run(argv, timeout=30):
        p = subprocess.run([adb, "-s", serial] + argv, capture_output=True, timeout=timeout)
        return (p.stdout + p.stderr).decode("utf-8", "ignore")

    def sh(cmd, timeout=30):
        return run(["shell", cmd], timeout)

    sh("rm -f " + RES)
    sh("logcat -G 8M")
    sh("logcat -c")
    cmd = {"resolveTest": items, "nonce": "%s_%d" % (args.tag, int(time.time()))}
    if args.fresh:
        cmd["scriptPath"] = "/system/app/MicoLauncher/lx/source_star.js"
    cmd_path = outdir / ("cmd_%s.json" % args.tag)
    cmd_path.write_text(json.dumps(cmd, ensure_ascii=False), encoding="utf-8")
    print(run(["push", str(cmd_path), CMD]).strip())

    log_path = outdir / ("bridge_%s.log" % args.tag)
    log_file = open(log_path, "w", encoding="utf-8", errors="ignore")
    log_proc = subprocess.Popen(
        [adb, "-s", serial, "logcat", "-v", "time", "-s", "LxBridge:V", "LxJs:W", "LxJs:E"],
        stdout=log_file, stderr=subprocess.STDOUT,
    )
    t0 = time.time()
    arr = None
    txt = ""
    while time.time() - t0 < args.timeout:
        txt = sh("cat " + RES).strip()
        if txt.startswith("[") and txt.endswith("]"):
            try:
                cand = json.loads(txt)
                if len(cand) == len(items):
                    arr = cand
                    break
            except Exception:
                pass
        time.sleep(0.7)
    print("elapsed=%.1fs" % (time.time() - t0))
    if arr is not None:
        (outdir / ("result_%s.json" % args.tag)).write_text(json.dumps(arr, ensure_ascii=False, indent=1), encoding="utf-8")
        for r in arr:
            print("%s | %s => ok=%s ms=%s url=%s" % (
                r.get("title"), r.get("artist"), r.get("ok"), r.get("ms"),
                (r.get("url") or r.get("err") or "")[:130]))
    else:
        print("NO COMPLETE RESULT:", txt[:500])
    time.sleep(1.2)
    try:
        log_proc.terminate()
        log_proc.wait(timeout=8)
    except Exception:
        log_proc.kill()
    log_file.close()
    keys = ("KW meta", "Resolved via", "Resolved full", "KG clean", "MG clean", "WY matched",
            "failed", "low score", "tx ", "Stale", "no metadata", "intercept", "Intercept",
            "resolve failed", "overrode", "original override", "keep best")
    print("---- bridge trace (%s) ----" % log_path)
    for line in log_path.read_text(encoding="utf-8", errors="ignore").splitlines():
        if any(k in line for k in keys):
            print(line[:260])
    sh("rm -f " + CMD)
    if arr is None:
        sys.exit(1)
    if any(not r.get("ok") for r in arr):
        sys.exit(2)


if __name__ == "__main__":
    main()
