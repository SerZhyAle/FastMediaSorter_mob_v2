package com.sza.fastmediasorter.data.remote.sftp

import android.content.Context
import android.net.Uri
import com.sza.fastmediasorter.core.network.NetworkReachabilityGate
import com.sza.fastmediasorter.core.network.NetworkStateMonitor
import com.sza.fastmediasorter.data.local.db.NetworkCredentialsEntity
import com.sza.fastmediasorter.data.local.staging.LocalStagingRegistry
import com.sza.fastmediasorter.data.local.staging.StagingDirectoryProvider
import com.sza.fastmediasorter.data.network.IdleDisconnectPolicy
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpRendezvousVerdicts
import com.sza.fastmediasorter.data.remote.sftp.server.FileServerNode
import com.sza.fastmediasorter.data.remote.sftp.server.SftpSafFileSystemAccessor
import com.sza.fastmediasorter.data.remote.sftp.server.SftpSafFileSystemFactory
import com.sza.fastmediasorter.data.transfer.AtomicFileOperationStrategy
import com.sza.fastmediasorter.data.transfer.local.LocalDestinationCategory
import com.sza.fastmediasorter.data.transfer.local.LocalDestinationClassifier
import com.sza.fastmediasorter.data.transfer.local.LocalDestinationWriter
import com.sza.fastmediasorter.data.transfer.local.LocalSink
import com.sza.fastmediasorter.data.transfer.local.MediaStoreLocalDestinationWriter
import com.sza.fastmediasorter.data.transfer.strategy.SftpOperationStrategy
import com.sza.fastmediasorter.domain.model.HostPort
import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import com.sza.fastmediasorter.domain.transfer.DateNotPreservedReason
import com.sza.fastmediasorter.domain.transfer.TransferDateCaveatCollector
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.sftp.server.FileHandle
import org.apache.sshd.sftp.server.SftpFileSystemAccessor
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.apache.sshd.sftp.server.SftpSubsystemProxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.channels.SeekableByteChannel
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.attribute.FileAttribute
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import kotlin.math.abs

class SftpDatePreservationTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `upload via atomic strategy preserves modified time on compliant server`() = runBlocking {
        val remoteRoot = temp.newFolder("Photos")
        val localFile = File(temp.newFolder("Local"), "photo.jpg").apply {
            writeText("image-bytes")
            assertTrue(setLastModified(oneYearAgoMs()))
        }
        val expectedMs = localFile.lastModified()
        val server = startServer(remoteRoot, SftpSafFileSystemAccessor)
        try {
            val strategy = createAtomicStrategy(server.port)
            val caveats = TransferDateCaveatCollector()
            val result = withPlainFileUris {
                runBlocking {
                    withContext(caveats) {
                        strategy.copyFile(
                            source = localFile.absolutePath,
                            destination = "sftp://$LOOPBACK:${server.port}/Photos/photo.jpg",
                            overwrite = true,
                        )
                    }
                }
            }
            assertTrue(result.isSuccess)
            val uploaded = File(remoteRoot, "photo.jpg")
            assertEquals("image-bytes", uploaded.readText())
            assertTrue(abs(uploaded.lastModified() - expectedMs) <= TOLERANCE_MS)
            assertTrue(caveats.snapshot().isEmpty())
        } finally {
            server.stop(true)
        }
    }

    @Test
    fun `multi-file upload to older server ignoring SETSTAT succeeds and records caveat once`() = runBlocking {
        val remoteRoot = temp.newFolder("OldPhotos")
        val localDir = temp.newFolder("LocalOld")
        val file1 = File(localDir, "a.jpg").apply {
            writeText("aaa")
            assertTrue(setLastModified(oneYearAgoMs()))
        }
        val file2 = File(localDir, "b.jpg").apply {
            writeText("bbb")
            assertTrue(setLastModified(oneYearAgoMs()))
        }
        // Not `by` delegation: the accessor is a Java interface of default methods, which Kotlin does not forward.
        val ignoringAccessor = object : SftpFileSystemAccessor {
            override fun openFile(
                subsystem: SftpSubsystemProxy?,
                fileHandle: FileHandle?,
                file: Path,
                handle: String?,
                options: Set<OpenOption>,
                vararg attrs: FileAttribute<*>,
            ): SeekableByteChannel =
                SftpSafFileSystemAccessor.openFile(subsystem, fileHandle, file, handle, options, *attrs)

            override fun setFileAttribute(
                subsystem: SftpSubsystemProxy?,
                file: Path?,
                view: String?,
                attribute: String?,
                value: Any?,
                vararg options: LinkOption,
            ) = Unit
        }
        val server = startServer(remoteRoot, ignoringAccessor)
        try {
            val strategy = createAtomicStrategy(server.port)
            val caveats = TransferDateCaveatCollector()
            val (r1, r2) = withPlainFileUris {
                runBlocking {
                    withContext(caveats) {
                        val first = strategy.copyFile(
                            source = file1.absolutePath,
                            destination = "sftp://$LOOPBACK:${server.port}/OldPhotos/a.jpg",
                            overwrite = true,
                        )
                        val second = strategy.copyFile(
                            source = file2.absolutePath,
                            destination = "sftp://$LOOPBACK:${server.port}/OldPhotos/b.jpg",
                            overwrite = true,
                        )
                        first to second
                    }
                }
            }
            assertTrue(r1.isSuccess)
            assertTrue(r2.isSuccess)
            assertEquals("aaa", File(remoteRoot, "a.jpg").readText())
            assertEquals("bbb", File(remoteRoot, "b.jpg").readText())
            assertEquals(setOf(DateNotPreservedReason.REMOTE_SERVER_IGNORED), caveats.snapshot())
        } finally {
            server.stop(true)
        }
    }

    @Test
    fun `download via atomic strategy preserves remote modified time on local filesystem`() = runBlocking {
        val remoteRoot = temp.newFolder("RemoteDown")
        val remoteFile = File(remoteRoot, "clip.mp4").apply {
            writeText("video-bytes")
            assertTrue(setLastModified(oneYearAgoMs()))
        }
        val expectedMs = remoteFile.lastModified()
        val localTarget = File(temp.newFolder("LocalDown"), "clip.mp4")
        val server = startServer(remoteRoot, SftpSafFileSystemAccessor)
        try {
            val strategy = createAtomicStrategy(server.port)
            val caveats = TransferDateCaveatCollector()
            val result = withContext(caveats) {
                strategy.copyFile(
                    source = "sftp://$LOOPBACK:${server.port}/RemoteDown/clip.mp4",
                    destination = localTarget.absolutePath,
                    overwrite = true,
                )
            }
            assertTrue(result.isSuccess)
            assertEquals("video-bytes", localTarget.readText())
            assertTrue(abs(localTarget.lastModified() - expectedMs) <= TOLERANCE_MS)
            assertTrue(caveats.snapshot().isEmpty())
        } finally {
            server.stop(true)
        }
    }

    @Test
    fun `download succeeds and records local caveat when storage refuses timestamp change`() = runBlocking {
        val remoteRoot = temp.newFolder("RemoteRefuse")
        File(remoteRoot, "doc.jpg").apply {
            writeText("doc-bytes")
            assertTrue(setLastModified(oneYearAgoMs()))
        }
        val destPath = File(temp.newFolder("LocalRefuse"), "doc.jpg").absolutePath
        val refusingWriter = object : LocalDestinationWriter {
            override suspend fun open(destination: LocalDestinationCategory, overwrite: Boolean): Result<LocalSink> {
                // The atomic layer renames the temp file after commit, so the sink must leave a real one.
                val target = File((destination as LocalDestinationCategory.NonPublic).absolutePath)
                val out = ByteArrayOutputStream()
                return Result.success(
                    object : LocalSink {
                        override val outputStream: OutputStream = out
                        override suspend fun commit(): Result<String> {
                            target.writeBytes(out.toByteArray())
                            return Result.success(target.absolutePath)
                        }
                        override suspend fun commitWithTimestamp(
                            lastModifiedMs: Long?,
                            onDateNotPreserved: (() -> Unit)?,
                        ): Result<String> {
                            onDateNotPreserved?.invoke()
                            return commit()
                        }
                        override suspend fun abort() = Unit
                    },
                )
            }
        }
        val server = startServer(remoteRoot, SftpSafFileSystemAccessor)
        try {
            val strategy = createAtomicStrategy(server.port, refusingWriter)
            val caveats = TransferDateCaveatCollector()
            val result = withContext(caveats) {
                strategy.copyFile(
                    source = "sftp://$LOOPBACK:${server.port}/RemoteRefuse/doc.jpg",
                    destination = destPath,
                    overwrite = true,
                )
            }
            assertTrue(result.isSuccess)
            assertEquals("doc-bytes", File(destPath).readText())
            assertEquals(setOf(DateNotPreservedReason.LOCAL_STORAGE_FORBADE), caveats.snapshot())
        } finally {
            server.stop(true)
        }
    }

    private fun startServer(rootDir: File, accessor: SftpFileSystemAccessor): SshServer {
        val keyPair = KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
        return SshServer.setUpDefaultServer().apply {
            host = LOOPBACK
            port = 0
            keyPairProvider = KeyPairProvider.wrap(keyPair)
            passwordAuthenticator = PasswordAuthenticator { user, password, _ -> user == USER && password == PASSWORD }
            fileSystemFactory = SftpSafFileSystemFactory { _ -> listOf(FileServerNode(rootDir)) }
            subsystemFactories = listOf(SftpSubsystemFactory.Builder().withFileSystemAccessor(accessor).build())
            start()
        }
    }

    private fun createAtomicStrategy(
        port: Int,
        writerOverride: LocalDestinationWriter? = null,
    ): AtomicFileOperationStrategy {
        val context = mockk<Context>(relaxed = true)
        val classifier = mockk<LocalDestinationClassifier>().also {
            every { it.classify(any()) } answers {
                val path = firstArg<String>()
                LocalDestinationCategory.NonPublic(path, File(path).name, "application/octet-stream")
            }
        }
        val writer = writerOverride ?: MediaStoreLocalDestinationWriter(context)
        val credentials = mockk<NetworkCredentialsEntity>(relaxed = true).also {
            every { it.username } returns USER
            every { it.password } returns PASSWORD
            every { it.decryptedSshPrivateKey } returns null
        }
        val credentialsRepository = mockk<NetworkCredentialsRepository>().also {
            coEvery { it.getByResourcePath(any()) } returns credentials
            coEvery { it.getByTypeServerAndPort(any(), any(), any()) } returns credentials
            coEvery { it.getCredentialsByHost(any()) } returns credentials
        }
        val endpointResolver = mockk<SftpEndpointResolver>().also {
            coEvery { it.resolve(any(), any()) } returns HostPort(LOOPBACK, port)
        }
        val sftpClient = SftpClient(
            reachabilityGate = mockk<NetworkReachabilityGate>(relaxed = true),
            lifecycleBootstrapper = dagger.Lazy { mockk(relaxed = true) },
            idleDisconnectPolicy = mockk<IdleDisconnectPolicy>(relaxed = true),
            networkStateMonitor = mockk<NetworkStateMonitor>(relaxed = true),
            pinRegistry = mockk<SftpHostKeyPinRegistry>(relaxed = true).also {
                coEvery { it.withPin(any()) } answers { firstArg() }
            },
            rendezvousVerdicts = SftpRendezvousVerdicts(),
            proofRegistry = mockk<SftpRootProofRegistry>(relaxed = true).also {
                coEvery { it.withProof(any(), any()) } answers { firstArg() }
                coEvery { it.unprovenLocal(any(), any()) } returns null
            },
            tunnelRouter = dagger.Lazy { mockk(relaxed = true) },
            accountClient = dagger.Lazy { mockk(relaxed = true) },
            endpointResolver = dagger.Lazy { endpointResolver },
        )
        val sftpStrategy = SftpOperationStrategy(
            context = context,
            sftpClient = sftpClient,
            credentialsRepository = credentialsRepository,
            endpointResolver = endpointResolver,
            stagingDir = mockk<StagingDirectoryProvider>(relaxed = true),
            stagingRegistry = mockk<LocalStagingRegistry>(relaxed = true),
            destinationClassifier = classifier,
            destinationWriter = writer,
        )
        return AtomicFileOperationStrategy(sftpStrategy, classifier, enableAtomic = true)
    }

    private inline fun <T> withPlainFileUris(block: () -> T): T {
        mockkStatic(Uri::class)
        val uri = mockk<Uri> {
            every { scheme } returns null
            every { path } returns null
        }
        every { Uri.parse(any()) } returns uri
        return try {
            block()
        } finally {
            unmockkStatic(Uri::class)
        }
    }

    private fun oneYearAgoMs(): Long =
        ((System.currentTimeMillis() / MILLIS_PER_SECOND) - SECONDS_IN_YEAR) * MILLIS_PER_SECOND

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val USER = "fms"
        const val PASSWORD = "secret-pass"
        const val MILLIS_PER_SECOND = 1_000L
        const val SECONDS_IN_YEAR = 365L * 24L * 60L * 60L
        const val TOLERANCE_MS = 2_000L
    }
}
