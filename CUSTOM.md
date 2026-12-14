# 26.12.10-flydigi.1 (514)

Fork of Axixi2233/moonlight-android 261210 (f0f0ac9b); keep the original
license and credits. The application ID remains com.limelight.flydigi.
Install over 513 only with the matching signing certificate. Do not uninstall
to work around a signature mismatch.

- Flydigi Vader 5 Pro USB receiver (37d7:2401) XInput interface selection.
- Game menu → Display → 电脑缩放: Foundation Sunshine paired HTTPS scale
  requests, legacy mapping compatibility and Zako primary-display guard.
- In-place density, color and ZUI keyboard/desktop transitions. The build
  checks seven binary manifest masks before packaging.
- Foreground session notification, task removal quit and per-session lease.
  Removing the task is distinct from Home or the Disconnect menu item.
  Force-stop, process kill and complete network loss cannot guarantee a quit.
- Media volume curve, audio focus and audio queue reset on foreground return.
- Serialize launch and native teardown, ignore stale callbacks, wait for a
  pending quit on the same host. Attempt-specific host cancellation requires
  AxiConnectionLifecycle. No private server extension is assumed.

Use JDK 17, SDK 34, NDK 27.0.12077973 and Gradle 8.7, with the tag's pinned
native submodules. Provide STREAM_SIGNING_STORE, STREAM_SIGNING_STORE_PASSWORD,
STREAM_SIGNING_ALIAS and STREAM_SIGNING_KEY_PASSWORD privately at build time.
No signing material belongs in Git. The baseline for the next build must use
a higher customVersionCode.

    gradlew -PincludeKishiHaptics=false -PincludeStereo3dAi=false -PincludeVulkanFrameGen=false testNonRootFlydigiUnitTest assembleNonRootFlydigi

Private Kishi haptics, AI stereo and Vulkan frame generation are not part of
the public source build. Test Home/return with delayed focus, R3, USB hotplug,
keyboard attach/detach, audio recovery, DPI readback, immediate reconnect and
Recents removal on a paired Android device before relying on hardware behavior.
