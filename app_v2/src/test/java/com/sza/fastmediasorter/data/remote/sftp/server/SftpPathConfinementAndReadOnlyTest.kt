package com.sza.fastmediasorter.data.remote.sftp.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.AccessDeniedException
import java.nio.file.AccessMode
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime
import kotlin.math.abs

/**
 * Security tests for [SftpPathConfinement], [LocalFileServerNode], [SafPathResolver],
 * [SftpSafFileSystemProvider], and [ReadOnlySftpServerNode]:
 * - `..` traversal, NUL, and separator smuggling rejection
 * - prefix-collision rejection (`/root` vs `/root2` and `/root_secret`)
 * - symlink escape (direct, intermediate, dangling) rejection
 * - app-private and Keystore directory exclusion
 * - narrowest-rule `readOnly` across write, create, mkdir, delete, copy, move, and channel open
 */
class SftpPathConfinementAndReadOnlyTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `prefix collisions are rejected and real descendants are allowed`() {
        val root = temp.newFolder("storage").canonicalFile
        val siblingPrefix = temp.newFolder("storage2").canonicalFile
        val siblingUnderscore = temp.newFolder("storage_secret").canonicalFile
        val child = File(root, "DCIM").apply { mkdir() }.canonicalFile
        val confinement = SftpPathConfinement(emptyList())

