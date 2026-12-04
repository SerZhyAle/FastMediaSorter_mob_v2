package com.sza.fastmediasorter.domain.usecase

import com.google.gson.JsonParser
import com.sza.fastmediasorter.data.repository.settings.BackupSettingsKeys
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.BackupPreference
import com.sza.fastmediasorter.domain.model.BrowseSwipeAction
import com.sza.fastmediasorter.domain.model.ResourceGridCellSize
import com.sza.fastmediasorter.domain.model.SettingsBackupDocument
import com.sza.fastmediasorter.domain.model.SettingsRestoreException
import com.sza.fastmediasorter.domain.model.SettingsRestoreFailure
import com.sza.fastmediasorter.domain.model.SettingsRestoreMode
import com.sza.fastmediasorter.domain.model.SortMode
import com.sza.fastmediasorter.domain.model.StereoMode
import com.sza.fastmediasorter.domain.model.StreamTrackLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/**
 * Verifies SETTINGS-BACKUP 0.2 (`sza-settings-backup` 1.0) against the 41-key shared registry,
 * all 12 vendored conformance vectors, strict UTF-8/JSON bounds, explicit legacy adapter dispatch,
 * and round-trip secret/local-state exclusions.
 */
class SharedSettingsBackupVectorsTest {

    @Test
    fun `registry declares all 41 shared stable keys`() {
        assertEquals(SHARED_KEY_COUNT, SharedSettingsKeyRegistry.KEYS.size)
        assertEquals(
            setOf("playback.endAction", "storage.decodeCacheBudgetMb"),
            SharedSettingsKeyRegistry.KEYS.values.filterNot { it.supportedByFmsA }.map { it.key }.toSet()
        )
    }

    @Test
    fun `every vendored conformance vector keeps the catalog SHA-256`() {
        val provenanceHashes = text(PROVENANCE_FILE).lines()
            .mapNotNull { HASH_LINE.matchEntire(it.trim()) }
            .associate { it.groupValues[2] to it.groupValues[1] }

        assertEquals((VECTOR_FILES + MANIFEST_FILE).toSet(), provenanceHashes.keys)
        provenanceHashes.forEach { (file, expectedHash) ->
            assertEquals(file, expectedHash, sha256(bytes(file)))
        }

        val manifest = JsonParser.parseString(text(MANIFEST_FILE)).asJsonObject
        assertEquals(SHARED_KEY_COUNT, manifest.get("sharedKeyCount").asInt)
        manifest.getAsJsonArray("cases").forEach { item ->
            val obj = item.asJsonObject
            if (!obj.get("programmatic").asBoolean) {
                val file = obj.get("file").asString
                assertEquals(file, obj.get("sha256").asString, sha256(bytes(file)))
                assertEquals(file, obj.get("bytes").asInt, bytes(file).size)
            }
        }
    }

    @Test
    fun `vector 01 valid minimal envelope applies single shared key in merge mode`() {
        val doc = BackupPayloadReader.parseDocument(text("01-valid-minimal.json"))
        val envelope = (doc as SettingsBackupDocument.SharedEnvelope).envelope

        assertEquals("fms-web", envelope.producer)
        assertEquals(1, envelope.versionMajor)
        assertEquals(0, envelope.versionMinor)
        assertEquals(1, envelope.settings.size)

        val local = AppSettings.DEFAULTS.copy(showHiddenFiles = true)
        val result = SharedSettingsMapper.applySharedSettings(
            envelope.settings,
            local,
            currentLanguage = "uk",
            mode = SettingsRestoreMode.MERGE
        )
        assertEquals("en", result.language)
        assertTrue(result.settings.showHiddenFiles)
    }

