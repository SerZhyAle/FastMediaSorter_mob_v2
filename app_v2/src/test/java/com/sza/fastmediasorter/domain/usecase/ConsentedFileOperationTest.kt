package com.sza.fastmediasorter.domain.usecase

import android.app.PendingIntent
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ConsentedFileOperationTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val pendingIntent = mockk<PendingIntent>()

    @Test
    fun `after consent only the sources still on disk run again and the rest stay counted`() = runTest {
        val (a, b, c) = files("a.jpg", "b.jpg", "c.jpg")
        val runs = mutableListOf<List<File>>()

        val result = runWithConsent(
            FileOperation.Delete(listOf(a, b, c), softDelete = true),
            askConsent = { b.delete() },
        ) { operation ->
            val asked = (operation as FileOperation.Delete).files
            runs.add(asked)
            if (runs.size == 1) {
                permissionRequired()
            } else {
                asked.forEach { it.delete() }
                FileOperationResult.Success(asked.size, operation, asked.map { it.absolutePath })
            }
        }

        assertEquals(listOf(a, c), runs.last())
        val success = result as FileOperationResult.Success
        assertEquals(3, success.processedCount)
        // Only the file Android removed itself is missing from the trash.
        assertEquals(listOf(b.absolutePath), success.softDeleteFallbackPaths)
    }

    @Test
    fun `errors and skips of the other files survive the consent question`() = runTest {
        val (a, b, c) = files("a.jpg", "b.jpg", "c.jpg")
        val target = folder.newFolder("target")
        var runs = 0

        val result = runWithConsent(
            FileOperation.Move(listOf(a, b, c), target, overwrite = false),
            askConsent = {
                File(target, b.name).writeText("copy")
                b.delete()
            },
        ) {
            runs++
            if (runs == 1) {
                permissionRequired()
            } else {
                FileOperationResult.PartialSuccess(
                    processedCount = 0,
                    failedCount = 1,
                    errors = listOf("c.jpg: failed"),
                    skippedCount = 1,
                    skippedPaths = listOf(a.absolutePath),
                )
            }
        }

        val partial = result as FileOperationResult.PartialSuccess
        assertEquals(1, partial.processedCount)
        assertEquals(1, partial.failedCount)
        assertEquals(1, partial.skippedCount)
        assertEquals(listOf("c.jpg: failed"), partial.errors)
        assertEquals(listOf(File(target, b.name).absolutePath), partial.deletedPaths)
    }

    @Test
    fun `a refused move removes its copies and reports what was already moved`() = runTest {
        val (a, b) = files("a.jpg", "b.jpg")
        val target = folder.newFolder("target")
        val movedA = File(target, a.name)
        val copyOfB = File(target, b.name)

        val result = runWithConsent(
            FileOperation.Move(listOf(a, b), target, overwrite = false),
            askConsent = { false },
        ) {
            a.renameTo(movedA)
            copyOfB.writeText("copy")
            permissionRequired(copies = listOf(copyOfB.absolutePath))
        }

        assertFalse(copyOfB.exists())
        assertTrue(b.exists())
        val partial = result as FileOperationResult.PartialSuccess
        assertEquals(1, partial.processedCount)
        assertEquals(1, partial.failedCount)
        assertEquals(listOf(movedA.absolutePath), partial.deletedPaths)
    }

    @Test
    fun `a one-file grant is followed by the next question while each answer gets further`() = runTest {
        val (a, b) = files("a.jpg", "b.jpg")
        var questions = 0
        var used = 0

        val result = runWithConsent(
            FileOperation.Delete(listOf(a, b), softDelete = false),
            askConsent = {
                questions++
                true
            },
        ) { operation ->
            val asked = (operation as FileOperation.Delete).files
            if (used < questions) {
                asked.first().delete()
                used = questions
            }
            if (asked.any { it.exists() }) {
                permissionRequired(grantOnly = true)
            } else {
                FileOperationResult.Success(asked.size, operation, asked.map { it.absolutePath })
            }
        }

        assertEquals(2, questions)
        assertEquals(2, (result as FileOperationResult.Success).processedCount)
    }

    @Test
    fun `files Android put into its trash are reported there and not as deleted for good`() = runTest {
        val a = files("a.jpg").single()

        val result = runWithConsent(
            FileOperation.Delete(listOf(a), softDelete = true),
            askConsent = { a.delete() },
        ) { permissionRequired(toSystemTrash = true) }

        val success = result as FileOperationResult.Success
        assertEquals(listOf(a.absolutePath), success.systemTrashPaths)
        assertTrue(success.softDeleteFallbackPaths.isEmpty())
    }

    private fun files(vararg names: String): List<File> =
        names.map { name -> folder.newFile(name).apply { writeText(name) } }

    private fun permissionRequired(
        grantOnly: Boolean = false,
        copies: List<String> = emptyList(),
        toSystemTrash: Boolean = false,
    ) = FileOperationResult.PermissionRequired(pendingIntent, emptyList(), grantOnly, copies, toSystemTrash)
}
