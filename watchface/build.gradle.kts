// S1677: FastMediaSorter watch face, Watch Face Format v4.
//
// A resource-only module: no Kotlin, no Java, no dependencies, and the manifest declares
// android:hasCode="false". The renderer lives in the Wear OS system image, so the package ships
// nothing but a declarative XML description and the resources it references.
import java.io.File
import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
}

// S4009: the face is its own Play app, so its versionCode only has to rise inside its own package.
// It still takes the shared stamp - the watch-derived code and the shared name - so one Wear release
// stamps the watch and the face from one instant. Order: passed property, in-build stamp, sentinel.
apply(from = rootProject.file("gradle/build-version-stamp.gradle.kts"))

val stampedFaceVersionCode = extra.properties["fmsStampedWearVersionCode"] as Int?
val stampedFaceVersionName = extra.properties["fmsStampedVersionName"] as String?
val overrideFaceVersionCode = providers.gradleProperty("fms.versionCode").orNull?.let { raw ->
    raw.toIntOrNull() ?: throw GradleException("Invalid -Pfms.versionCode value: '$raw'")
}
val overrideFaceVersionName = providers.gradleProperty("fms.versionName").orNull

// The same keystore properties file the wear module reads, so every bundle carries the one pinned
// upload fingerprint. Absent on a machine without the key: debug builds must still configure.
val watchfaceSecretsRoot: File = File(
    System.getenv("SZA_SECRETS_ROOT")?.takeIf { it.isNotBlank() }
        ?: File(System.getProperty("user.home"), ".sza/secrets").path,
    "FastMediaSorter_mob_v2"
)
val faceKeystorePropertiesFile: File? =
    listOf(
        File(watchfaceSecretsRoot, "keystore.properties"),
        rootProject.file(".secrets/keystore.properties"),
        rootProject.file("keystore.properties")
    ).firstOrNull(File::exists)

android {
    // No Kotlin toolchain: the module has no sources to compile, and leaving the toolchain on
    // would make an empty compile task part of every build of this module.
    enableKotlin = false

    namespace = "com.sza.fastmediasorter.watchface"
    compileSdk = 36

    defaultConfig {
        // Frozen anchor. Deliberately NOT com.sza.fastmediasorter: that id belongs to the phone app
        // and the watch companion jointly (S1681), and Play needs this watch face to be a separate
        // app entry with its own listing category.
        applicationId = "com.sza.fastmediasorter.watchface"

        // WFF v4 exists only from Wear OS 6 / API 36 - the format's own version table maps versions
        // 1..4 onto API 33, 34, 35 and 36. This floor is the format's, not a choice: the :wear module
        // sits on 28 and could never host this package.
        minSdk = 36
        targetSdk = 36

        versionCode = overrideFaceVersionCode ?: stampedFaceVersionCode ?: 1
        versionName = overrideFaceVersionName ?: stampedFaceVersionName ?: "1.0.0"
    }

    signingConfigs {
        create("release") {
            val keystorePropertiesFile = faceKeystorePropertiesFile
            if (keystorePropertiesFile != null) {
                val keystoreProperties = Properties()
                FileInputStream(keystorePropertiesFile).use { inputStream ->
                    keystoreProperties.load(inputStream)
                }
                val rawStoreFile = keystoreProperties["storeFile"] as String
                val directStoreFile = File(rawStoreFile)
                keyAlias = keystoreProperties["keyAlias"] as String
                keyPassword = keystoreProperties["keyPassword"] as String
                storeFile = if (directStoreFile.isAbsolute) {
                    directStoreFile
                } else {
                    File(keystorePropertiesFile.parentFile, rawStoreFile).normalize()
                }
                storePassword = keystoreProperties["storePassword"] as String
            }
        }
    }

    buildTypes {
        // Code shrinking is ON in BOTH build types, which is the opposite of the usual arrangement
        // and is not a copy-paste slip. AGP generates an R class for the resources even in a module
        // with no sources, dexes it, and packages the result - measured here: the first build of this
        // module produced classes.dex and classes2.dex from nothing but R. A package that declares
        // android:hasCode="false" and then ships a dex is contradicting its own manifest, so R8 runs
        // purely to remove the class nobody asked for. Google's own WFF samples carry the same pair
        // of flags for the same reason.
        debug {
            isMinifyEnabled = true
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-DEBUG"
        }
        release {
            isMinifyEnabled = true
            // Resource shrinking must stay OFF, even though code shrinking is on. The resource
            // shrinker decides reachability by following code references, and this module has no
            // code - so every drawable the watch face markup names looks unused and would be
            // stripped out of the shipped bundle.
            isShrinkResources = false
            if (faceKeystorePropertiesFile != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
}

// S4134: build-time substitution for debug watch face.
// Generates a copy of watchface.xml for the debug build type with <Launch target>
// pointing to the debug watch app (com.sza.fastmediasorter.debug).
abstract class GenerateDebugWatchfaceXmlTask : DefaultTask() {
    @get:InputFile
    abstract val inputXml: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val inFile = inputXml.get().asFile
        val content = inFile.readText()
        val targetOld = "target=\"com.sza.fastmediasorter/com.sza.fastmediasorter.wear.MainActivity\""
        val targetNew = "target=\"com.sza.fastmediasorter.debug/com.sza.fastmediasorter.wear.MainActivity\""
        if (!content.contains(targetOld)) {
            throw GradleException("Could not find expected Launch target in ${inFile.path}")
        }
        val replaced = content.replace(targetOld, targetNew)
        val rawDir = outputDir.get().asFile.resolve("raw")
        rawDir.mkdirs()
        rawDir.resolve("watchface.xml").writeText(replaced)
    }
}

val generateDebugWatchfaceXml = tasks.register<GenerateDebugWatchfaceXmlTask>("generateDebugWatchfaceXml") {
    inputXml.set(file("src/main/res/raw/watchface.xml"))
    outputDir.set(layout.buildDirectory.dir("generated/res/watchfaceDebug"))
}

androidComponents {
    onVariants(selector().withBuildType("debug")) { variant ->
        variant.sources.res?.addGeneratedSourceDirectory(
            generateDebugWatchfaceXml,
            GenerateDebugWatchfaceXmlTask::outputDir
        )
    }
}

