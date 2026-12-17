pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "kontrolator"
include(":app", ":core")

// Opt in only on the rig. Ordinary Android checkouts need no sibling project.
if (providers.gradleProperty("testrig").isPresent) {
    include(":rigHarness")
    project(":rigHarness").projectDir = file("../../../testrig/harness")
}
