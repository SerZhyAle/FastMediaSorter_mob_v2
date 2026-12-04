package com.sza.fastmediasorter.data.transfer.local

import android.os.Environment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Unit tests for [LocalDestinationClassifier].
 *
 * Pure path arithmetic + extension-based MIME resolution - Robolectric is
 * sufficient to back `Environment.getExternalStorageDirectory()`.
 *
 * See spec S0231 §6.1 (public collection boundary) and §6.3 (MIME).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocalDestinationClassifierTest {

    private val classifier = LocalDestinationClassifier()
    private val externalRoot = Environment.getExternalStorageDirectory().absolutePath

    @Test
    fun `music subdirectory maps to AUDIO public collection`() {
        val path = "$externalRoot/Music/Artist/song.mp3"

        val result = classifier.classify(path)

        assertTrue("expected PublicCollection, got $result", result is LocalDestinationCategory.PublicCollection)
        val pub = result as LocalDestinationCategory.PublicCollection
        assertEquals(LocalDestinationCategory.PublicCollection.Kind.AUDIO, pub.collection)
        assertEquals("Music/Artist/", pub.relativePath)
        assertEquals("song.mp3", pub.displayName)
        assertEquals("audio/mpeg", pub.mimeType)
    }

    @Test
    fun `movies root maps to VIDEO public collection`() {
        val path = "$externalRoot/Movies/film.mp4"

        val result = classifier.classify(path)

        assertTrue(result is LocalDestinationCategory.PublicCollection)
        val pub = result as LocalDestinationCategory.PublicCollection
        assertEquals(LocalDestinationCategory.PublicCollection.Kind.VIDEO, pub.collection)
        assertEquals("Movies/", pub.relativePath)
        assertEquals("video/mp4", pub.mimeType)
    }

    @Test
    fun `video in DCIM Camera maps to VIDEO public collection`() {
        // S1924: the mirror writes its recordings beside its photos, and MediaStore refuses a
        // video/mp4 insert into the images collection - the folder alone must not decide the kind.
        val path = "$externalRoot/DCIM/Camera/video_260906_224712.mp4"

        val result = classifier.classify(path)

        assertTrue(result is LocalDestinationCategory.PublicCollection)
        val pub = result as LocalDestinationCategory.PublicCollection
        assertEquals(LocalDestinationCategory.PublicCollection.Kind.VIDEO, pub.collection)
        assertEquals("DCIM/Camera/", pub.relativePath)
        assertEquals("video/mp4", pub.mimeType)
    }

    @Test
    fun `photo in DCIM Camera still maps to IMAGES public collection`() {
        val path = "$externalRoot/DCIM/Camera/photo_260906_224305.jpg"

        val result = classifier.classify(path)

        assertTrue(result is LocalDestinationCategory.PublicCollection)
        val pub = result as LocalDestinationCategory.PublicCollection
        assertEquals(LocalDestinationCategory.PublicCollection.Kind.IMAGES, pub.collection)
        assertEquals("DCIM/Camera/", pub.relativePath)
        assertEquals("image/jpeg", pub.mimeType)
    }

    @Test
    fun `download root maps to DOWNLOADS public collection`() {
        val path = "$externalRoot/Download/doc.pdf"

        val result = classifier.classify(path)

        assertTrue(result is LocalDestinationCategory.PublicCollection)
        val pub = result as LocalDestinationCategory.PublicCollection
        assertEquals(LocalDestinationCategory.PublicCollection.Kind.DOWNLOADS, pub.collection)
        assertEquals("Download/", pub.relativePath)
        assertEquals("application/pdf", pub.mimeType)
    }

    @Test
    @Config(sdk = [28])
    fun `pre-q download root does not crash when matching public collections`() {
        val path = "$externalRoot/Download/doc.pdf"

        val result = classifier.classify(path)

        assertTrue(result is LocalDestinationCategory.PublicCollection)
        val pub = result as LocalDestinationCategory.PublicCollection
        assertEquals(LocalDestinationCategory.PublicCollection.Kind.DOWNLOADS, pub.collection)
        assertEquals("Download/", pub.relativePath)
    }

    @Test
    @Config(sdk = [28])
    fun `pre-q audiobooks root still maps to AUDIO public collection`() {
        val path = "$externalRoot/Audiobooks/book.mp3"

        val result = classifier.classify(path)

        assertTrue(result is LocalDestinationCategory.PublicCollection)
        val pub = result as LocalDestinationCategory.PublicCollection
        assertEquals(LocalDestinationCategory.PublicCollection.Kind.AUDIO, pub.collection)
        assertEquals("Audiobooks/", pub.relativePath)
    }

    @Test
    fun `non-canonical external path maps to NonPublic`() {
        val path = "$externalRoot/SomeApp/data.bin"

        val result = classifier.classify(path)

        assertTrue("expected NonPublic, got $result", result is LocalDestinationCategory.NonPublic)
        val np = result as LocalDestinationCategory.NonPublic
        assertEquals(path, np.absolutePath)
        assertEquals("data.bin", np.displayName)
        assertEquals("application/octet-stream", np.mimeType)
    }

    @Test
    fun `path outside external storage maps to NonPublic`() {
        val path = "/data/data/com.sza.fastmediasorter/files/cache.tmp"

        val result = classifier.classify(path)

        assertTrue(result is LocalDestinationCategory.NonPublic)
    }

    @Test
    fun `new text file under Documents goes through the Files collection`() {
        val path = "$externalRoot/Documents/text_261203_120000_calculator.txt"

        val result = classifier.classifyNewFile(path)

        assertTrue("expected PublicCollection, got $result", result is LocalDestinationCategory.PublicCollection)
        val pub = result as LocalDestinationCategory.PublicCollection
        assertEquals(LocalDestinationCategory.PublicCollection.Kind.FILES, pub.collection)
        assertEquals("Documents/", pub.relativePath)
        assertEquals("text_261203_120000_calculator.txt", pub.displayName)
        assertEquals("text/plain", pub.mimeType)
    }

    @Test
    fun `new file in a Documents subfolder keeps the subfolder in its relative path`() {
        val path = "$externalRoot/Documents/Notes/note.txt"

        val result = classifier.classifyNewFile(path)

        assertEquals("Documents/Notes/", (result as LocalDestinationCategory.PublicCollection).relativePath)
    }

    @Test
    fun `new image under Documents keeps the raw path`() {
        val path = "$externalRoot/Documents/photo.jpg"

        val result = classifier.classifyNewFile(path)

        assertTrue("expected NonPublic, got $result", result is LocalDestinationCategory.NonPublic)
    }

    @Test
    fun `transfer classification of Documents stays on the raw path`() {
        val path = "$externalRoot/Documents/report.txt"

        val result = classifier.classify(path)

        assertTrue("expected NonPublic, got $result", result is LocalDestinationCategory.NonPublic)
    }

    @Test
    fun `new file outside Documents classifies as a transfer does`() {
        val path = "$externalRoot/Download/text_261203_120000_calculator.txt"

        assertEquals(classifier.classify(path), classifier.classifyNewFile(path))
    }

    @Test
    fun `extension-less file resolves to octet-stream mime`() {
        val path = "$externalRoot/Music/playlist"

        val result = classifier.classify(path)

        assertTrue(result is LocalDestinationCategory.PublicCollection)
        assertEquals("application/octet-stream", (result as LocalDestinationCategory.PublicCollection).mimeType)
    }
}