    @Test
    fun `vector 02 valid full shared applies all 39 supported keys in replace mode`() {
        val doc = BackupPayloadReader.parseDocument(text("02-valid-full-shared.json"))
        val envelope = (doc as SettingsBackupDocument.SharedEnvelope).envelope

        assertEquals(SUPPORTED_KEY_COUNT, envelope.settings.size)
        assertEquals(listOf("playback.endAction", "storage.decodeCacheBudgetMb"), envelope.unsupportedSettingsKeys)

        val result = SharedSettingsMapper.applySharedSettings(
            envelope.settings,
            AppSettings.DEFAULTS,
            currentLanguage = "en",
            mode = SettingsRestoreMode.REPLACE
        )
        assertEquals("uk", result.language)
        assertEquals("DARK", result.settings.colorTheme)
        assertTrue(result.settings.disableAnimations)
        assertTrue(result.settings.keepScreenOnPlayer)
        // The vendored vector carries `"browse.viewMode": "list"`.
        assertFalse(result.settings.defaultGridMode)
        assertEquals(SortMode.DATE_DESC, result.settings.defaultSortMode)
        assertTrue(result.settings.supportImages)
        assertTrue(result.settings.supportVideos)
        assertTrue(result.settings.supportAudio)
        assertTrue(result.settings.supportGifs)
        assertFalse(result.settings.supportText)
        assertTrue(result.settings.showHiddenFiles)
        assertTrue(result.settings.showSubfoldersAsItems)
        assertEquals(BrowseSwipeAction.INFO, result.settings.browseSwipeLeftAction)
        assertEquals(BrowseSwipeAction.SEND_TO, result.settings.browseSwipeRightAction)
        assertFalse(result.settings.goToNextAfterCopy)
        assertFalse(result.settings.overwriteOnCopy)
        assertTrue(result.settings.overwriteOnMove)
        assertTrue(result.settings.useTrash)
        assertTrue(result.settings.confirmDelete)
        assertTrue(result.settings.dynamicBackgroundExtension)
        assertTrue(result.settings.letterboxHalo.enabled)
        assertFalse(result.settings.letterboxHalo.growth)
        assertEquals("fast", result.settings.letterboxHalo.speed)
        assertFalse(result.settings.nineZoneGridEnabled)
        assertTrue(result.settings.resumeOnNextLaunch)
        assertEquals(SLIDESHOW_SEC_15, result.settings.slideshowInterval)
        assertTrue(result.settings.enableSlideshowBackgroundMusic)
        assertEquals(StreamTrackLanguage.UKRAINIAN, result.settings.streamsDefaultAudioLanguage)
        assertEquals(StreamTrackLanguage.ENGLISH, result.settings.streamsDefaultSubtitleLanguage)
        assertEquals("CANVAS_BARS", result.settings.audioEmptyStateMode)
        assertTrue(result.settings.searchAudioCoversOnline)
        assertEquals(CONTROLS_HIDE_5, result.settings.playerPanelAutoHideSeconds)
        assertFalse(result.settings.stereoAutoDetectEnabled)
        assertEquals(StereoMode.SBS_FULL, result.settings.stereoDefaultLayout)
        assertEquals(StereoMode.EQUIRECT_180_MONO, result.settings.stereoDefaultProjection)
        assertTrue(result.settings.panelStereoSingleEye)
        assertTrue(result.settings.vrShowFps)
        assertEquals("PNG", result.settings.videoSnapshotFormat)
        assertEquals(ResourceGridCellSize.LARGE, result.settings.resourceGridCellSize)
        assertEquals(CACHE_MB_512, result.settings.cacheSizeMb)
        assertTrue(result.settings.enableFeedback)
        assertFalse(result.settings.dimClockOverlayEnabled)
    }

    @Test
    fun `vector 03 skips and discloses other product extensions without error`() {
        val doc = BackupPayloadReader.parseDocument(text("03-valid-with-extensions.json"))
        val envelope = (doc as SettingsBackupDocument.SharedEnvelope).envelope

        assertEquals(listOf("fms-web"), envelope.skippedOtherProductExtensions)
        assertTrue(envelope.ownExtensionPreferences.isEmpty())

        val result = SharedSettingsMapper.applySharedSettings(
            envelope.settings,
            AppSettings.DEFAULTS,
            currentLanguage = "en",
            mode = SettingsRestoreMode.MERGE
        )
        assertEquals("LIGHT", result.settings.colorTheme)
        assertTrue(result.settings.defaultGridMode)
    }

