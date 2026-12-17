# Working on kontrolator

Start with the [repository map](README.md#inside-the-repository) and
[testing guide](CONTRIBUTING.md#testing). Keep the platform guides current
when a command, permission or connection flow changes.

- **Android** — keep the [Kotlin core](apps/android/core/) independent of
  Android APIs. UI and platform adapters belong in [app](apps/android/app/).
- **iPhone** — edit [project.yml](apps/ios/project.yml) and regenerate
  the Xcode project. Keep signing settings local.
- **Input and firmware** — check the [protocol](docs/ble-protocol.md) and
  both clients before changing a report or frame. Test held-key release,
  reconnect and pointer clicks separately. Distinguish host tests from
  observations on a real target.
- **Publishing** — keep credentials, store administration, personal captures,
  build outputs and disk images out of Git. Check the [license exceptions](COPYING.md)
  before adding third-party material. Keep public instructions usable from
  a clean checkout.
