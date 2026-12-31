package com.sza.fastmediasorter.core.logging

import android.content.Context
import com.google.gson.JsonParser
import com.sza.core.diagnostics.DiagnosticBounds
import com.sza.core.diagnostics.DiagnosticReportBuilder
import com.sza.fastmediasorter.core.security.PrivateDiagnosticValues
import com.sza.fastmediasorter.core.security.SecretMasker
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile
import com.sza.core.diagnostics.DiagnosticArchive as CoreDiagnosticArchive

/**
 * FMSAND-6057: conformance and parity tests verifying `app_v2` adoption of
 * `com.sza.core:core-diagnostics` under `DIAGNOSTIC-REPORT` 0.17.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DiagnosticReportAdoptionTest {

    private val context: Context = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        PrivateDiagnosticValues.clear()
        context.cacheDir.listFiles { file -> DiagnosticArchive.isArchiveName(file.name) }
            ?.forEach { it.delete() }
        LoggingHelper.getLogsDirectory(context).listFiles()?.forEach { it.delete() }
    }

    @After
    fun tearDown() {
        PrivateDiagnosticValues.clear()
    }

    @Test
    fun `vendored reference fixtures match provenance checksums`() {
        val provenance = readResourceText("diagnostic-report/PROVENANCE.txt")
        val rows = provenance.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("sha256 ") }
            .toList()
        assertEquals(EXPECTED_PROVENANCE_ROWS, rows.size)
        for (row in rows) {
            val parts = row.split(Regex("\\s+"))
            assertEquals("Malformed provenance row: $row", PROVENANCE_COLUMNS, parts.size)
            val bytes = readResourceBytes("diagnostic-report/${parts[1]}")
            assertEquals("SHA-256 drift for ${parts[1]}", parts[2], sha256Hex(bytes))
        }
    }

    @Test
    fun `redaction lines reference cases pass through SecretMasker`() {
        val root = JsonParser.parseString(readResourceText("diagnostic-report/redaction-lines.json")).asJsonObject
        val cases = root.getAsJsonArray("cases")
        assertTrue(cases.size() > 0)

        for (rawCase in cases) {
            val obj = rawCase.asJsonObject
            val id = obj.get("id").asString
            val input = obj.get("input").asString
            val secrets = obj.getAsJsonArray("secrets").map { it.asString }
            val keep = obj.getAsJsonArray("keep").map { it.asString }

            val output = SecretMasker.sanitize(input)
            for (secret in secrets) {
                assertFalse("Case '$id' leaked '$secret': $output", output.contains(secret))
            }
            val droppedWhole = secrets.isNotEmpty() &&
                (output.endsWith(SecretMasker.REDACTED) || output.startsWith("[Diag]"))
            if (!droppedWhole) {
                for (kept in keep) {
                    assertTrue("Case '$id' dropped '$kept': $output", output.contains(kept))
                }
            }
            assertEquals("Case '$id' must be idempotent", output, SecretMasker.sanitize(output))
        }
    }

    @Test
    fun `structured value redaction vectors pass through SecretMasker`() {
        val lines = readResourceText("diagnostic-report/redaction-structured-value.txt")
            .lineSequence()
            .map { it.trimEnd('\r') }
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .toList()
        var index = 0
        var vectorCount = 0
        while (index < lines.size) {
            val input = lines[index].removePrefix("INPUT=")
            val expectedField = lines[index + 1].removePrefix("EXPECTED-FIELD=")
            val expectedDrop = lines[index + 2].removePrefix("EXPECTED-DROP=")
            val actual = SecretMasker.sanitize(input)
            assertTrue(
                "Mismatch for '$input': actual='$actual'",
                actual == expectedField || actual == expectedDrop,
            )
            vectorCount++
            index += STRUCTURED_VECTOR_STRIDE
        }
        assertEquals(EXPECTED_STRUCTURED_VECTORS, vectorCount)
    }

    @Test
    fun `environment text reader cases and FMS producer preserve required fields`() {
        val root = JsonParser.parseString(readResourceText("diagnostic-report/environment-text.json")).asJsonObject
        val linePattern = Regex(root.get("linePattern").asString)
        val forbiddenPatterns = root.getAsJsonArray("forbiddenPatterns").map { Regex(it.asString) }
        val readerCases = root.getAsJsonArray("readerCases")

        for (rawCase in readerCases) {
            val obj = rawCase.asJsonObject
            val id = obj.get("id").asString
            val text = obj.get("text").asString
            val expected = obj.getAsJsonObject("expected")
            val expectedSchema = expected.get("schemaVersion").asInt
            val expectedValues = expected.getAsJsonObject("values").entrySet()
                .associate { (key, value) -> key to value.asString }

            val parsed = CoreDiagnosticArchive.parseEnvironmentText(text, knownKeys = expectedValues.keys)
            assertEquals("Case '$id' schema mismatch", expectedSchema, parsed.schemaVersion)
            assertEquals("Case '$id' values mismatch", expectedValues, parsed.values)
            if (id == "unavailable-family") {
                assertNull(CoreDiagnosticArchive.parseMetricCount(parsed.values["history_entries"]))
            }
        }

        val summary = DiagnosticArchive.environmentSummary(context)
        val lines = summary.lineSequence().filter { it.isNotEmpty() }.toList()
        val keys = lines.map { it.substringBefore('=') }.toSet()
        assertEquals(EXPECTED_ENVIRONMENT_KEYS, keys)
        for (line in lines) {
            assertTrue("Line fails linePattern: $line", linePattern.matches(line))
            for (forbidden in forbiddenPatterns) {
                assertFalse("Line hits forbidden pattern ${forbidden.pattern}: $line", forbidden.containsMatchIn(line))
            }
        }
    }

    @Test
    fun `archive layout rules and host selection parity hold`() {
        val root = JsonParser.parseString(readResourceText("diagnostic-report/archive-layout.json")).asJsonObject
        val namePattern = Regex(root.get("namePattern").asString)
        val validNames = root.getAsJsonArray("validNames").map { it.asString }
        val invalidNames = root.getAsJsonArray("invalidNames").map { it.asString }
        val markerPatterns = root.getAsJsonArray("markers").associate { item ->
            val obj = item.asJsonObject
            obj.get("id").asString to Regex(obj.get("pattern").asString)
        }

        for (name in validNames) {
            assertTrue("Expected valid name: $name", namePattern.matches(name))
        }
        for (name in invalidNames) {
            assertFalse("Expected invalid name: $name", namePattern.matches(name))
        }
        assertTrue(
            markerPatterns.getValue("compacted")
                .matches(DiagnosticReportBuilder.compactedMarker(SAMPLE_DROPPED, SAMPLE_HEAD, SAMPLE_TAIL)),
        )
        assertTrue(
            markerPatterns.getValue("omitted")
                .matches(
                    DiagnosticReportBuilder.omittedMarker(
                        DiagnosticReportBuilder.OMIT_REASON_OVERSIZED_UNTRUSTED,
                        SAMPLE_SOURCE_BYTES,
                    ),
                ),
        )

        val logDir = LoggingHelper.getLogsDirectory(context).apply { mkdirs() }
        val kept = File(logDir, "watch_log_parity_kept.txt").apply {
            writeText("open http://user:s3cr3t@host.example.test/stream\n")
        }
        val dropped = File(logDir, "watch_log_parity_dropped.txt").apply { writeText("drop me\n") }
        val archive = requireNotNull(LogExportHelper.buildArchive(context, listOf(kept, dropped)))
        assertTrue("Archive name mismatch: ${archive.file.name}", namePattern.matches(archive.file.name))
        assertEquals(DiagnosticArchive.ENVIRONMENT_ENTRY, archive.entries.first().name)

        val target = File(context.cacheDir, "parity_selected.zip")
        LogExportHelper.writeSelection(archive.file, target, archive.entries.filter { it.name == dropped.name })
        ZipFile(target).use { zip ->
            assertNull(zip.getEntry(dropped.name))
            val content = zip.getInputStream(zip.getEntry(kept.name)).bufferedReader().readText()
            assertFalse(content.contains("s3cr3t"))
            val summary = zip.getInputStream(zip.getEntry(DiagnosticArchive.ENVIRONMENT_ENTRY))
                .bufferedReader().readText()
            assertTrue(summary.contains("user_excluded_files=1\n"))
        }
    }

    @Test
    fun `redaction precedes compaction for private keys and registered values`() {
        PrivateDiagnosticValues.register("secret-relay.example.net")
        val raw = buildString {
            append("-----BEGIN PRIVATE KEY-----\n")
            append("FAKEKEYBYTES_HEAD_0001\n")
            append("FAKEKEYBYTES_BODY_0002\n")
            append("-----END PRIVATE KEY-----\n")
            append("host=secret-relay.example.net ")
            append("GET https://cdn.example.test/a?token=Tok99ZZ&id=1\n")
            append("open /data/user/0/com.sza.fastmediasorter/files/a.log\n")
            append("read C:\\Users\\jdoe\\AppData\\Local\\Temp\\b.log\n")
            append("tail-token=TailSec88\n")
        }
        val sample = File(context.cacheDir, "oversized_sample.txt").apply { writeText(raw) }
        val compactOut = ByteArrayOutputStream()
        val compacted = LogExportHelper.writeBounded(
            file = sample,
            out = compactOut,
            ceilingBytes = COMPACT_CEILING_BYTES,
            headBytes = COMPACT_HEAD_BYTES,
            tailBytes = COMPACT_TAIL_BYTES,
        )
        assertTrue("Expected compacted entry", compacted)
        val compactText = compactOut.toString(Charsets.UTF_8.name())
        assertTrue(compactText.contains("[Diag] LOG COMPACTED |"))
        assertFalse(compactText.contains("FAKEKEYBYTES_HEAD_0001"))
        assertFalse(compactText.contains("FAKEKEYBYTES_BODY_0002"))
        assertFalse(compactText.contains("secret-relay.example.net"))
        assertFalse(compactText.contains("Tok99ZZ"))
        assertFalse(compactText.contains("TailSec88"))
        assertFalse(compactText.contains("jdoe"))
    }

    @Test
    fun `oversized untrusted and archive capped entries are omitted with markers`() {
        val untrustedFile = File(context.cacheDir, "untrusted_big.txt").apply {
            writeText("password=rawSecret123\n".repeat(UNTRUSTED_REPEAT_COUNT))
        }
        val untrustedZip = File(context.cacheDir, "untrusted_out.zip")
        val untrustedBounds = DiagnosticBounds(
            maxEntryBytes = UNTRUSTED_ENTRY_LIMIT,
            headBytes = SMALL_HEAD,
            tailBytes = SMALL_TAIL,
            maxUntrustedSourceBytes = UNTRUSTED_SOURCE_LIMIT,
        )
        val untrustedEntries = untrustedZip.outputStream().use { out ->
            LogExportHelper.writeArchive(
                output = out,
                files = listOf(untrustedFile),
                context = context,
                bounds = untrustedBounds,
                untrustedPredicate = { true },
            )
        }
        val untrustedState = untrustedEntries.first { it.name == untrustedFile.name }.state
        assertEquals(LogEntryState.OMITTED, untrustedState)
        ZipFile(untrustedZip).use { zip ->
            val body = zip.getInputStream(zip.getEntry(untrustedFile.name)).bufferedReader().readText()
            assertTrue(
                body.contains(
                    "[Diag] LOG OMITTED | reason=oversized_untrusted | source_bytes=${untrustedFile.length()}",
                ),
            )
            assertFalse(body.contains("rawSecret123"))
        }

        val cappedFile = File(context.cacheDir, "capped_entry.txt").apply {
            writeText("ok line=1234567890\n".repeat(CAPPED_REPEAT_COUNT))
        }
        val cappedZip = File(context.cacheDir, "capped_out.zip")
        val cappedBounds = DiagnosticBounds(
            maxEntryBytes = CAPPED_ENTRY_LIMIT,
            headBytes = SMALL_HEAD,
            tailBytes = SMALL_TAIL,
            maxArchiveContentBytes = CAPPED_ARCHIVE_LIMIT,
        )
        val cappedEntries = cappedZip.outputStream().use { out ->
            LogExportHelper.writeArchive(
                output = out,
                files = listOf(cappedFile),
                context = context,
                bounds = cappedBounds,
                untrustedPredicate = { false },
            )
        }
        assertEquals(LogEntryState.OMITTED, cappedEntries.first { it.name == cappedFile.name }.state)
        ZipFile(cappedZip).use { zip ->
            val body = zip.getInputStream(zip.getEntry(cappedFile.name)).bufferedReader().readText()
            assertTrue(body.contains("[Diag] LOG OMITTED | reason=archive_cap | source_bytes=${cappedFile.length()}"))
        }
    }

    @Test
    fun `secrets in paths and urls are redacted across maskPath and sanitize`() {
        val maskedSmb = SecretMasker.maskPath("smb://user:p@ss@host.example.test/share")
        assertEquals("smb://[REDACTED]@host.example.test/share", maskedSmb)

        val maskedRtsp = SecretMasker.sanitize("rtsp://viewer:ab/cd9Q@cam.example.test/ch1")
        assertFalse(maskedRtsp.contains("ab/cd9Q"))
        assertTrue(maskedRtsp.contains("cam.example.test"))

        val maskedXtream = SecretMasker.sanitize("http://panel.example.test/live/alice/s3cr3t/1234.ts")
        assertEquals("http://panel.example.test/live/[REDACTED]/[REDACTED]/1234.ts", maskedXtream)

        val maskedPaths = SecretMasker.sanitize(
            "/data/user/0/com.sza.fastmediasorter/files/a.log C:\\Users\\alice\\AppData\\Roaming\\cfg.json",
        )
        assertFalse(maskedPaths.contains("com.sza.fastmediasorter"))
        assertFalse(maskedPaths.contains("alice"))
        assertTrue(maskedPaths.contains(SecretMasker.APP_DATA))
    }

    private fun readResourceBytes(path: String): ByteArray {
        val stream = checkNotNull(javaClass.classLoader?.getResourceAsStream(path)) {
            "Missing test resource: $path"
        }
        return stream.use { it.readBytes() }
    }

    private fun readResourceText(path: String): String =
        readResourceBytes(path).toString(Charsets.UTF_8)

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        const val EXPECTED_PROVENANCE_ROWS = 4
        const val PROVENANCE_COLUMNS = 3
        const val STRUCTURED_VECTOR_STRIDE = 3
        const val EXPECTED_STRUCTURED_VECTORS = 3
        const val SAMPLE_DROPPED = 8_388_608L
        const val SAMPLE_HEAD = 1_048_576L
        const val SAMPLE_TAIL = 7_340_032L
        const val SAMPLE_SOURCE_BYTES = 20_971_520L
        const val COMPACT_CEILING_BYTES = 64L
        const val COMPACT_HEAD_BYTES = 16L
        const val COMPACT_TAIL_BYTES = 24L
        const val UNTRUSTED_REPEAT_COUNT = 20
        const val UNTRUSTED_ENTRY_LIMIT = 1024L
        const val UNTRUSTED_SOURCE_LIMIT = 64L
        const val CAPPED_REPEAT_COUNT = 40
        const val CAPPED_ENTRY_LIMIT = 2048L
        const val CAPPED_ARCHIVE_LIMIT = 300L
        const val SMALL_HEAD = 16L
        const val SMALL_TAIL = 16L
        val EXPECTED_ENVIRONMENT_KEYS = setOf(
            "schema_version",
            "app_id",
            "app_version",
            "app_build",
            "edition",
            "build_type",
            "os",
            "arch",
            "dpi_scale",
            "locale",
            "generated_utc",
        )
    }
}