    @Test
    fun `vector 04 merge applies explicit defaults over differing local values`() {
        val doc = BackupPayloadReader.parseDocument(text("04-merge-explicit-defaults.json"))
        val envelope = (doc as SettingsBackupDocument.SharedEnvelope).envelope

        val local = AppSettings.DEFAULTS.copy(
            colorTheme = "DARK",
            goToNextAfterCopy = false,
            slideshowInterval = LOCAL_SLIDESHOW_SEC,
            showHiddenFiles = true
        )
        val result = SharedSettingsMapper.applySharedSettings(
            envelope.settings,
            local,
            currentLanguage = "en",
            mode = SettingsRestoreMode.MERGE
        )
        assertEquals("AUTO", result.settings.colorTheme)
        assertTrue(result.settings.goToNextAfterCopy)
        assertEquals(DEFAULT_SLIDESHOW_SEC, result.settings.slideshowInterval)
        assertTrue(result.settings.showHiddenFiles)
    }

    @Test
    fun `vector 05 forward compat accepts minor 1_1 unknown producer and skips unknown keys and enums`() {
        val doc = BackupPayloadReader.parseDocument(text("05-forward-compat-minor-unknowns.json"))
        val envelope = (doc as SettingsBackupDocument.SharedEnvelope).envelope

        assertEquals(1, envelope.versionMajor)
        assertEquals(1, envelope.versionMinor)
        assertEquals("fms-tv", envelope.producer)
        assertEquals(listOf("futureMeta"), envelope.unknownTopLevelKeys)
        assertEquals(listOf("future.flag"), envelope.unknownSettingsKeys)
        assertEquals(listOf("playback.endAction"), envelope.unsupportedSettingsKeys)

        val result = SharedSettingsMapper.applySharedSettings(
            envelope.settings,
            AppSettings.DEFAULTS,
            currentLanguage = "en",
            mode = SettingsRestoreMode.MERGE
        )
        assertEquals("DARK", result.settings.colorTheme)
    }

    @Test
    fun `vectors 06 to 09 and 11 reject invalid envelopes without mutation`() {
        assertEquals(
            SettingsRestoreFailure.NEWER_VERSION,
            failureReason { BackupPayloadReader.parseDocument(text("06-reject-higher-major.json")) }
        )
        listOf(
            "07-reject-duplicate-key.json",
            "08-reject-invalid-type.json",
            "09-reject-over-depth.json",
            "11-reject-malformed.txt"
        ).forEach { file ->
            assertEquals(
                file,
                SettingsRestoreFailure.FILE_DAMAGED,
                failureReason { BackupPayloadReader.parseDocument(text(file)) }
            )
        }
    }

    @Test
    fun `vector 10 hostile nested secrets are stripped and ignored`() {
        val doc = BackupPayloadReader.parseDocument(text("10-hostile-nested-secrets.json"))
        val envelope = (doc as SettingsBackupDocument.SharedEnvelope).envelope

        assertTrue("password" in envelope.unknownTopLevelKeys)
        assertTrue("password" in envelope.unknownSettingsKeys)
        assertTrue("token" in envelope.unknownSettingsKeys)
        assertEquals(listOf("fms-web"), envelope.skippedOtherProductExtensions)
        assertTrue(envelope.ownExtensionPreferences.isEmpty())

        val result = SharedSettingsMapper.applySharedSettings(
            envelope.settings,
            AppSettings.DEFAULTS,
            currentLanguage = "en",
            mode = SettingsRestoreMode.MERGE
        )
        assertEquals("uk", result.language)
    }

    @Test
    fun `vector 12 programmatic oversized input exceeding 1 MiB is rejected`() {
        val oversizedBytes = ByteArray(SharedSettingsKeyRegistry.MAX_BACKUP_BYTES + 1) { ' '.code.toByte() }
        assertEquals(
            SettingsRestoreFailure.FILE_TOO_LARGE,
            failureReason { SharedSettingsBackupCodec.decodeUtf8Strict(oversizedBytes) }
        )
        assertEquals(
            SettingsRestoreFailure.FILE_TOO_LARGE,
            failureReason { BackupPayloadReader.readText(oversizedBytes.inputStream()) }
        )
    }

