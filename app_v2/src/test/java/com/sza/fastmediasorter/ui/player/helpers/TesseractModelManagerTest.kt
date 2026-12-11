package com.sza.fastmediasorter.ui.player.helpers

import android.content.Context
import com.sza.fastmediasorter.domain.ocr.OcrLanguageCatalog
import com.sza.fastmediasorter.domain.ocr.OcrModelTier
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TesseractModelManagerTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val manager = TesseractModelManager(context)
    private val model = manager.getTessdataDir().resolve("ukr.traineddata")
    private val prefs = context.getSharedPreferences("tesseract_models_prefs", Context.MODE_PRIVATE)

    @After
    fun tearDown() {
        model.delete()
        prefs.edit().clear().commit()
    }

    @Test
    fun `main thread uses retained validation and rejects changed stamp without hashing`() {
        model.parentFile?.mkdirs()
        val pinnedSize = checkNotNull(OcrLanguageCatalog.artifact("ukr", OcrModelTier.BEST)).sizeBytes
        RandomAccessFile(model, "rw").use { it.setLength(pinnedSize) }
        val stamp = "${model.length()}_${model.lastModified()}"
        prefs.edit().putString("validated_model_ukr", stamp).commit()

        assertTrue(manager.isModelInstalled("ukr"))

        model.setLastModified(model.lastModified() + 1_000L)
        assertFalse(manager.isModelInstalled("ukr"))
    }

    @Test
    fun `cancelDownload removes stray staging file without deleting installed model`() = runTest {
        model.parentFile?.mkdirs()
        val pinnedSize = checkNotNull(OcrLanguageCatalog.artifact("ukr", OcrModelTier.BEST)).sizeBytes
        RandomAccessFile(model, "rw").use { it.setLength(pinnedSize) }
        val tmpFile = File(manager.getTessdataDir(OcrModelTier.BEST), "ukr.traineddata.tmp")
        tmpFile.writeBytes(byteArrayOf(1, 2, 3))

        manager.cancelDownload("ukr", OcrModelTier.BEST)

        assertFalse(tmpFile.exists())
        assertTrue(model.exists())
    }
}
