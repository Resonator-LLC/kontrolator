# Working on Kontrolator

Start with the [repository map](README.md#inside-the-repository) and
[testing guide](CONTRIBUTING.md#testing). Keep the platform guides current
when a command, permission or connection flow changes.

- **Product** — Kontrolator is an Android AI assistant. Lead with the task,
  the camera view and the actions sent over Bluetooth or a USB tentacle.
  Manual controls are secondary. The Swift prototype is reference material.
- **Android** — keep the [Kotlin core](apps/android/core/) independent of
  Android APIs. UI and platform adapters belong in [app](apps/android/app/).
- **Input and firmware** — check the [protocol](docs/ble-protocol.md) and
  the Android client before changing a report or frame. Test held-key release,
  reconnect and pointer clicks separately. Distinguish host tests from
  observations on a real target.
- **Publishing** — keep credentials, store administration, personal captures,
  build outputs and disk images out of Git. Check the [license exceptions](COPYING.md)
  before adding third-party material. Keep public instructions usable from
  a clean checkout.