    @Test
    fun `utf8 bom is accepted on read invalid utf8 is rejected and encoder writes bom-free utf8`() {
        val minimal = bytes("01-valid-minimal.json")
        val withBom = byteArrayOf(BOM_0, BOM_1, BOM_2) + minimal
        val decoded = SharedSettingsBackupCodec.decodeUtf8Strict(withBom)
        assertTrue(BackupPayloadReader.parseDocument(decoded) is SettingsBackupDocument.SharedEnvelope)

        val invalidUtf8 = byteArrayOf(INVALID_UTF8_0, INVALID_UTF8_1)
        assertEquals(
            SettingsRestoreFailure.FILE_DAMAGED,
            failureReason { SharedSettingsBackupCodec.decodeUtf8Strict(invalidUtf8) }
        )

        val encodedBytes = SharedSettingsBackupCodec.encode(
            settings = AppSettings.DEFAULTS,
            language = "en",
            ownExtensionPreferences = emptyList()
        ).toByteArray(Charsets.UTF_8)
        assertEquals('{'.code.toByte(), encodedBytes[0])
    }

    @Test
    fun `unicode escaped duplicate keys are rejected`() {
        val json = """
            {
              "format":"sza-settings-backup",
              "version":{"major":1,"minor":0},
              "producer":"fms-a",
              "settings":{"ui.theme":"dark","ui\u002etheme":"light"}
            }
        """.trimIndent()
        assertEquals(
            SettingsRestoreFailure.FILE_DAMAGED,
            failureReason { BackupPayloadReader.parseDocument(json) }
        )
    }

    @Test
    fun `unknown enum token keeps local in merge and falls back to default in replace`() {
        val json = """
            {
              "format":"sza-settings-backup",
              "version":{"major":1,"minor":0},
              "producer":"fms-a",
              "settings":{"ui.theme":"neon"}
            }
        """.trimIndent()
        val envelope = (BackupPayloadReader.parseDocument(json) as SettingsBackupDocument.SharedEnvelope).envelope
        assertEquals(listOf("ui.theme"), envelope.unknownEnumKeys)

        val local = AppSettings.DEFAULTS.copy(colorTheme = "DARK")
        val merge = SharedSettingsMapper.applySharedSettings(
            envelope.settings,
            local,
            currentLanguage = "en",
            mode = SettingsRestoreMode.MERGE
        )
        assertEquals("DARK", merge.settings.colorTheme)
        assertEquals(listOf("ui.theme"), merge.unknownEnumKeys)

        val replace = SharedSettingsMapper.applySharedSettings(
            envelope.settings,
            local,
            currentLanguage = "en",
            mode = SettingsRestoreMode.REPLACE
        )
        assertEquals("AUTO", replace.settings.colorTheme)
        assertEquals(listOf("ui.theme"), replace.unknownEnumKeys)
    }

    @Test
    fun `out of range numeric values clamp cleanly and disclose`() {
        val json = """
            {
              "format":"sza-settings-backup",
              "version":{"major":1,"minor":0},
              "producer":"fms-a",
              "settings":{"slideshow.intervalSec":9999,"playback.controlsAutoHideSec":0}
            }
        """.trimIndent()
        val envelope = (BackupPayloadReader.parseDocument(json) as SettingsBackupDocument.SharedEnvelope).envelope
        val result = SharedSettingsMapper.applySharedSettings(
            envelope.settings,
            AppSettings.DEFAULTS,
            currentLanguage = "en",
            mode = SettingsRestoreMode.MERGE
        )
        assertEquals(SharedSettingsKeyRegistry.SLIDESHOW_MAX_SEC, result.settings.slideshowInterval)
        assertEquals(SharedSettingsKeyRegistry.CONTROLS_HIDE_MIN_SEC, result.settings.playerPanelAutoHideSeconds)
        assertTrue("slideshow.intervalSec" in result.degradedOrClampedKeys)
        assertTrue("playback.controlsAutoHideSec" in result.degradedOrClampedKeys)
    }

