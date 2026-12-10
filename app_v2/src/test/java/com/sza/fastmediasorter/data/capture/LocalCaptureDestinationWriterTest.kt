package com.sza.fastmediasorter.data.capture

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.sza.fastmediasorter.data.transfer.FileExistsException
import com.sza.fastmediasorter.data.transfer.local.LocalDestinationCategory
import com.sza.fastmediasorter.data.transfer.local.LocalDestinationClassifier
import com.sza.fastmediasorter.data.transfer.local.LocalDestinationWriter
import com.sza.fastmediasorter.data.transfer.local.LocalSink
import com.sza.fastmediasorter.data.transfer.local.MediaStoreLocalDestinationWriter
import com.sza.fastmediasorter.data.transfer.openSyncedOutputStream
import com.sza.fastmediasorter.utils.SafHelper
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mock
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LocalCaptureDestinationWriterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val writer = LocalCaptureDestinationWriter(
        mock(Context::class.java),
        LocalDestinationClassifier(),
        mock(LocalDestinationWriter::class.java),
    )

    @Test
    fun `filesystem path does not select SAF`() {
        assertFalse(writer.isSafDestination("/storage/emulated/0/Movies"))
    }

    @Test
    fun `canonical content URI selects SAF`() {
        assertTrue(writer.isSafDestination("content://provider/tree/primary%3AMovies"))
    }

    @Test
    fun `malformed content URI normalizes before SAF access`() {
        assertEquals(
            "content://provider/tree/primary%3AMovies",
            writer.normalizeSafDestination("content:/provider/tree/primary%3AMovies"),
        )
    }

    @Test
    fun `file path collision gets the contract ordinal instead of overwriting`() = runTest {
        val dir = tempFolder.newFolder("dest")
        File(dir, "photo_260821_123456.jpg").writeText("existing")
        val recording = RecordingWriter()
        val collisionWriter = LocalCaptureDestinationWriter(
            mock(Context::class.java),
            PlainPathClassifier(),
            recording,
        )

        val saved = collisionWriter.writeCapture(
            tempFolder.newFile("temp.jpg"),
            dir.absolutePath,
            "photo_260821_123456.jpg",
        ).getOrThrow()

        assertEquals("photo_260821_123456 (2).jpg", saved.displayName)
        assertEquals(File(dir, "photo_260821_123456 (2).jpg").absolutePath, recording.openedPath)
    }

    @Test
    fun `existing file stays byte-identical and the capture takes ordinal 2`() = runTest {
        val dir = tempFolder.newFolder("keep")
        val existing = File(dir, BASE_NAME).apply { writeText("existing", Charsets.UTF_8) }

        val saved = fileSystemWriter(MediaStoreLocalDestinationWriter(mock(Context::class.java)))
            .writeCapture(stagedWith("new text"), dir.absolutePath, BASE_NAME)
            .getOrThrow()

        assertEquals(SECOND_NAME, saved.displayName)
        assertEquals("existing", existing.readText(Charsets.UTF_8))
        assertEquals("new text", File(dir, SECOND_NAME).readText(Charsets.UTF_8))
    }

    @Test
    fun `two same-second captures keep their own bytes under the base name and ordinal 2`() = runTest {
        val dir = tempFolder.newFolder("pair")
        val pairWriter = fileSystemWriter(BothOpensGate(MediaStoreLocalDestinationWriter(mock(Context::class.java))))

        val first = async { pairWriter.writeCapture(stagedWith("first payload"), dir.absolutePath, BASE_NAME) }
        val second = async { pairWriter.writeCapture(stagedWith("second payload"), dir.absolutePath, BASE_NAME) }
        val firstSaved = first.await().getOrThrow()
        val secondSaved = second.await().getOrThrow()

        assertEquals(setOf(BASE_NAME, SECOND_NAME), setOf(firstSaved.displayName, secondSaved.displayName))
        assertEquals("first payload", File(dir, firstSaved.displayName).readText(Charsets.UTF_8))
        assertEquals("second payload", File(dir, secondSaved.displayName).readText(Charsets.UTF_8))
    }

    @Test
    fun `a name the storage layer refuses moves the capture to the next ordinal`() = runTest {
        val dir = tempFolder.newFolder("hidden")
        val recording = RecordingWriter(refusedNames = setOf(BASE_NAME))

        val saved = fileSystemWriter(recording)
            .writeCapture(stagedWith("text"), dir.absolutePath, BASE_NAME)
            .getOrThrow()

        assertEquals(SECOND_NAME, saved.displayName)
        assertEquals(
            listOf(File(dir, BASE_NAME).absolutePath, File(dir, SECOND_NAME).absolutePath),
            recording.openedPaths,
        )
        assertTrue("a capture must never ask to overwrite", recording.overwriteFlags.none { it })
    }

    @Test
    fun `a failed commit is reported as a failure`() = runTest {
        val dir = tempFolder.newFolder("commit")

        val result = fileSystemWriter(RecordingWriter(commitFails = true))
            .writeCapture(stagedWith("text"), dir.absolutePath, BASE_NAME)

        assertTrue(result.isFailure)
    }

    @After
    fun releaseSafHelper() {
        unmockkObject(SafHelper)
        unmockkStatic(SYNCED_STREAMS_CLASS)
    }

    @Test
    fun `SAF collision probes one tree listing and takes the contract ordinal`() = runTest {
        val root = safRootWith("clip.mp4", "clip (2).mp4")
        val document = safDocument("clip (3).mp4")
        every { root.createFile("video/mp4", "clip (3).mp4") } returns document
        stubSafTree(root)
        val resolver = mockk<ContentResolver> {
            every { openSyncedOutputStream(document.uri, "w") } returns ByteArrayOutputStream()
        }

        val saved = safWriter(resolver).writeCapture(tempFolder.newFile("temp.mp4"), SAF_TREE, "clip.mp4")
            .getOrThrow()

        assertEquals("clip (3).mp4", saved.displayName)
        verify(exactly = 1) { root.listFiles() }
        verify(exactly = 0) { root.findFile(any()) }
        verify(exactly = 0) { SafHelper.getOrCreateWritableChildFile(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `SAF copy failure deletes the created document`() = runTest {
        val root = safRootWith()
        val document = safDocument("clip.mp4")
        every { root.createFile("video/mp4", "clip.mp4") } returns document
        stubSafTree(root)
        val resolver = mockk<ContentResolver> { every { openSyncedOutputStream(document.uri, "w") } returns null }

        val result = safWriter(resolver).writeCapture(tempFolder.newFile("temp.mp4"), SAF_TREE, "clip.mp4")

        assertTrue(result.isFailure)
        verify(exactly = 1) { document.delete() }
    }

    @Test
    fun `SAF race where provider auto-renames discards renamed document and retries next ordinal`() = runTest {
        val root = safRootWith()
        val autoRenamed = safDocument("clip (1).mp4")
        val ordinalDocument = safDocument("clip (2).mp4")
        every { root.createFile("video/mp4", "clip.mp4") } returns autoRenamed
        every { root.createFile("video/mp4", "clip (2).mp4") } returns ordinalDocument
        stubSafTree(root)
        val written = ByteArrayOutputStream()
        val resolver = mockk<ContentResolver> {
            every { openSyncedOutputStream(ordinalDocument.uri, "w") } returns written
        }

        val saved = safWriter(resolver).writeCapture(stagedWith("captured bytes"), SAF_TREE, "clip.mp4")
            .getOrThrow()

        assertEquals("clip (2).mp4", saved.displayName)
        assertEquals(ordinalDocument.uri.toString(), saved.location)
        assertEquals("captured bytes", written.toString(Charsets.UTF_8.name()))
        verify(exactly = 1) { autoRenamed.delete() }
        verify(exactly = 0) { resolver.openSyncedOutputStream(autoRenamed.uri, any()) }
        verify(exactly = 0) { ordinalDocument.delete() }
        verify(exactly = 0) { SafHelper.getOrCreateWritableChildFile(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `SAF race where provider returns null refreshes listing and retries next ordinal`() = runTest {
        val existingAfterRace = mockk<DocumentFile> { every { name } returns "clip.mp4" }
        val root = mockk<DocumentFile>(relaxed = true)
        val listCalls = AtomicInteger()
        every { root.listFiles() } answers {
            if (listCalls.incrementAndGet() == 1) emptyArray() else arrayOf(existingAfterRace)
        }
        val ordinalDocument = safDocument("clip (2).mp4")
        every { root.createFile("video/mp4", "clip.mp4") } returns null
        every { root.createFile("video/mp4", "clip (2).mp4") } returns ordinalDocument
        stubSafTree(root)
        val written = ByteArrayOutputStream()
        val resolver = mockk<ContentResolver> {
            every { openSyncedOutputStream(ordinalDocument.uri, "w") } returns written
        }

        val saved = safWriter(resolver).writeCapture(stagedWith("second try"), SAF_TREE, "clip.mp4")
            .getOrThrow()

        assertEquals("clip (2).mp4", saved.displayName)
        assertEquals("second try", written.toString(Charsets.UTF_8.name()))
        verify(exactly = 2) { root.listFiles() }
        verify(exactly = 0) { existingAfterRace.delete() }
    }

    @Test
    fun `SAF createFile failure without collision fails immediately without retrying`() = runTest {
        val root = safRootWith()
        every { root.createFile(any(), any()) } returns null
        stubSafTree(root)
        val resolver = mockk<ContentResolver>()

        val result = safWriter(resolver).writeCapture(stagedWith("bytes"), SAF_TREE, "clip.mp4")

        assertTrue(result.isFailure)
        verify(exactly = 1) { root.createFile("video/mp4", "clip.mp4") }
        verify(exactly = 0) { resolver.openSyncedOutputStream(any(), any()) }
    }

    @Test
    fun `two same-second SAF captures reserve distinct names and keep their own bytes`() = runTest {
        val listedBoth = CountDownLatch(2)
        val createdBoth = CountDownLatch(2)
        val outputs = ConcurrentHashMap<Uri, ByteArrayOutputStream>()
        val createdDocs = ConcurrentHashMap<String, DocumentFile>()
        val root = mockk<DocumentFile>(relaxed = true)
        every { root.listFiles() } answers {
            listedBoth.countDown()
            assertTrue(
                "both captures must list before creating",
                listedBoth.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS),
            )
            emptyArray()
        }
        every { root.createFile(any(), any()) } answers {
            val requestedName = secondArg<String>()
            createdBoth.countDown()
            assertTrue(
                "both captures must hold reservations together",
                createdBoth.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS),
            )
            val doc = safDocument(requestedName)
            createdDocs[requestedName] = doc
            doc
        }
        stubSafTree(root)
        val resolver = mockk<ContentResolver> {
            every { openSyncedOutputStream(any(), "w") } answers {
                outputs.computeIfAbsent(secondArg<Uri>()) { ByteArrayOutputStream() }
            }
        }
        val concurrentWriter = safWriter(resolver)

        val first = async { concurrentWriter.writeCapture(stagedWith("first payload"), SAF_TREE, BASE_NAME) }
        val second = async { concurrentWriter.writeCapture(stagedWith("second payload"), SAF_TREE, BASE_NAME) }
        val firstSaved = first.await().getOrThrow()
        val secondSaved = second.await().getOrThrow()

        assertEquals(setOf(BASE_NAME, SECOND_NAME), setOf(firstSaved.displayName, secondSaved.displayName))
        val firstDoc = requireNotNull(createdDocs[firstSaved.displayName])
        val secondDoc = requireNotNull(createdDocs[secondSaved.displayName])
        assertEquals("first payload", outputs[firstDoc.uri]?.toString(Charsets.UTF_8.name()))
        assertEquals("second payload", outputs[secondDoc.uri]?.toString(Charsets.UTF_8.name()))
        verify(exactly = 0) { SafHelper.getOrCreateWritableChildFile(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `SAF writer fails cleanly after retry limit when provider always renames`() = runTest {
        val root = safRootWith()
        val discarded = mutableListOf<DocumentFile>()
        every { root.createFile(any(), any()) } answers {
            safDocument("always-wrong.mp4").also { discarded += it }
        }
        stubSafTree(root)
        val resolver = mockk<ContentResolver>()

        val result = safWriter(resolver).writeCapture(stagedWith("bytes"), SAF_TREE, "clip.mp4")

        assertTrue(result.isFailure)
        assertEquals(EXPECTED_MAX_NAME_ATTEMPTS, discarded.size)
        discarded.forEach { doc -> verify(exactly = 1) { doc.delete() } }
        verify(exactly = 0) { resolver.openSyncedOutputStream(any(), any()) }
    }

    private fun safRootWith(vararg names: String): DocumentFile {
        val children = names.map { childName -> mockk<DocumentFile> { every { name } returns childName } }
        return mockk(relaxed = true) { every { listFiles() } returns children.toTypedArray() }
    }

    private fun safDocument(displayName: String): DocumentFile {
        val docUri = mockk<Uri>()
        every { docUri.toString() } returns "content://provider/doc/$displayName"
        return mockk {
            every { uri } returns docUri
            every { name } returns displayName
            every { delete() } returns true
        }
    }

    private fun stubSafTree(root: DocumentFile) {
        mockkStatic(SYNCED_STREAMS_CLASS)
        mockkObject(SafHelper)
        // The default mimeType argument reads MimeTypeMap, which a plain JVM test lacks.
        every { SafHelper.guessMimeType(any()) } returns "video/mp4"
        every { SafHelper.getTreeRoot(any(), any()) } returns root
    }

    private fun safWriter(resolver: ContentResolver) = LocalCaptureDestinationWriter(
        mockk<Context> { every { contentResolver } returns resolver },
        LocalDestinationClassifier(),
        mock(LocalDestinationWriter::class.java),
    )

    // The real classifier resolves MIME types through MimeTypeMap, which a plain JVM test lacks.
    private class PlainPathClassifier : LocalDestinationClassifier() {
        override fun classify(absolutePath: String): LocalDestinationCategory =
            LocalDestinationCategory.NonPublic(absolutePath, File(absolutePath).name, "image/jpeg")
    }

    private fun fileSystemWriter(destinationWriter: LocalDestinationWriter) = LocalCaptureDestinationWriter(
        mock(Context::class.java),
        PlainPathClassifier(),
        destinationWriter,
    )

    private fun stagedWith(text: String): File =
        tempFolder.newFile().apply { writeText(text, Charsets.UTF_8) }

    private class RecordingWriter(
        private val refusedNames: Set<String> = emptySet(),
        private val commitFails: Boolean = false,
    ) : LocalDestinationWriter {
        val openedPaths = mutableListOf<String>()
        val overwriteFlags = mutableListOf<Boolean>()
        val openedPath: String? get() = openedPaths.lastOrNull()

        override suspend fun open(destination: LocalDestinationCategory, overwrite: Boolean): Result<LocalSink> {
            val path = (destination as LocalDestinationCategory.NonPublic).absolutePath
            openedPaths += path
            overwriteFlags += overwrite
            if (destination.displayName in refusedNames) {
                return Result.failure(FileExistsException(destination.displayName, path))
            }
            return Result.success(object : LocalSink {
                override val outputStream: OutputStream = ByteArrayOutputStream()
                override suspend fun commit(): Result<String> =
                    if (commitFails) Result.failure(IOException("close failed")) else Result.success(path)
                override suspend fun abort() = Unit
            })
        }
    }

    /**
     * Holds the first open until the second capture opens too, so both have chosen their names before
     * either creates a file - the window in which a listing alone cannot tell them apart.
     */
    private class BothOpensGate(private val delegate: LocalDestinationWriter) : LocalDestinationWriter {
        private val opens = AtomicInteger()
        private val secondOpened = CompletableDeferred<Unit>()

        override suspend fun open(destination: LocalDestinationCategory, overwrite: Boolean): Result<LocalSink> {
            when (opens.incrementAndGet()) {
                1 -> secondOpened.await()
                2 -> secondOpened.complete(Unit)
            }
            return delegate.open(destination, overwrite)
        }
    }

    private companion object {
        const val SAF_TREE = "content://provider/tree/primary%3AMovies"
        const val BASE_NAME = "text_261203_120000_calculator.txt"
        const val SECOND_NAME = "text_261203_120000_calculator (2).txt"
        const val LATCH_TIMEOUT_SECONDS = 5L
        const val SYNCED_STREAMS_CLASS = "com.sza.fastmediasorter.data.transfer.SyncedOutputStreamsKt"
        const val EXPECTED_MAX_NAME_ATTEMPTS = 16
    }
}
