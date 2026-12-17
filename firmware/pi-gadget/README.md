# Raspberry Pi USB bridge

The Pi Zero 2 W receives input over Bluetooth LE. The [daemon](kontrolator_gadgetd.py)
decodes [CH9329 frames](../../docs/ble-protocol.md) and writes keyboard,
mouse and absolute pointer reports to the USB devices created by
[kontrolator-gadget.sh](kontrolator-gadget.sh).

Use the [image build](../pi-image/README.md) for a complete installation.
It sets up USB peripheral mode, BlueZ, systemd and the optional display.
Use the USB **data** port. If the phone sees the Pi but input fails, check
the cable, target USB enumeration and the daemon log separately.

```sh
systemctl status kontrolator-gadget kontrolator-gadgetd
journalctl -b -u kontrolator-gadgetd
```

The image restricts the unauthenticated TCP listener on port 8329 to loopback.
The standalone service defaults to all interfaces. Keep it on an isolated
test network or restrict it to loopback before starting it.
See the [advertising notes](BLE-STATUS.md) for BlueZ troubleshooting.

## Status display (2.13" e-paper)

The Pi carries a Waveshare 2.13" e-paper HAT left over from an earlier project.
`kontrolator_display.py` uses it to show what the bridge is doing, and
`kontrolator_splash.py` pushes pre-rendered frames during boot.

Install: the Waveshare driver lives in `/opt/kontrolator/waveshare_epd/`, the
pre-rendered boot frames in `/opt/kontrolator/*.bin`, and three units run the
show — `kontrolator-boot-splash`, the `ExecStartPost` hooks on the gadget and
daemon units, and `kontrolator-display`.

### What it shows

The status card lists USB target state with any lock lights, Bluetooth state and
live link count, keystrokes relayed, the Wi-Fi network, the address and uptime,
plus a face whose expression follows the bridge's state and a rotating quip.

### Boot feedback, and why it looks instant

E-paper holds its image with no power. The display unit therefore writes a
"booting" frame on shutdown, so the panel already reads "booting" while unplugged
and at the instant power returns, with no software running. During boot each
milestone draws its own frame with a progress bar: booting at 15%, USB gadget
ready at 45%, bridge listening at 75%, then the live card. After an unclean power
loss the early splash unit redraws "booting" a few seconds in, since the panel
would otherwise still be showing a stale card.

### Constraints worth knowing

Measured on this panel: a full refresh takes 2.3 s, a partial refresh 0.62 s, so
animation runs at about 1.6 frames per second and reads as stop motion. Every
refresh costs panel life, so animation is event-driven — a greeting at startup, a
ripple when frames are relayed, an occasional blink — never continuous. Run
`kontrolator_display.py --demo` for the showcase animation.

Several units draw during boot and SPI takes one writer at a time, so every draw
path takes an exclusive lock on `/run/kontrolator-epd.lock`.

Boot frames are pre-rendered at install time so the boot path imports only the
driver. Regenerate them with
`kontrolator_display.py --emit "text" /opt/kontrolator/name.bin --progress 0.5`.
