#!/usr/bin/env python3
"""Deploy a signed MicoLauncher APK to a rooted LX04 (Android 8.1) over ADB.

DANGER: this modifies /system/app/MicoLauncher/MicoLauncher.apk on the device.
Only use it on a device you own and after making a stock backup. It requires a
root shell and a signed APK that already contains every patched DEX. The APK
itself is not included in this repository.

The live APK is replaced by unlink + fresh write (never written in place), DEX
optimisation caches are cleared, and the device is rebooted so PackageManager
reads the new APK offsets. Without the reboot Android may show "Application Error".

Environment fallbacks:
  LX04_ADB      adb executable (default: adb on PATH)
  LX04_SERIAL   device serial
  LX04_EXPECT_MD5 optional expected MD5 of the local APK
"""
import argparse
import hashlib
import os
import shutil
import subprocess
import sys
import time

TARGET = "/system/app/MicoLauncher/MicoLauncher.apk"
STAGE = "/data/local/tmp/lx_install/new_micolauncher.apk"


def adb_path(value):
    if os.path.sep in value or "/" in value:
        return value
    return shutil.which(value) or value


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--apk", required=True, help="signed APK to deploy")
    ap.add_argument("--serial", default=os.environ.get("LX04_SERIAL"), help="adb serial (or LX04_SERIAL)")
    ap.add_argument("--adb", default=os.environ.get("LX04_ADB", "adb"), help="adb executable (or LX04_ADB)")
    ap.add_argument("--expect-md5", default=os.environ.get("LX04_EXPECT_MD5", ""), help="expected MD5 of the APK")
    ap.add_argument("--target", default=TARGET, help="system APK path on device")
    ap.add_argument("--no-reboot", action="store_true", help="skip the reboot (not recommended)")
    args = ap.parse_args()
    if not args.serial:
        sys.exit("Missing --serial / LX04_SERIAL")
    apk = os.path.abspath(args.apk)
    if not os.path.isfile(apk):
        sys.exit("APK not found: " + apk)
    adb = adb_path(args.adb)
    serial = args.serial
    target = args.target
    stage = STAGE

    def run(argv, timeout=120):
        p = subprocess.run([adb, "-s", serial] + argv, capture_output=True, timeout=timeout)
        return (p.stdout + p.stderr).decode("utf-8", "ignore")

    def sh(cmd, timeout=120):
        p = subprocess.run([adb, "-s", serial, "shell", cmd], capture_output=True, timeout=timeout)
        return (p.stdout + p.stderr).decode("utf-8", "ignore")

    md5 = hashlib.md5(open(apk, "rb").read()).hexdigest()
    print("local apk md5 =", md5)
    if args.expect_md5:
        if md5.lower() != args.expect_md5.lower():
            sys.exit("local apk md5 does not match --expect-md5")
    print("pre-deploy:", sh("md5sum " + target).strip())
    if not sh("id").strip().startswith("uid=0"):
        sys.exit("A root shell is required on the device (adb root / userdebug build).")

    sh("mkdir -p /data/local/tmp/lx_install")
    print(run(["push", apk, stage], 300).strip())
    staged = sh("md5sum " + stage).strip()
    print("staged:", staged)
    if not staged.startswith(md5):
        sys.exit("stage md5 mismatch")

    sh("am force-stop com.xiaomi.micolauncher; kill -9 $(pidof com.xiaomi.micolauncher) 2>/dev/null")
    out = sh(
        "mount -o remount,rw / && rm -f " + target + " && cat " + stage + " > " + target + " && "
        "chmod 644 " + target + " && chown root:root " + target + " && "
        "chcon u:object_r:system_file:s0 " + target + " && sync && md5sum " + target,
        240,
    )
    print("deploy out:", out.strip())
    if md5 not in out:
        sys.exit("target md5 verification failed; staged APK kept at " + stage)
    sh("rm -f " + stage)
    sh("rm -f /data/dalvik-cache/arm/system@app@MicoLauncher* "
       "/data/data/com.xiaomi.micolauncher/files/lx_url_cache.json "
       "/data/data/com.xiaomi.micolauncher/files/lx_resolve_test_result.json "
       "/data/data/com.xiaomi.micolauncher/files/lx_status.json")
    if args.no_reboot:
        print("WARNING: --no-reboot set; PackageManager may not pick up the new APK. Reboot before testing.")
        return
    print("rebooting to refresh PackageManager zip offsets...", flush=True)
    run(["reboot"], 30)
    time.sleep(12)
    booted = False
    for _ in range(48):
        if run(["get-state"], 15).strip() == "device":
            boot = sh("getprop sys.boot_completed").strip()
            pid = sh("pidof com.xiaomi.micolauncher").strip()
            if boot == "1" and pid:
                booted = True
                print("booted, launcher pid =", pid)
                break
        time.sleep(5)
    if not booted:
        sys.exit("device did not report booted + launcher pid within timeout")
    time.sleep(5)
    print("device md5:", sh("md5sum " + target).strip())
    print("system_server pid:", sh("pidof system_server").strip())
    print("focus:", sh("dumpsys window windows | grep mCurrentFocus | head -1").strip()[:300])


if __name__ == "__main__":
    main()
