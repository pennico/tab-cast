// SPDX-License-Identifier: GPL-3.0-or-later
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // Only FUTO's FCast sender SDK comes from JitPack (it is published nowhere else).
        maven("https://jitpack.io") {
            content { includeGroup("org.futo.gitlab.videostreaming.fcast-sdk-jitpack") }
        }
    }
}
rootProject.name = "tab-cast"
include(":app")
include(":shared") // catching code + assets used by the tablet app and Tab Cast TV
include(":link") // link between the tablet and the TV: wire format + both ends of the connection (pure JVM)
include(":tv") // Tab Cast TV: the browser and player on the TV
// The mirroring probe (a separate debug app, see probe/README.md) is built only on request:
// ./gradlew -Pprobe :probe:assembleDebug, or tools/build.sh --probe.
if (providers.gradleProperty("probe").isPresent) include(":probe")
