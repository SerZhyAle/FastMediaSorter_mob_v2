package com.sza.fastmediasorter.data.streams

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import com.sza.fastmediasorter.core.streams.FaviconAtlasSlicer
import com.sza.fastmediasorter.data.delivery.ArtworkManifestClient
import com.sza.fastmediasorter.data.delivery.PayloadIntegrityVerifier
import com.sza.fastmediasorter.data.repository.StreamCatalogCsvParser
import com.sza.fastmediasorter.data.repository.StreamCollectionsJsonParser
import com.sza.fastmediasorter.data.repository.streams.ChannelPreviewAtlasStore
import com.sza.fastmediasorter.data.repository.streams.FaviconAtlasStore
import com.sza.fastmediasorter.data.repository.streams.StreamLogoAtlasStore
import com.sza.fastmediasorter.domain.delivery.ArtworkManifest
import com.sza.fastmediasorter.domain.delivery.ArtworkManifestSet
import com.sza.fastmediasorter.domain.delivery.DeliverableSet
import com.sza.fastmediasorter.domain.delivery.PayloadFile
import com.sza.fastmediasorter.domain.usecase.streams.ImportStreamCatalogUseCase
import com.sza.fastmediasorter.ui.streams.ChannelPreviewAtlasSlicer
import com.sza.fastmediasorter.ui.streams.StreamLogoAtlasSlicer
import com.sza.fastmediasorter.ui.streams.StreamTilePackReader
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * STREAM-BANK items AE and AF: the phone replays the catalog's artwork vectors for every surface it
 * reads - the manifest (rule 12), the channel-preview and stream-logo tile packs, sidecars and fallback
 * sheets (rules 8 and 9) and the over-cap favicon and logo sheets. The resources are a byte-identical
 * copy of `stream-catalog/vectors/artwork/`; re-vendor them from the catalog, never edit them here.
 */
