pluginManagement {
    // FMSAND-6058: verify SHA-256 pins for vendored com.sza.build:android-conventions before plugin resolution.
    val conventionsMavenDir = settingsDir.resolve("gradle/maven-repo")
    val conventionsPinFile = settingsDir.resolve("gradle/android-conventions.sha256")
    if (!conventionsPinFile.isFile) {
        throw org.gradle.api.GradleException(
            "Missing SHA-256 pin file: ${conventionsPinFile.path}",
        )
    }
    val pinLines = conventionsPinFile.readLines(Charsets.UTF_8)
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") }
    if (pinLines.isEmpty()) {
        throw org.gradle.api.GradleException(
            "SHA-256 pin file is empty: ${conventionsPinFile.path}",
        )
    }
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    for (line in pinLines) {
        val parts = line.split(Regex("\\s+"), limit = 2)
        if (parts.size != 2 || !parts[0].matches(Regex("^[0-9a-fA-F]{64}$"))) {
            throw org.gradle.api.GradleException(
                "Malformed line in ${conventionsPinFile.path}: $line",
            )
        }
        val expectedHash = parts[0].lowercase()
        val relPath = parts[1]
        val artifactFile = conventionsMavenDir.resolve(relPath)
        if (!artifactFile.isFile) {
            throw org.gradle.api.GradleException(
                "Missing pinned artifact for android-conventions: $relPath",
            )
        }
        digest.reset()
        val actualHash = digest.digest(artifactFile.readBytes())
            .joinToString("") { "%02x".format(it) }
        if (actualHash != expectedHash) {
            throw org.gradle.api.GradleException(
                "SHA-256 mismatch for $relPath (expected $expectedHash, actual $actualHash)",
            )
        }
    }
    repositories {
        maven {
            name = "szaAndroidConventionsLocal"
            url = uri(conventionsMavenDir)
            content {
                includeGroup("com.sza.build")
                includeGroup("com.sza.build.android-conventions")
            }
        }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

val isWindowsHost = System.getProperty("os.name")
    ?.startsWith("Windows", ignoreCase = true) == true

buildCache {
    local {
        // Gradle 9.x intermittently fails while packing local build cache entries
        // on Windows (for example RClassOutputJar during resource processing).
        isEnabled = !isWindowsHost
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    // Every vendored com.sza artifact is checked against its SHA-256 pin before resolution (ANDROID-CORE-ENGINE rule 18).
    val vendoredMavenDir = settingsDir.resolve("gradle/maven-repo")
    val vendoredDigest = java.security.MessageDigest.getInstance("SHA-256")
    for (pinSet in listOf("core-diagnostics", "sza-core-libs")) {
        val pinFile = settingsDir.resolve("gradle/$pinSet.sha256")
        if (!pinFile.isFile) {
            throw org.gradle.api.GradleException("Missing SHA-256 pin file: ${pinFile.path}")
        }
        val pinLines = pinFile.readLines(Charsets.UTF_8)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
        if (pinLines.isEmpty()) {
            throw org.gradle.api.GradleException("SHA-256 pin file is empty: ${pinFile.path}")
        }
        for (line in pinLines) {
            val parts = line.split(Regex("\\s+"), limit = 2)
            if (parts.size != 2 || !parts[0].matches(Regex("^[0-9a-fA-F]{64}$"))) {
                throw org.gradle.api.GradleException("Malformed line in ${pinFile.path}: $line")
            }
            val expectedHash = parts[0].lowercase()
            val relPath = parts[1]
            val artifactFile = vendoredMavenDir.resolve(relPath)
            if (!artifactFile.isFile) {
                throw org.gradle.api.GradleException("Missing pinned artifact for $pinSet: $relPath")
            }
            vendoredDigest.reset()
            val actualHash = vendoredDigest.digest(artifactFile.readBytes())
                .joinToString("") { "%02x".format(it) }
            if (actualHash != expectedHash) {
                throw org.gradle.api.GradleException(
                    "SHA-256 mismatch for $relPath (expected $expectedHash, actual $actualHash)",
                )
            }
        }
    }
    // The committed copies are the default, so a clean clone and CI resolve them; the override serves local iteration.
    val szaCoreMavenDir = providers.gradleProperty("SZA_ANDROID_CORE_MAVEN_DIR")
        .orElse(providers.environmentVariable("SZA_ANDROID_CORE_MAVEN_DIR"))
        .orElse(vendoredMavenDir.path)
        .get()
    repositories {
        maven {
            name = "szaVendoredCoreDiagnosticsLocal"
            url = uri(vendoredMavenDir)
            content {
                includeModule("com.sza.core", "core-diagnostics")
            }
        }
        maven {
            name = "szaAndroidCoreLocal"
            url = file(szaCoreMavenDir).toURI()
            content {
                includeGroup("com.sza.core")
                includeGroup("com.sza.streams")
                includeGroup("com.sza.sos")
                includeGroup("com.sza.ui")
            }
        }
        google()
        mavenCentral()
        // Microsoft Duo SDK for MSAL (display-mask library)
        maven {
            url = uri("https://pkgs.dev.azure.com/MicrosoftDeviceSDK/DuoSDK-Public/_packaging/Duo-SDK-Feed/maven/v1")
        }
        // JitPack for PhotoView library
        maven {
            url = uri("https://jitpack.io")
        }
    }
}

rootProject.name = "FastMediaSorter_v2"
include(":app_v2")
include(":wear")
include(":lint-rules")
include(":benchmark")
// S1677: the Watch Face Format package. Its own AAB by necessity, not by preference - Google Play
// refuses a bundle carrying both Wear OS logic and a watch face, so it cannot be folded into :wear.
include(":watchface")

// FMSAND-6053, FMSAND-6063: OFF-by-default local composite build for iterating on sza-android-core
// (ANDROID-CORE-ENGINE rule 19). Guards the resolved task graph so build/assemble/bundle cannot bypass it.
val useSzaCoreLocal = providers.gradleProperty("szaCoreLocal")
    .orElse("false")
    .get()
    .equals("true", ignoreCase = true)

if (useSzaCoreLocal) {
    val releaseTaskPattern = Regex("(?i)^(assemble|bundle|package)[a-z0-9]*release(bundle|apk|aar)?$")
    gradle.taskGraph.whenReady {
        val releaseTasks = allTasks.filter { releaseTaskPattern.matches(it.name) }.map { it.path }
        if (releaseTasks.isNotEmpty()) {
            throw GradleException(
                "Release packaging tasks (${releaseTasks.joinToString()}) refuse -PszaCoreLocal=true. " +
                    "Remove -PszaCoreLocal=true and consume pinned com.sza artifacts from Maven " +
                    "(ANDROID-CORE-ENGINE rule 19).",
            )
        }
    }

    val szaCoreRepoDir = providers.gradleProperty("szaCoreRepoDir")
        .orElse(providers.environmentVariable("SZA_ANDROID_CORE_REPO_DIR"))
        .orElse("P:/ANDROID/sza-android-core")
        .get()

    includeBuild(szaCoreRepoDir) {
        dependencySubstitution {
            substitute(module("com.sza.core:core-model")).using(project(":core-model"))
            substitute(module("com.sza.core:core-exchange")).using(project(":core-exchange"))
            substitute(module("com.sza.core:core-exchange-android")).using(project(":core-exchange-android"))
            substitute(module("com.sza.core:core-diagnostics")).using(project(":core-diagnostics"))
            substitute(module("com.sza.streams:streams-catalog")).using(project(":streams-catalog"))
            substitute(module("com.sza.sos:sos-signal")).using(project(":sos-signal"))
            substitute(module("com.sza.ui:wear-kit-core")).using(project(":wear-kit-core"))
            substitute(module("com.sza.ui:wear-kit-backdrop")).using(project(":wear-kit-backdrop"))
        }
    }
}
