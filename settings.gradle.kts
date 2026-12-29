pluginManagement {
    repositories {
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
    val szaCoreMavenDir = providers.gradleProperty("SZA_ANDROID_CORE_MAVEN_DIR")
        .orElse(providers.environmentVariable("SZA_ANDROID_CORE_MAVEN_DIR"))
        .orElse("P:/ANDROID/sza-android-core/maven-repo")
        .get()
    repositories {
        maven {
            name = "szaAndroidCoreLocal"
            url = uri(szaCoreMavenDir)
            content {
                includeGroup("com.sza.core")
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
                    "Remove -PszaCoreLocal=true and consume pinned com.sza.core artifacts from Maven " +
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
        }
    }
}
