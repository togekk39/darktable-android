// SPDX-License-Identifier: GPL-3.0-or-later
pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // shared CI runners can hit Maven Central rate limits when downloading the host SDK
        maven("https://gcp.mirrors.maven.org/maven2") {
            content { includeVersion("org.robolectric", "android-all-instrumented", "15-robolectric-12650502-i7") }
            metadataSources { artifact() }
        }
        mavenCentral()
    }
}
rootProject.name = "darktable-android"
include(":app")