        assertTrue(confinement.isWithin(root, root))
        assertTrue(confinement.isWithin(root, child))
        assertFalse(confinement.isWithin(root, siblingPrefix))
        assertFalse(confinement.isWithin(root, siblingUnderscore))
    }

    @Test
    fun `symlink escapes, intermediate symlinks, and dangling symlinks are refused with AccessDenied`() {
        val root = temp.newFolder("offered").canonicalFile
        val outside = temp.newFolder("offered_outside").canonicalFile
        File(outside, "secret.txt").writeText("top-secret")

        val directEscape = File(root, "escape.txt").apply { writeText("placeholder") }
        val intermediateEscape = File(root, "jump").apply { mkdir() }
        val danglingLink = File(root, "dangling")

        val confinement = SftpPathConfinement(
            excludedRoots = emptyList(),
            canonicalize = { file ->
                when (file.name) {
                    directEscape.name -> File(outside, "secret.txt").canonicalFile
                    intermediateEscape.name -> outside.canonicalFile
                    danglingLink.name -> File(outside, "nonexistent.txt")
                    else -> file.canonicalFile
                }
            },
            isSymbolicLinkCheck = { file ->
                file.name == directEscape.name ||
                    file.name == intermediateEscape.name ||
                    file.name == danglingLink.name
            },
        )
        val rootNode = requireNotNull(LocalFileServerNode.createRoot(root, confinement, displayName = "Offered"))
        val resolver = SafPathResolver(listOf(rootNode), confinement)

        assertThrows(AccessDeniedException::class.java) { resolver.resolve("/Offered/escape.txt") }
        assertThrows(AccessDeniedException::class.java) { resolver.resolve("/Offered/jump/secret.txt") }
        assertThrows(AccessDeniedException::class.java) { resolver.resolve("/Offered/dangling") }
        assertThrows(AccessDeniedException::class.java) {
            resolver.resolve("/Offered/../../offered_outside/secret.txt")
        }
        assertThrows(AccessDeniedException::class.java) { resolver.resolve("/Offered/a\\..\\secret") }

        // Escaping entries are also omitted from directory listings.
        assertTrue(rootNode.listChildren().isEmpty())
    }

    @Test
    fun `app-private and keystore directories are never exposed as roots or via symlinks`() {
        val offered = temp.newFolder("storage").canonicalFile
        val appPrivate = temp.newFolder("app_private").canonicalFile
        val sharedPrefs = File(appPrivate, "shared_prefs").apply { mkdir() }
        val circleSecretFile = File(sharedPrefs, "device_exchange_circle_v1.xml").apply { writeText("secret") }
        val keystoreDir = temp.newFolder("keystore").canonicalFile
        val linkToSecret = File(offered, "circle_link").apply { writeText("placeholder") }
        val linkToKeystore = File(offered, "ks_link").apply { writeText("placeholder") }

        val confinement = SftpPathConfinement(
            excludedRoots = listOf(appPrivate, keystoreDir),
            canonicalize = { file ->
                when (file.name) {
                    linkToSecret.name -> circleSecretFile.canonicalFile
                    linkToKeystore.name -> keystoreDir.canonicalFile
                    else -> file.canonicalFile
                }
            },
            isSymbolicLinkCheck = { file -> file.name == linkToSecret.name || file.name == linkToKeystore.name },
        )

        // Direct creation over app-private or keystore directories is refused.
        assertNull(LocalFileServerNode.createRoot(appPrivate, confinement))
        assertNull(LocalFileServerNode.createRoot(sharedPrefs, confinement))
        assertNull(LocalFileServerNode.createRoot(keystoreDir, confinement))
        assertTrue(confinement.isExcluded(File("/data/misc/keystore/user_0")))

        // Symlinks pointing into app-private or keystore directories are refused.
        val rootNode = requireNotNull(LocalFileServerNode.createRoot(offered, confinement, displayName = "Storage"))
        val resolver = SafPathResolver(listOf(rootNode), confinement)
        assertThrows(AccessDeniedException::class.java) { resolver.resolve("/Storage/circle_link") }
        assertThrows(AccessDeniedException::class.java) { resolver.resolve("/Storage/ks_link") }
    }

    @Test
    fun `narrowest-rule readOnly blocks every mutation in read-only subfolder accessed via writable storage`() {
        val storage = temp.newFolder("storage").canonicalFile
        val vault = File(storage, "Vault").apply { mkdir() }.canonicalFile
        val writableFile = File(storage, "note.txt").apply { writeText("hello") }
        val vaultFile = File(vault, "locked.txt").apply { writeText("do-not-touch") }

        val confinement = SftpPathConfinement(emptyList())
        val rules = listOf(
            SftpPathConfinement.ReadOnlyRule(storage, readOnly = false),
            SftpPathConfinement.ReadOnlyRule(vault, readOnly = true),
        )
        val storageNode = requireNotNull(
            LocalFileServerNode.createRoot(
                rootDir = storage,
                confinement = confinement,
                readOnly = false,
                displayName = "Storage",
                readOnlyRules = rules,
            ),
        )
        val vaultNode = requireNotNull(
            LocalFileServerNode.createRoot(
                rootDir = vault,
                confinement = confinement,
                readOnly = true,
                displayName = "Vault",
                readOnlyRules = rules,
            ),
        )
        val resolver = SafPathResolver(listOf(storageNode, vaultNode), confinement, rules)
        val provider = SftpSafFileSystemProvider(resolver)
        val fs = SftpSafFileSystem(provider)

        // Writable area outside Vault permits reads, writes, and modified-time updates.
        val notePath = fs.getPath("/Storage/note.txt")
        provider.checkAccess(notePath, AccessMode.READ, AccessMode.WRITE)
        provider.newByteChannel(
            fs.getPath("/Storage/created.txt"),
            setOf(StandardOpenOption.WRITE, StandardOpenOption.CREATE),
        ).use { it.write(ByteBuffer.wrap("ok".toByteArray())) }
        assertEquals("ok", File(storage, "created.txt").readText())
        provider.setAttribute(notePath, "basic:lastModifiedTime", FileTime.fromMillis(TEST_MTIME_MS))
        assertTrue(abs(writableFile.lastModified() - TEST_MTIME_MS) <= TEST_MTIME_TOLERANCE_MS)

        // Vault accessed via the WRITABLE Storage mount stays strictly read-only.
        val lockedViaStorage = fs.getPath("/Storage/Vault/locked.txt")
        assertVaultMutationsBlocked(provider, fs, notePath, lockedViaStorage)

        // Copying FROM read-only Vault into writable Storage succeeds.
        provider.copy(lockedViaStorage, fs.getPath("/Storage/copy_of_locked.txt"))
        assertEquals("do-not-touch", File(storage, "copy_of_locked.txt").readText())
        assertTrue(vaultFile.exists())
        assertTrue(writableFile.exists())

        // Read-only ancestor cannot be widened by an overlapping child rule.
        val reverseRules = listOf(
            SftpPathConfinement.ReadOnlyRule(storage, readOnly = true),
            SftpPathConfinement.ReadOnlyRule(vault, readOnly = false),
        )
        assertTrue(confinement.isReadOnly(vaultFile, reverseRules))
    }

    private fun assertVaultMutationsBlocked(
        provider: SftpSafFileSystemProvider,
        fs: SftpSafFileSystem,
        notePath: java.nio.file.Path,
        lockedViaStorage: java.nio.file.Path,
    ) {
        provider.checkAccess(lockedViaStorage, AccessMode.READ)
        assertThrows(AccessDeniedException::class.java) { provider.checkAccess(lockedViaStorage, AccessMode.WRITE) }
        assertThrows(AccessDeniedException::class.java) {
            provider.newByteChannel(lockedViaStorage, setOf(StandardOpenOption.WRITE))
        }
        assertThrows(AccessDeniedException::class.java) {
            provider.newByteChannel(lockedViaStorage, setOf(StandardOpenOption.APPEND))
        }
        assertThrows(AccessDeniedException::class.java) {
            provider.newByteChannel(
                fs.getPath("/Storage/Vault/new.txt"),
                setOf(StandardOpenOption.WRITE, StandardOpenOption.CREATE),
            )
        }
        assertThrows(AccessDeniedException::class.java) {
            provider.createDirectory(fs.getPath("/Storage/Vault/subdir"))
        }
        assertThrows(AccessDeniedException::class.java) {
            provider.delete(lockedViaStorage)
        }
        assertThrows(AccessDeniedException::class.java) {
            provider.copy(notePath, fs.getPath("/Storage/Vault/copied.txt"))
        }
        assertThrows(AccessDeniedException::class.java) {
            provider.copy(notePath, lockedViaStorage, StandardCopyOption.REPLACE_EXISTING)
        }
        assertThrows(AccessDeniedException::class.java) {
            provider.move(lockedViaStorage, fs.getPath("/Storage/stolen.txt"))
        }
        assertThrows(AccessDeniedException::class.java) {
            provider.move(notePath, fs.getPath("/Storage/Vault/moved.txt"))
        }
        assertThrows(AccessDeniedException::class.java) {
            provider.setAttribute(lockedViaStorage, "basic:lastModifiedTime", FileTime.fromMillis(TEST_MTIME_MS))
        }
    }

    @Test
    fun `read-only wrapper over non-local node permits reads and blocks all mutations`() {
        val dir = temp.newFolder("saf_sim")
        File(dir, "pic.jpg").writeText("img")
        val wrapped = ReadOnlySftpServerNode(
            delegate = FileServerNode(dir),
            forceReadOnly = true,
            displayNameOverride = "Shared Photos",
        )
        val provider = SftpSafFileSystemProvider(SafPathResolver(listOf(wrapped)))
        val fs = SftpSafFileSystem(provider)

        assertEquals("Shared Photos", wrapped.name)
        assertTrue(wrapped.readOnly)
        assertFalse(wrapped.canWrite)
        provider.newByteChannel(fs.getPath("/Shared Photos/pic.jpg"), setOf(StandardOpenOption.READ)).use { ch ->
            val buf = ByteBuffer.allocate(READ_BUFFER_SIZE)
            assertEquals(3, ch.read(buf))
        }
        assertThrows(AccessDeniedException::class.java) {
            provider.createDirectory(fs.getPath("/Shared Photos/sub"))
        }
        assertThrows(AccessDeniedException::class.java) {
            provider.delete(fs.getPath("/Shared Photos/pic.jpg"))
        }
        assertThrows(AccessDeniedException::class.java) {
            provider.newByteChannel(fs.getPath("/Shared Photos/pic.jpg"), setOf(StandardOpenOption.WRITE))
        }
    }

    private companion object {
        const val READ_BUFFER_SIZE = 16
        const val TEST_MTIME_MS = 1_700_000_000_000L
        const val TEST_MTIME_TOLERANCE_MS = 2_000L
    }
}
