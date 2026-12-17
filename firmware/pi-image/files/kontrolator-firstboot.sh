#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Copyright (C) 2026 Resonator LLC and contributors.
# Generate this unit's access code, once, on first boot.
#
# A code derived from the Bluetooth address is only as secret as the address,
# and every advertisement broadcasts that. A random code generated on the
# device is genuinely secret: it exists nowhere until this runs, and only its
# hash is kept afterwards.
#
# The owner still has to be able to read it, so it is written to the boot
# partition, which anyone can read by putting the card in a computer, and shown
# on the panel if one is fitted.
set -eu

STORE=/opt/kontrolator/passkey
BOOTDIR=/boot/firmware
[ -d "$BOOTDIR" ] || BOOTDIR=/boot

[ -s "$STORE" ] && exit 0        # already provisioned; never regenerate

CODE="$(python3 -c 'import secrets; print(f"{secrets.randbelow(1000000):06d}")')"
python3 -c "import hashlib,sys; print(hashlib.sha256(sys.argv[1].encode()).hexdigest())" "$CODE" > "$STORE"
chmod 600 "$STORE"

cat > "$BOOTDIR/kontrolator-access-code.txt" <<TXT
kontrolator tentacle access code: $CODE

The phone app needs this the first time it changes any setting on this
tentacle. It was generated on the device itself and cannot be recovered from
it: only a hash is stored. Keep this file, or note the code somewhere.

You can change the code from the app at any time, which is worth doing if
anyone else has had this card.
TXT
chmod 644 "$BOOTDIR/kontrolator-access-code.txt"
echo "access code generated; written to $BOOTDIR/kontrolator-access-code.txt"

# Show it on the panel too, if this unit has one.
if [ -e /dev/spidev0.0 ] && [ -x /usr/local/bin/kontrolator_display.py ]; then
	/usr/bin/python3 /usr/local/bin/kontrolator_display.py --emit "code $CODE" \
		/opt/kontrolator/splash-code.bin --progress 1.0 2>/dev/null || true
	/usr/bin/python3 /usr/local/bin/kontrolator_splash.py /opt/kontrolator/splash-code.bin 2>/dev/null || true
fi
