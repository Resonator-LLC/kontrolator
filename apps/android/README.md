# kontrolator for Android

Use an Android 9+ phone as a Bluetooth keyboard and mouse, or connect
through a [USB tentacle](../../firmware/README.md). The camera view doubles
as a trackpad. Text entry assumes a US keyboard layout on the target.

## Install the test build

1. [Join the Android testing group](https://groups.google.com/g/kontrolator-testers)
   with the Google account you use in the Play Store.
2. Open the [Google Play test page](https://play.google.com/apps/testing/am.resonator.kontrolator)
   with that account, choose **Become a tester** and install the app.
3. Follow the [testing guide](https://kontrolator.com/testing). Include your
   phone model, Android version, connection type and target OS in feedback.

## Pair directly

Grant Bluetooth and camera permissions. Under **Devices**, tap **Make
discoverable** and start pairing from the computer's Bluetooth settings.
Keep the app open during pairing. For a previously paired computer, select
its row in **Devices**.

If your phone lacks the Bluetooth HID device profile, use a tentacle.
Connect the Pi's USB data port to the target, tap **Scan** on the phone
and select the bridge. Check **Status** for the target connection. Read
the [security notes](../../SECURITY.md) before using a bridge.

## Build from source

Use JDK 21, Android SDK Platform 36 and the checked-in Gradle wrapper.
Set `ANDROID_HOME` or use a local `local.properties` file with `sdk.dir`.
Run these commands from the repository root.

```sh
cd apps/android
./gradlew :app:assembleDebug
./gradlew :app:installDebug
```

The install step requires a connected device with USB debugging enabled.
The debug app uses `am.resonator.kontrolator.debug`, so it can coexist
with a Play installation. The two installations have separate wallets.
Only use a Play-distributed test build for purchase testing.

## Assistant

Choose **Model** to use the hosted service or configure an Anthropic or
OpenAI-compatible endpoint with your own key. The app builds the prompt
and checks the plan locally. The provider receives the instruction and a
downscaled screen image over HTTPS. Manual input needs no model access.

In snap mode, review the first action before it runs. The assistant can
check the screen again and continue. Higher-risk steps require approval.
Hands-free mode can run low-risk steps immediately.

- **Perspective** starts off for each camera session. Collapse Chat while
  idle, switch off hands-free mode and frame the display with a little bezel.
  Choose the display ratio for automatic detection or drag the four corners
  manually. Tap **Apply** and check the still before sending. The live
  preview and pointer coordinates stay unchanged.
- **Hosted usage** costs half a turn per model request. One task may take
  multiple requests. The wallet relies on a device secret. Uninstalling or
  clearing app data can disconnect you from your balance.

## Development

[app](app/src/main/) contains Compose, CameraX and Android Bluetooth
adapters. [core](core/src/main/kotlin/am/resonator/kontrolator/) contains
the [frame codec](../../docs/ble-protocol.md), link state machines, input
coordinator and assistant planner. Run core tests from `apps/android`.

```sh
./gradlew :core:test
```

Planner unit tests read the [packaged assets](app/src/main/assets/pilotator/).
Seven comparisons with service exports skip when those exports are absent.
To run them, point `PILOTATOR_TESTDATA` at the export directory containing
`capability_vectors.json`, `wallet_code_vectors.json`, `planner_parts.json`
and `planner_golden.json`. A configured directory with missing files fails
the checks.
