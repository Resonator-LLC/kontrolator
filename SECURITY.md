# Security

## Report a vulnerability

Email [support@resonator.am](mailto:support@resonator.am) privately with the
affected component, revision, impact and steps to reproduce on a system you
control. Remove API keys, wallet or pairing codes, network credentials and
sensitive screen content. Keep exploit details out of public issues.

## Connecting a device

A connected phone or bridge can send real keyboard and mouse input.
Only use equipment you have permission to control.

- **Direct Android pairing** — confirm the expected phone on the target
  computer. Remove the pairing when using a shared computer.
- **Bluetooth LE bridges** — ordinary input accepts writes without pairing.
  Pi configuration has [separate access controls](docs/ble-protocol.md#config).
  Use a trusted physical environment and disconnect the bridge after use.
- **Development TCP** — port 8329 accepts unauthenticated input. The Pi
  image binds it to loopback. The standalone service listens on all
  interfaces by default. Keep it off shared networks and the internet.

## Camera and assistant

The Kontrolator AI assistant sends a screen image and your instruction
to the selected provider. Close sensitive windows,
check the frame and review proposed actions. Hands-free mode can execute
low-risk actions automatically. Stay present and stop if the target changes
unexpectedly. Manual control needs no model request.
