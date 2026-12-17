# Swift prototype

Kontrolator is available on [Android](../android/README.md). There is no
iPhone version. This directory preserves experimental Bluetooth, camera
and input code for reference. It has no working AI assistant.

## Prototype development on macOS

Use Xcode 26 and [XcodeGen](https://github.com/yonaskolb/XcodeGen).
Run the following from the repository root.

```sh
cd apps/ios
touch Local.xcconfig
xcodegen generate
open Kontrolator.xcodeproj
```

An empty `Local.xcconfig` works for the simulator. For a physical device,
set `KONTROLATOR_DEVELOPMENT_TEAM = YOURTEAMID` in that file and select an
available bundle ID for your signing team in [project.yml](project.yml).
Regenerate the project after changing the specification or moving files.
Git ignores local signing settings and the generated Xcode project.

## Testing the prototype on hardware

1. Plug the bridge into the target computer using a USB data cable.
   Check the [bridge security notes](../../SECURITY.md) first.
2. Grant Bluetooth and camera permissions. Keep **Bluetooth** selected
   and tap the device under **Bridges**. Check the target connection.
3. Point the camera at the monitor. Drag to move, tap to click, tap with
   two fingers to right-click and drag with two fingers to scroll.
4. Use the keyboard button to type. Tap a modifier to latch it and tap
   again to release. The raised-hand button releases all held input.

## Simulator tests

From `apps/ios`, choose an installed simulator and run the test scheme.

```sh
xcodebuild test -project Kontrolator.xcodeproj -scheme Kontrolator \
  -destination 'platform=iOS Simulator,name=iPhone 17'
```

The [unit tests](Tests/) check frame vectors, connection behavior and input
state. [Live UI tests](UITests/) require explicit opt-in. Use a dedicated
target and a real iPhone for camera and Bluetooth verification. Set
`TEST_RUNNER_KONTROLATOR_LIVE_BLE=1` for the Bluetooth UI test with a
bridge advertising nearby. A test tap can click on the connected computer.

## Implementation notes

- [InputCoordinator](Sources/InputCoordinator.swift) carries fractional
  movement between events and splits large deltas into signed bytes.
- [BLEClient](Sources/BLEClient.swift) and [BridgeClient](Sources/BridgeClient.swift)
  share the [control interface](Sources/ControlLink.swift). Preserve the
  release sequence on disconnect. The bridge watchdog must also release
  input when a final write cannot reach the target.
- Keep transport selection explicit in UI tests. The app remembers the
  last choice. **Wi-Fi (dev)** uses the development endpoint described in
  the [protocol guide](../../docs/ble-protocol.md).
