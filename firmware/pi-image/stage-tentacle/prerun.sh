#!/bin/bash -e
# SPDX-License-Identifier: Apache-2.0
# Copyright (C) 2026 Resonator LLC and contributors.
if [ ! -d "${ROOTFS_DIR}" ]; then
	copy_previous
fi
