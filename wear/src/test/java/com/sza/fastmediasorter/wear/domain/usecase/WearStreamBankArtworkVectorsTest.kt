package com.sza.fastmediasorter.wear.domain.usecase

import com.google.gson.JsonParser
import com.sza.fastmediasorter.wear.data.repository.WearStreamCatalogCsvParser
import com.sza.fastmediasorter.wear.ui.streams.WearFaviconAtlasSlicer
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.security.MessageDigest

/**
 * STREAM-BANK items AE and AF: the watch replays the artwork vectors of the one surface it reads, the
 * favicon atlas of the catalog archive, and records every other published vector as not applicable with
 * its reason. The resources are the copy vendored under app_v2's test resources, which this module
 * mounts whole; re-vendor them from the catalog, never edit them here.
 */
class WearStreamBankArtworkVectorsTest {

    @Test
    fun `the vendored vectors match their provenance record`() {
        val recorded = text("PROVENANCE.txt").lineSequence()
            .map { it.trim().split(' ') }
            .filter { it.size == PROVENANCE_ROW_FIELDS && it[0] == "sha256" }
            .associate { it[1] to it[2] }

        assertEquals(vectorNames() + INDEX_FILE, recorded.keys)
        recorded.forEach { (name, digest) ->
            assertEquals("$name differs from PROVENANCE.txt - re-vendor it", digest, sha256(bytes(name)))
        }
    }

    @Test
    fun `every published vector is replayed or recorded as not applicable`() {
        assertEquals(emptySet<String>(), REPLAYED.intersect(NOT_APPLICABLE.keys))
        assertEquals(vectorNames(), REPLAYED + NOT_APPLICABLE.keys)
    }

    @Test
    fun `an over-cap favicon sheet is dropped and the catalog rows are kept`() {
        val archive = ByteArrayInputStream(bytes(OVER_CAP_CATALOG))

        val payload = requireNotNull(importer().extractCatalog(archive))

        assertNull(payload.atlasPng)
        val row = WearStreamCatalogCsvParser().parse(payload.csv).single()
        assertEquals(VALID_URL, row.url)
        assertEquals(0, row.faviconIndex)
    }

    // The watch builds its favicon sidecar from the CSV column, so the vector's indices travel that way.
    @Test
    fun `stale, negative and Int MAX favicon indices degrade to no tile and index 0 stays valid`() {
        val stale = JsonParser.parseString(text(STALE_COORDS)).asJsonObject
        val csv = buildString {
            appendLine("url,name,favicon_index")
            stale.entrySet().forEach { appendLine("${it.key},${it.key},${it.value.asInt}") }
        }
        val slicer = WearFaviconAtlasSlicer { null }

        val shown = WearStreamCatalogCsvParser().parse(csv).filter { row ->
            row.faviconIndex?.let { slicer.isInBounds(it, ATLAS_ROW_WIDTH, WearFaviconAtlasSlicer.TILE) } == true
        }

        assertEquals(listOf(VALID_URL), shown.map { it.url })
    }

    private fun importer() = ImportWearStreamCatalogUseCase(
        okHttpClient = mockk(relaxed = true),
        parser = WearStreamCatalogCsvParser(),
        classifier = mockk(relaxed = true),
        repository = mockk(relaxed = true),
        faviconAtlasStore = mockk(relaxed = true),
        collectionsParser = mockk(relaxed = true),
        collectionRepository = mockk(relaxed = true),
        requestWearTileRefreshUseCase = mockk(relaxed = true),
    )

    private fun vectorNames(): Set<String> =
        JsonParser.parseString(text(INDEX_FILE)).asJsonObject
            .getAsJsonArray("vectors")
            .map { it.asJsonObject.get("file").asString }
            .toSet()

    private fun text(name: String): String = String(bytes(name), Charsets.UTF_8)

    private fun bytes(name: String): ByteArray =
        requireNotNull(javaClass.classLoader?.getResourceAsStream("$ROOT/$name")) { "missing vector $name" }
            .use { it.readBytes() }

    private fun sha256(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    private companion object {
        const val ROOT = "stream-bank-artwork"
        const val INDEX_FILE = "vectors.json"
        const val PROVENANCE_ROW_FIELDS = 3
        const val OVER_CAP_CATALOG = "catalog-sheet-over-cap.zip"
        const val STALE_COORDS = "coords-stale-index.json"
        const val VALID_URL = "https://vector.example/radio-a"
        const val ATLAS_ROW_WIDTH = WearFaviconAtlasSlicer.COLS * WearFaviconAtlasSlicer.TILE

        const val NO_MANIFEST = "the watch reads no artwork manifest"
        const val NO_LOGO = "the watch has no stream-logo reader"
        const val NO_PREVIEW = "the watch has no channel-preview reader"
        const val NO_PACK = "the watch has no tile-pack reader"

        val REPLAYED = setOf(OVER_CAP_CATALOG, STALE_COORDS)

        val NOT_APPLICABLE = mapOf(
            "manifest-valid.json" to NO_MANIFEST,
            "manifest-unparseable.json" to NO_MANIFEST,
            "manifest-higher-schema.json" to NO_MANIFEST,
            "manifest-unknown-set.json" to NO_MANIFEST,
            "manifest-over-cap.json" to NO_MANIFEST,
            "stream-logo-tiles-valid.zip" to NO_LOGO,
            "stream-logo-coords-valid.json" to NO_LOGO,
            "stream-logo-sheet-valid.webp" to NO_LOGO,
            "sheet-over-cap-logo.webp.zip" to NO_LOGO,
            "channel-preview-tiles-valid.zip" to NO_PREVIEW,
            "channel-preview-coords-valid.json" to NO_PREVIEW,
            "channel-preview-sheet-valid.webp" to NO_PREVIEW,
            "tile-pack-non-decimal-entry.zip" to NO_PACK,
            "tile-pack-truncated.zip" to NO_PACK,
        )
    }
}
