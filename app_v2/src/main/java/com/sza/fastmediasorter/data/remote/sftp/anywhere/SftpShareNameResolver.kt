package com.sza.fastmediasorter.data.remote.sftp.anywhere

import android.content.Context
import android.os.Build
import com.sza.fastmediasorter.data.remote.sftp.server.SftpServedRoots
import com.sza.fastmediasorter.data.repository.settings.SftpServerSettingsStore
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Resolves the user-visible share name published in `sftp-share` records (DEVICE-EXCHANGE 6.2) from the
 * shared folders picked in settings, falling back to the device model only when no folder name resolves.
 */
@Singleton
class SftpShareNameResolver @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val serverSettings: SftpServerSettingsStore,
) {
    suspend fun resolve(): String =
        SftpServedRoots.displayName(context, serverSettings.snapshot().rootUris) ?: Build.MODEL.orEmpty()
}
