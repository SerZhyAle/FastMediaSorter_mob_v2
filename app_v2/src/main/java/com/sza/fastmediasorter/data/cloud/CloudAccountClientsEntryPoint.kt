package com.sza.fastmediasorter.data.cloud

import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Reaches [CloudAccountClients] from code that Hilt does not build (Glide's data fetcher). It runs
 * on threads where nothing may restore a session, which is why the registry offers a non-suspending
 * `peek` next to the suspending `acquire`.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface CloudAccountClientsEntryPoint {
    fun accountClients(): CloudAccountClients
}