    @Test
    fun `round trip encode and decode excludes secrets and local-only keys`() {
        val candidateExtensions = listOf(
            BackupPreference("enable_calculator", "B", "true"),
            BackupPreference("default_password", "S", "secret"),
            BackupPreference("last_selected_local_folder", "S", "content://local"),
            BackupPreference("screen_recording_disclosure_accepted", "B", "true"),
            BackupPreference("sftp_server_port", "I", "2222"),
            BackupPreference("video_snapshot_resource_id", "L", "42")
        )
        val encoded = SharedSettingsBackupCodec.encode(
            settings = AppSettings.DEFAULTS.copy(defaultGridMode = true, showHiddenFiles = true),
            language = "uk",
            ownExtensionPreferences = candidateExtensions,
            appVersionName = "2.50.0.0"
        )
        val doc = BackupPayloadReader.parseDocument(encoded) as SettingsBackupDocument.SharedEnvelope
        assertFalse(BackupSettingsKeys.isAllowed("last_selected_local_folder"))
        assertFalse(BackupSettingsKeys.isAllowed("screen_recording_disclosure_accepted"))
        assertEquals(listOf("enable_calculator"), doc.envelope.ownExtensionPreferences.map { it.key })

        val applied = SharedSettingsMapper.applySharedSettings(
            doc.envelope.settings,
            AppSettings.DEFAULTS,
            currentLanguage = "en",
            mode = SettingsRestoreMode.REPLACE
        )
        assertEquals("uk", applied.language)
        assertTrue(applied.settings.defaultGridMode)
        assertTrue(applied.settings.showHiddenFiles)
    }

    @Test
    fun `explicit legacy adapter accepts integer version and rejects unlabeled or foreign formats`() {
        val legacyJson = """{"version":9,"settings":{"language":"ru"}}"""
        assertTrue(BackupPayloadReader.parseDocument(legacyJson) is SettingsBackupDocument.LegacyNative)

        val foreignFormat = """{"format":"fms-web-settings-backup","version":{"major":1,"minor":0},"settings":{}}"""
        assertEquals(
            SettingsRestoreFailure.FILE_DAMAGED,
            failureReason { BackupPayloadReader.parseDocument(foreignFormat) }
        )

        val unlabeled = """{"settings":{"ui.language":"en"}}"""
        assertEquals(
            SettingsRestoreFailure.FILE_DAMAGED,
            failureReason { BackupPayloadReader.parseDocument(unlabeled) }
        )
    }

    private fun failureReason(block: () -> Unit): SettingsRestoreFailure? =
        (runCatching(block).exceptionOrNull() as? SettingsRestoreException)?.reason

    private fun text(file: String): String = String(bytes(file), Charsets.UTF_8)

    private fun bytes(file: String): ByteArray =
        requireNotNull(javaClass.classLoader?.getResource("$DIRECTORY/$file")) {
            "missing test resource $DIRECTORY/$file"
        }.readBytes()

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        const val DIRECTORY = "settings-backup/sza-settings-backup-v1"
        const val PROVENANCE_FILE = "PROVENANCE.txt"
        const val MANIFEST_FILE = "manifest.json"
        const val SHARED_KEY_COUNT = 41
        const val SUPPORTED_KEY_COUNT = 39
        const val SLIDESHOW_SEC_15 = 15
        const val LOCAL_SLIDESHOW_SEC = 45
        const val DEFAULT_SLIDESHOW_SEC = 10
        const val CONTROLS_HIDE_5 = 5
        const val CACHE_MB_512 = 512
        const val BOM_0 = 0xEF.toByte()
        const val BOM_1 = 0xBB.toByte()
        const val BOM_2 = 0xBF.toByte()
        const val INVALID_UTF8_0 = 0xFF.toByte()
        const val INVALID_UTF8_1 = 0xFE.toByte()
        val HASH_LINE = Regex("([0-9a-f]{64})\\s+(\\S+)")
        val VECTOR_FILES = listOf(
            "01-valid-minimal.json",
            "02-valid-full-shared.json",
            "03-valid-with-extensions.json",
            "04-merge-explicit-defaults.json",
            "05-forward-compat-minor-unknowns.json",
            "06-reject-higher-major.json",
            "07-reject-duplicate-key.json",
            "08-reject-invalid-type.json",
            "09-reject-over-depth.json",
            "10-hostile-nested-secrets.json",
            "11-reject-malformed.txt"
        )
    }
}
