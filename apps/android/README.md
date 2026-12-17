# Kontrolator for Android

Kontrolator is an AI assistant that uses your Android phone’s camera to see
another device’s screen and Bluetooth or a [USB tentacle](../../firmware/README.md)
to control it. Tell it the result you want, by voice or in writing.
It can navigate menus, type, click and check the screen again as it works.

You’ll need Android 9 or later, a camera and an internet connection to
the selected model. The device you want to control needs to accept the
keyboard or mouse actions required for the task.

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

## Connect a tentacle

Use this route if the target takes USB input or your phone lacks the
Bluetooth HID device profile. Read the [security notes](../../SECURITY.md)
and plug the [Pi tentacle](../../firmware/pi-image/README.md) into the
target using its USB data port. Tap **Scan** on the phone, select the
bridge and check **Status** for the target connection.

## Assistant

Under **Model**, choose the hosted service or configure an Anthropic or
OpenAI-compatible endpoint with your own key. Kontrolator builds the prompt
and checks the plan on the phone. The provider receives your instruction
and a downscaled screen image over HTTPS. Keep sensitive content out of view.

### Try a first task

Open a page of text in a browser on the connected device. Prop the phone
up so the camera can see the whole display. Try asking Kontrolator to
**“Find the word ‘privacy’ on this page and highlight the first match.”**

1. Type your request and tap **Ask**, or use the microphone to speak it.
2. In snap mode, check the proposed first step and tap **Run**. Watch
   the connected device for the browser’s Find box and highlighted text.
3. For a longer task, Kontrolator can take another picture and decide
   what to do next. Higher-risk steps need confirmation. Tap **Stop**
   to interrupt a running task.

In **hands-free mode**, Kontrolator listens for spoken instructions and
speaks back. It can carry out low-risk steps immediately and waits for
a spoken confirmation before a high-risk step.

### Camera and usage

- **Perspective** starts off for each camera session. Collapse Chat while
  idle, switch off hands-free mode and frame the display with a little bezel.
  Choose the display ratio for automatic detection or drag the four corners
  manually. Tap **Apply** and check the still before sending. The live
  preview and pointer coordinates stay unchanged.
- **Hosted usage** costs half a turn per model request. One task may take
  multiple requests. The wallet relies on a device secret. Uninstalling or
  clearing app data can disconnect you from your balance.

## Manual controls

To take over, stop the assistant and use the camera view as a trackpad.
Drag to move the pointer, tap to click, tap with two fingers to right-click
and drag with two fingers to scroll. Open the keyboard to type. Text entry
assumes a US keyboard layout on the target. Manual input needs no model.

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
