# USB tentacles

A USB tentacle lets the Kontrolator AI assistant control a device that
accepts a wired keyboard or mouse. The Android phone sees the screen
through its camera and sends the assistant’s actions to the tentacle
over Bluetooth LE. The tentacle delivers them to the device over USB.

| Hardware | Where to start | Status |
| --- | --- | --- |
| Raspberry Pi Zero 2 W | [Build and flash the image](pi-image/README.md) | Reference bridge with optional e-paper display |
| Flipper Zero | [Build the Bluetooth app](flipper/kontrolator/README.md) | Experimental. Verify pointer behavior on your target. |
| ESP32 | [Read the prototype notes](esp32/README.md) | Retired, retained for reference |

## Bring up a Raspberry Pi bridge

1. Write the verified image to a microSD card and insert it in the Pi.
2. Connect the port marked **USB** to a test computer with a data cable.
   The **PWR IN** port supplies power only.
3. Tap **Scan** in [Kontrolator for Android](../apps/android/README.md#connect-a-tentacle),
   select the bridge and confirm the target is connected.
4. In an empty document, test a key, cursor movement and a click separately.
   Unplug the bridge when finished. Bluetooth input is unpaired. Read the
   [security notes](../SECURITY.md) before using it around other devices.

## Work on the firmware

The [Pi daemon](pi-gadget/README.md) translates the [wire protocol](../docs/ble-protocol.md)
into USB HID reports. For changes to frame parsing or held keys, run the
[host tests](../CONTRIBUTING.md#testing) and check the result on a target.
The [licensing guide](../COPYING.md) covers the Flipper GPLv3 adapter and
third-party components in the Pi image.