// Native graphics: the tiles and sheets are real WebP, and the legacy shadow would invent their size.
// Robolectric also supplies a real org.json, which the manifest and sidecar readers need.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StreamBankArtworkVectorsTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val context = RuntimeEnvironment.getApplication()
    private val manifestClient = ArtworkManifestClient(OkHttpClient())

    @Test
    fun `the vendored vectors match their provenance record`() {
        val recorded = provenance()

        assertEquals(vectorNames() + INDEX_FILE, recorded.keys)
        recorded.forEach { (name, digest) ->
            assertEquals("$name differs from PROVENANCE.txt - re-vendor it", digest, sha256(bytes(name)))
        }
    }

    @Test
    fun `every published vector is replayed here`() {
        assertEquals(REPLAYED, vectorNames())
    }

    @Test
    fun `a valid manifest yields both sets stamped with their tile packs`() {
        val manifest = requireNotNull(manifestClient.parse(text("manifest-valid.json")))

        assertEquals(
            setOf(DeliverableSet.CHANNEL_PREVIEW_ATLAS, DeliverableSet.STREAM_LOGO_ATLAS),
            manifest.sets.keys
        )
        assertStamp(manifest.sets[DeliverableSet.CHANNEL_PREVIEW_ATLAS], PREVIEW_PACK, PREVIEW_COORDS)
        assertStamp(manifest.sets[DeliverableSet.STREAM_LOGO_ATLAS], LOGO_PACK, LOGO_COORDS)
    }

    @Test
    fun `an unparseable or higher-schema manifest reads as nothing new`() {
        assertNull(manifestClient.parse(text("manifest-unparseable.json")))
        assertNull(manifestClient.parse(text("manifest-higher-schema.json")))
    }

    @Test
    fun `an unknown manifest set is ignored and the known one survives`() {
        val manifest = requireNotNull(manifestClient.parse(text("manifest-unknown-set.json")))

        assertEquals(setOf(DeliverableSet.STREAM_LOGO_ATLAS), manifest.sets.keys)
        assertStamp(manifest.sets[DeliverableSet.STREAM_LOGO_ATLAS], LOGO_PACK, LOGO_COORDS)
    }

    @Test
    fun `a file declared over the download ceiling is dropped on read`() {
        val sets = JSONObject(text("manifest-over-cap.json")).getJSONObject("sets")

        for (name in listOf(ArtworkManifest.SET_CHANNEL_PREVIEW, ArtworkManifest.SET_STREAM_LOGO)) {
            val declared = sets.getJSONObject(name).getJSONArray("files").getJSONObject(0).getLong("size")
            val staged = folder.newFile("$name.zip")
            RandomAccessFile(staged, "rw").use { it.setLength(declared) }

            assertTrue(declared > PayloadIntegrityVerifier.MAX_UNVERIFIED_RESOURCE_BYTES)
            assertTrue(verify(staged) is PayloadIntegrityVerifier.Result.Failed)
        }
    }

    @Test
    fun `the valid logo pack verifies and decodes every tile`() = runTest {
        assertPack(LOGO_PACK, LOGO_TILES, StreamLogoAtlasSlicer.TILE_W, StreamLogoAtlasSlicer.TILE_H)
    }

    @Test
    fun `the valid preview pack verifies and decodes every tile`() = runTest {
        assertPack(PREVIEW_PACK, PREVIEW_TILES, ChannelPreviewAtlasSlicer.TILE_W, ChannelPreviewAtlasSlicer.TILE_H)
    }

    @Test
    fun `a pack with a non-decimal entry or a truncated archive is refused`() = runTest {
        assertTrue(verify(copy("tile-pack-non-decimal-entry.zip")) is PayloadIntegrityVerifier.Result.Failed)

        val truncated = copy("tile-pack-truncated.zip")

        assertTrue(verify(truncated) is PayloadIntegrityVerifier.Result.Failed)
        withReader(truncated) { assertNull(it.tile(0)) }
    }

    @Test
    fun `the valid sidecars map every url to a tile the matching pack holds`() = runTest {
        installSidecar(LOGO_SET, LOGO_SIDECAR, LOGO_COORDS)
        installSidecar(PREVIEW_SET, PREVIEW_SIDECAR, PREVIEW_COORDS)

        val logos = StreamLogoAtlasStore(context).coords()
        val previews = ChannelPreviewAtlasStore(context).coords()

        assertEquals(mapOf("$HOST/radio-a" to 0, "$HOST/radio-b" to 1, "$HOST/radio-c" to 2), logos)
        assertEquals(mapOf("$HOST/tv-a.m3u8" to 0, "$HOST/tv-b.m3u8" to 1), previews)
        withReader(copy(LOGO_PACK)) { reader -> logos.values.forEach { assertNotNull(reader.tile(it)) } }
        withReader(copy(PREVIEW_PACK)) { reader -> previews.values.forEach { assertNotNull(reader.tile(it)) } }
    }

    @Test
    fun `stale, negative and Int MAX indices degrade to no tile and index 0 stays valid`() = runTest {
        installSidecar(LOGO_SET, LOGO_SIDECAR, STALE_COORDS)
        installSidecar(PREVIEW_SET, PREVIEW_SIDECAR, STALE_COORDS)
        File(context.filesDir, "streams").apply { mkdirs() }
            .resolve("favicon-coords.json")
            .writeBytes(bytes(STALE_COORDS))

        val coords = StreamLogoAtlasStore(context).coords()
        assertEquals(coords, ChannelPreviewAtlasStore(context).coords())
        assertEquals(coords, FaviconAtlasStore(context).coords())
        assertEquals(setOf(0, PAST_END_INDEX, -1, Int.MAX_VALUE), coords.values.toSet())

        val logoSheet = decodeSheet(LOGO_SHEET)
        val previewSheet = decodeSheet(PREVIEW_SHEET)
        val logoSlicer = StreamLogoAtlasSlicer({ null })
        val previewSlicer = ChannelPreviewAtlasSlicer({ null })
        withReader(copy(LOGO_PACK)) { reader ->
            for (index in coords.values) {
                val valid = index == 0
                assertEquals(valid, reader.tile(index) != null)
                assertEquals(valid, logoSlicer.isInBounds(index, logoSheet.width, logoSheet.height))
                assertEquals(valid, previewSlicer.isInBounds(index, previewSheet.width, previewSheet.height))
                assertEquals(valid, FaviconAtlasSlicer.inBoundsOf(index, FAVICON_ROW_WIDTH, FaviconAtlasSlicer.TILE))
            }
        }
    }

    @Test
    fun `the logo fallback sheet decodes and every sidecar index lands inside it`() {
        val slicer = StreamLogoAtlasSlicer({ null })
        val sheet = decodeSheet(LOGO_SHEET)

        assertEquals(StreamLogoAtlasSlicer.COLS * StreamLogoAtlasSlicer.TILE_W, sheet.width)
        assertEquals(StreamLogoAtlasSlicer.TILE_H, sheet.height)
        for (index in sidecarIndices(LOGO_COORDS)) {
            assertTrue(slicer.isInBounds(index, sheet.width, sheet.height))
            assertCrops(sheet, slicer.rectFor(index))
        }
        assertFalse(slicer.isInBounds(StreamLogoAtlasSlicer.COLS, sheet.width, sheet.height))
        assertTrue(slicer.isWithinByteCeiling(bytes(LOGO_SHEET).size.toLong()))
    }

    @Test
    fun `the preview fallback sheet decodes and every sidecar index lands inside it`() {
        val slicer = ChannelPreviewAtlasSlicer({ null })
        val sheet = decodeSheet(PREVIEW_SHEET)

        assertEquals(ChannelPreviewAtlasSlicer.COLS * ChannelPreviewAtlasSlicer.TILE_W, sheet.width)
        assertEquals(ChannelPreviewAtlasSlicer.TILE_H, sheet.height)
        for (index in sidecarIndices(PREVIEW_COORDS)) {
            assertTrue(slicer.isInBounds(index, sheet.width, sheet.height))
            assertCrops(sheet, slicer.rectFor(index))
        }
        assertFalse(slicer.isInBounds(ChannelPreviewAtlasSlicer.COLS, sheet.width, sheet.height))
    }

    @Test
    fun `an over-cap favicon sheet is dropped and the catalog rows are kept`() = runTest {
        val archive = ByteArrayInputStream(bytes("catalog-sheet-over-cap.zip"))

        val payload = requireNotNull(importer().extractCatalog(archive))

        assertNull(payload.atlasPng)
        val row = StreamCatalogCsvParser().parse(payload.csv).single()
        assertEquals("$HOST/radio-a", row.url)
        assertEquals(0, row.faviconIndex)
    }

    @Test
    fun `an over-cap logo sheet is refused before it is opened`() = runTest {
        val sheet = folder.newFile("stream-logo-atlas.webp")
        ZipInputStream(ByteArrayInputStream(bytes("sheet-over-cap-logo.webp.zip"))).use { zip ->
            assertNotNull(zip.nextEntry)
            sheet.outputStream().use { zip.copyTo(it) }
        }
        val slicer = StreamLogoAtlasSlicer({ sheet })

        assertFalse(slicer.isWithinByteCeiling(sheet.length()))
        assertNull(slicer.tileFor(0))
    }

    private fun assertStamp(set: ArtworkManifestSet?, pack: String, coords: String) {
        requireNotNull(set)
        assertEquals(sha256(bytes(pack)), set.stamp)
        assertEquals((bytes(pack).size + bytes(coords).size).toLong(), set.totalBytes)
    }

    private suspend fun assertPack(name: String, tiles: Int, width: Int, height: Int) {
        val pack = copy(name)

        assertEquals(PayloadIntegrityVerifier.Result.Verified, verify(pack))
        withReader(pack) { reader ->
            for (index in 0 until tiles) {
                val tile = requireNotNull(reader.tile(index)) { "$name tile $index did not decode" }
                assertEquals(width, tile.width)
                assertEquals(height, tile.height)
            }
            assertNull(reader.tile(tiles))
        }
    }

    private fun assertCrops(sheet: Bitmap, rect: Rect) {
        val tile = Bitmap.createBitmap(sheet, rect.left, rect.top, rect.width(), rect.height())
        assertEquals(rect.width(), tile.width)
        assertEquals(rect.height(), tile.height)
    }

    private suspend fun withReader(pack: File, block: suspend (StreamTilePackReader) -> Unit) {
        val reader = StreamTilePackReader({ pack }, READER_CACHE_BYTES)
        try {
            block(reader)
        } finally {
            // Closes the archive handle, which would otherwise keep the temporary folder undeletable.
            reader.invalidate()
        }
    }

    // A blank pinned hash is how the artwork payloads are verified: size bounds plus the pack structure.
    private fun verify(file: File): PayloadIntegrityVerifier.Result = PayloadIntegrityVerifier().verify(
        file,
        PayloadFile(fileName = file.name, sources = emptyList(), sha256 = "", minSize = 0L)
    )

    private fun installSidecar(set: String, target: String, vector: String) {
        val dir = File(File(context.filesDir, "delivery"), set).apply { mkdirs() }
        File(dir, target).writeBytes(bytes(vector))
    }

    private fun importer() = ImportStreamCatalogUseCase(
        okHttpClient = OkHttpClient(),
        parser = StreamCatalogCsvParser(),
        facetNormalizer = StreamCatalogFacetNormalizer(),
        classifier = mockk(relaxed = true),
        repository = mockk(relaxed = true),
        faviconAtlasStore = mockk(relaxed = true),
        networkContextAnalyzer = mockk(relaxed = true),
        collectionsParser = StreamCollectionsJsonParser(),
        collectionRepository = mockk(relaxed = true),
        sessionStore = mockk(relaxed = true),
    )

    private fun copy(name: String): File = folder.newFile(name).apply { writeBytes(bytes(name)) }

    private fun decodeSheet(name: String): Bitmap {
        val data = bytes(name)
        return requireNotNull(BitmapFactory.decodeByteArray(data, 0, data.size)) { "$name did not decode" }
    }

    private fun sidecarIndices(name: String): List<Int> {
        val map = JSONObject(text(name))
        return map.keys().asSequence().map { map.getInt(it) }.toList()
    }

    private fun vectorNames(): Set<String> {
        val rows = JSONObject(text(INDEX_FILE)).getJSONArray("vectors")
        return (0 until rows.length()).map { rows.getJSONObject(it).getString("file") }.toSet()
    }

    private fun provenance(): Map<String, String> = text("PROVENANCE.txt").lineSequence()
        .map { it.trim().split(' ') }
        .filter { it.size == PROVENANCE_ROW_FIELDS && it[0] == "sha256" }
        .associate { it[1] to it[2] }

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
        const val HOST = "https://vector.example"

        const val LOGO_PACK = "stream-logo-tiles-valid.zip"
        const val LOGO_COORDS = "stream-logo-coords-valid.json"
        const val LOGO_SHEET = "stream-logo-sheet-valid.webp"
        const val PREVIEW_PACK = "channel-preview-tiles-valid.zip"
        const val PREVIEW_COORDS = "channel-preview-coords-valid.json"
        const val PREVIEW_SHEET = "channel-preview-sheet-valid.webp"
        const val STALE_COORDS = "coords-stale-index.json"

        const val LOGO_SET = "STREAM_LOGO_ATLAS"
        const val LOGO_SIDECAR = "stream-logo-coords.json"
        const val PREVIEW_SET = "CHANNEL_PREVIEW_ATLAS"
        const val PREVIEW_SIDECAR = "channel-preview-coords.json"

        const val LOGO_TILES = 3
        const val PREVIEW_TILES = 2
        const val PAST_END_INDEX = 9999
        const val FAVICON_ROW_WIDTH = FaviconAtlasSlicer.COLS * FaviconAtlasSlicer.TILE
        const val READER_CACHE_BYTES = 4 * 1024 * 1024

        val REPLAYED = setOf(
            "manifest-valid.json",
            "manifest-unparseable.json",
            "manifest-higher-schema.json",
            "manifest-unknown-set.json",
            "manifest-over-cap.json",
            LOGO_PACK,
            PREVIEW_PACK,
            "tile-pack-non-decimal-entry.zip",
            "tile-pack-truncated.zip",
            LOGO_COORDS,
            PREVIEW_COORDS,
            STALE_COORDS,
            LOGO_SHEET,
            PREVIEW_SHEET,
            "catalog-sheet-over-cap.zip",
            "sheet-over-cap-logo.webp.zip",
        )
    }
}
