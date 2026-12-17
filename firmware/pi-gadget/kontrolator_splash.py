#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (C) 2026 Resonator LLC and contributors.
"""Push a pre-rendered image to the e-paper as fast as the Pi can manage.

Speed is the whole point of this script, so it deliberately does NOT import
Pillow: the frame is rendered once at install time and stored as the exact
buffer the panel wants, leaving only the driver (spidev and gpiozero) to load.

Because e-paper is bistable, the frame written here survives power loss. The
"booting" frame is therefore written on shutdown, so the panel already reads
"booting" at the instant power is applied, with no software running at all.

Usage: kontrolator_splash.py <buffer-file> [--variant V4]
"""
import fcntl
import os
import sys
import time

sys.path.insert(0, "/opt/kontrolator")

LOCK_PATH = "/run/kontrolator-epd.lock"


def take_lock(timeout: float = 60.0):
    """Boot draws frames from several units; the SPI bus takes one at a time."""
    fd = os.open(LOCK_PATH, os.O_CREAT | os.O_RDWR, 0o666)
    deadline = time.time() + timeout
    while True:
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            return fd
        except OSError:
            if time.time() >= deadline:
                raise TimeoutError("panel busy")
            time.sleep(0.2)


def main() -> None:
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    variant = "V4"
    for a in sys.argv[1:]:
        if a.startswith("--variant"):
            variant = a.split("=", 1)[1] if "=" in a else "V4"
    if not args:
        print("usage: kontrolator_splash.py <buffer-file>", file=sys.stderr)
        raise SystemExit(2)

    # The panel is optional hardware; without the SPI bus there is nothing to
    # draw on and that is not a failure.
    if not any(os.path.exists(f"/dev/spidev0.{n}") for n in (0, 1)):
        print("no e-paper display; skipping splash", file=sys.stderr)
        return

    with open(args[0], "rb") as f:
        buf = list(f.read())

    take_lock()
    # The lock serialises DRAWING, but the driver claims the panel's GPIO lines
    # at IMPORT time and holds them for the life of its EPD object. This script
    # runs as the display service's stop hook, so it can arrive while the
    # outgoing process is still letting go. Retry the import, not just the
    # constructor: that is where the claim actually happens.
    deadline = time.time() + 8
    epd = None
    while True:
        try:
            for name in [n for n in list(sys.modules) if n.startswith("waveshare_epd")]:
                del sys.modules[name]
            mod = __import__(f"waveshare_epd.epd2in13_{variant}", fromlist=["EPD"])
            epd = mod.EPD()
            break
        except Exception as e:
            if time.time() >= deadline:
                print(f"panel did not answer within 8s: {e}; skipping splash", file=sys.stderr)
                return
            time.sleep(0.3)

    (epd.init_fast if hasattr(epd, "init_fast") else epd.init)()
    epd.display(buf)
    epd.sleep()


if __name__ == "__main__":
    main()
