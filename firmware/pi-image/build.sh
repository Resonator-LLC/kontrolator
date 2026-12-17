#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright (C) 2026 Resonator LLC and contributors.
# Build the flashable kontrolator tentacle image.
#
# Runs pi-gen inside Docker so the result does not depend on the host, and
# stages this repository's bridge and display code into it. Produces an
# .img.xz, a .sha256 beside it, and a version string baked into the image.
#
# Usage: ./build.sh [version]        default version is the date plus git short sha
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
WORK="${KONTROLATOR_BUILD_DIR:-${HERE}/.build}"
PIGEN="${WORK}/pi-gen"
PIGEN_REV=86919dae864359499d8148a49910a558d49a00f1  # pi-gen arm64, Trixie
SRC="${HERE}/.."              # firmware/

VERSION="${1:-$(date +%Y.%m.%d)-$(git -C "${HERE}" rev-parse --short HEAD 2>/dev/null || echo local)}"

if [[ ! "$VERSION" =~ ^[a-zA-Z0-9][a-zA-Z0-9._-]{0,79}$ ]]; then
	echo "Invalid version. Use up to 80 letters, digits, dots, underscores or dashes." >&2
	exit 1
fi
ARCHIVE="kontrolator-tentacle-${VERSION}"
echo ">> tentacle image ${VERSION}"
mkdir -p "${WORK}"

if [ ! -d "${PIGEN}/.git" ]; then
	git init -q "${PIGEN}"
fi
if ! git -C "${PIGEN}" rev-parse --verify -q HEAD >/dev/null; then
	git -C "${PIGEN}" fetch --depth 1 https://github.com/RPi-Distro/pi-gen.git "${PIGEN_REV}"
	git -C "${PIGEN}" checkout --detach FETCH_HEAD
fi
if [ "$(git -C "${PIGEN}" rev-parse HEAD)" != "${PIGEN_REV}" ]; then
	echo "Unexpected pi-gen revision. Use a fresh KONTROLATOR_BUILD_DIR." >&2
	exit 1
fi

echo ">> staging our files"
STAGE="${PIGEN}/stage-tentacle"
rm -rf "${STAGE}"
cp -R "${HERE}/stage-tentacle" "${STAGE}"
FILES="${STAGE}/00-install/files"
mkdir -p "${FILES}/bin" "${FILES}/units" "${FILES}/waveshare_epd" "${FILES}/assets"
cp "${SRC}/../LICENSE" "${SRC}/../NOTICE" "${FILES}/"
cp "${SRC}/pi-gadget/kontrolator_gadgetd.py" "${SRC}/pi-gadget/kontrolator-gadget.sh" \
   "${SRC}/pi-gadget/kontrolator_display.py" "${SRC}/pi-gadget/kontrolator_splash.py" "${FILES}/bin/"
cp "${SRC}/pi-gadget/"kontrolator-{gadget,gadgetd,display,boot-splash}.service "${FILES}/units/"
cp "${HERE}/files/kontrolator-firstboot.service" "${FILES}/units/"
cp "${HERE}/files/kontrolator-firstboot.sh" "${FILES}/bin/"
cp "${SRC}/pi-gadget/assets/logo-boot.png" "${SRC}/pi-gadget/assets/logo-80.png" \
   "${SRC}/pi-gadget/assets/logo-40.png" "${FILES}/assets/"
# Only package the reviewed driver files, even if other files exist in the cache.
mkdir -p "${WORK}/waveshare_epd"
base=https://raw.githubusercontent.com/waveshareteam/e-Paper/master/RaspberryPi_JetsonNano/python/lib/waveshare_epd
while read -r _ file; do
	driver="${WORK}/waveshare_epd/${file}"
	if [ ! -s "$driver" ]; then
		curl -fsSL --retry 3 "${base}/${file}" -o "$driver.tmp"
		mv "$driver.tmp" "$driver"
	fi
	cp "$driver" "${FILES}/waveshare_epd/"
done < "${HERE}/waveshare.sha256"
(cd "${FILES}/waveshare_epd" && sha256sum -c "${HERE}/waveshare.sha256")
: > "${FILES}/waveshare_epd/__init__.py"
echo "${VERSION}" > "${FILES}/VERSION"

echo ">> configuring pi-gen for a Lite build"
cp "${HERE}/config" "${PIGEN}/config"
touch "${PIGEN}/stage3/SKIP" "${PIGEN}/stage4/SKIP" "${PIGEN}/stage5/SKIP"
touch "${PIGEN}/stage4/SKIP_IMAGES" "${PIGEN}/stage5/SKIP_IMAGES"
rm -f "${PIGEN}/stage2/EXPORT_IMAGE"      # our stage exports instead
echo "STAGE_LIST=\"stage0 stage1 stage2 stage-tentacle\"" >> "${PIGEN}/config"

echo "ARCHIVE_FILENAME=${ARCHIVE}" >> "${PIGEN}/config"

echo ">> building (this takes a while)"
cd "${PIGEN}"
OUT="${ARCHIVE}.img.xz"
if [ -e "deploy/$OUT" ]; then
	echo "Image already exists at deploy/$OUT. Choose a new version or build directory." >&2
	exit 1
fi
./build-docker.sh

cd deploy
xz -t "$OUT"
sha256sum "$OUT" | tee "$OUT.sha256"
echo ">> done: $PWD/$OUT"
