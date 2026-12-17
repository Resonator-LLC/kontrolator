//  SPDX-License-Identifier: Apache-2.0
//  Copyright (C) 2026 Resonator LLC and contributors.

package am.resonator.kontrolator.core.pilotator

import java.io.File
import org.junit.Assume.assumeTrue

/** Run cross-service comparisons when the separate test exports are available. */
internal fun serviceFixture(name: String): File {
    val directory = System.getenv("PILOTATOR_TESTDATA")
    assumeTrue("Set PILOTATOR_TESTDATA to run service contract tests", directory != null)
    val file = File(directory, name)
    check(file.isFile) { "Missing service export: $file" }
    return file
}

internal fun plannerAsset() = File("../app/src/main/assets/pilotator/planner_parts.json")
