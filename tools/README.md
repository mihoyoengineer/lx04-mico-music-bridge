# Local build prerequisites (not committed)

Binaries are excluded from this repository. Place your own copies under `tools/` (or set the environment variables listed below) before running `scripts/build_lxhook.py`:

```text
tools/
├─ platform-27/android-8.1.0/android.jar        # LX_ANDROID_JAR  (Android platform API 27)
├─ build-tools/android-14/lib/d8.jar            # LX_D8_JAR      (or another build-tools version with d8)
├─ wrapper-java-2.4.0.jar                       # LX_WRAPPER_JAR (QuickJS Java wrapper classes used by the original project)
└─ quickjs-classes.jar                          # LX_QUICKJS_JAR (QuickJS classes/jni stubs used by the original project)
```

`java` / `javac` (JDK 17 recommended; compile target is Java 8) must be on `PATH` or set with `LX_JAVA` / `LX_JAVAC`.

`scripts/deploy_apk.py` additionally expects:

- Android `adb` on `PATH` or `--adb` / `LX04_ADB`
- a rooted LX04 with USB debugging authorised
- a complete signed APK that you built yourself (not included here)

The QuickJS wrapper/classes jars above are third-party build inputs from the original private workspace; check their own licences before using them. They are intentionally not redistributed here.
