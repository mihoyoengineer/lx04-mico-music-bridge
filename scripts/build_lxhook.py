#!/usr/bin/env python3
"""Build src/com/lxbridge/LxHook.java into a classes7.dex file.

This only builds the bridge DEX (QuickJS + LxHook). A runnable system APK also
needs the patched launcher classes3/classes4 described in docs/ARCHITECTURE.md
and docs/改造说明.md. Xiaomi's APK and decompiled smali are NOT redistributed
by this repository.

Prerequisites are local files (all can be overridden with env vars):
  LX_JAVA, LX_JAVAC          JDK 17 java/javac (default: found on PATH)
  LX_ANDROID_JAR             Android platform android.jar (API 27)
  LX_D8_JAR                  Android build-tools d8.jar
  LX_WRAPPER_JAR             wrapper-java-2.4.0.jar
  LX_QUICKJS_JAR             quickjs-classes.jar
"""
import argparse
import glob
import os
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def tool_from_path(env_name, default_name):
    value = os.environ.get(env_name) or default_name
    found = shutil.which(value)
    if not found:
        sys.exit("Cannot find %s (%s). Set %s or add it to PATH." % (value, default_name, env_name))
    return found


def file_from(env_name, default_rel):
    value = os.environ.get(env_name)
    path = Path(value).expanduser() if value else ROOT / default_rel
    if not path.is_file():
        sys.exit("Missing %s. Place it at %s or set %s." % (path.name, ROOT / default_rel, env_name))
    return str(path)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--out", default=str(ROOT / "build" / "classes7.dex"), help="output dex path")
    ap.add_argument("--min-api", default="26", help="d8 --min-api (LX04 Android 8.1 = 26)")
    args = ap.parse_args()

    java = tool_from_path("LX_JAVA", "java")
    javac = tool_from_path("LX_JAVAC", "javac")
    android_jar = file_from("LX_ANDROID_JAR", "tools/platform-27/android-8.1.0/android.jar")
    d8_jar = file_from("LX_D8_JAR", "tools/build-tools/android-14/lib/d8.jar")
    wrapper_jar = file_from("LX_WRAPPER_JAR", "tools/wrapper-java-2.4.0.jar")
    quickjs_jar = file_from("LX_QUICKJS_JAR", "tools/quickjs-classes.jar")
    source = ROOT / "src" / "com" / "lxbridge" / "LxHook.java"
    if not source.is_file():
        sys.exit("Missing source: %s" % source)

    build = ROOT / "build" / "classes7"
    if build.exists():
        shutil.rmtree(build)
    classes = build / "classes"
    d8_out = build / "d8_out"
    classes.mkdir(parents=True)
    d8_out.mkdir(parents=True)

    cp = os.pathsep.join([android_jar, wrapper_jar, quickjs_jar])
    print("[1/3] javac", source.name)
    subprocess.run(
        [javac, "-source", "8", "-target", "8", "-encoding", "UTF-8", "-cp", cp, "-d", str(classes), str(source)],
        check=True,
    )
    class_files = glob.glob(str(classes / "**" / "*.class"), recursive=True)
    print("[2/3] d8 (%d class files)" % len(class_files))
    subprocess.run(
        [java, "-cp", d8_jar, "com.android.tools.r8.D8", "--release", "--min-api", args.min_api,
         "--lib", android_jar, "--output", str(d8_out)] + class_files + [wrapper_jar, quickjs_jar],
        check=True,
    )
    built = d8_out / "classes.dex"
    if not built.is_file():
        sys.exit("d8 did not produce classes.dex")
    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(built, out)
    data = out.read_bytes()
    for marker in (b"Lcom/lxbridge/LxHook;", b"ttsRequest", b"getLrcText", b"sameTitleAliasSet"):
        if marker not in data:
            sys.exit("Built dex is missing expected marker: %r" % marker)
    print("[3/3] OK: %s (%d bytes)" % (out, len(data)))


if __name__ == "__main__":
    main()
