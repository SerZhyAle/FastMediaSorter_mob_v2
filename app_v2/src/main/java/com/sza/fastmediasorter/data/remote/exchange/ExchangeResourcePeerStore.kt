package com.sza.fastmediasorter.data.remote.exchange

import android.content.Context
import androidx.core.content.edit
import com.sza.fastmediasorter.domain.model.ExchangeBinding
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What an attached row knows beyond its resource record: which computer published it, and whether that folder
 * was withdrawn. Both are learned from the directory again, so losing them costs wording, never a row or a file.
 */
interface ExchangeResourcePeerStore {

    fun peerDeviceId(binding: ExchangeBinding): String?

    fun rememberPeer(binding: ExchangeBinding, deviceId: String)

    fun isWithdrawn(binding: ExchangeBinding): Boolean

    /** Returns true when the stored answer changed. */
    fun setWithdrawn(binding: ExchangeBinding, withdrawn: Boolean): Boolean
}

@Singleton
class PreferencesExchangeResourcePeerStore @Inject constructor(
    @ApplicationContext private val context: Context,
) : ExchangeResourcePeerStore {

    private val preferences by lazy { context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE) }

    override fun peerDeviceId(binding: ExchangeBinding): String? =
        preferences.getString(key(PEER_PREFIX, binding), null)

    override fun rememberPeer(binding: ExchangeBinding, deviceId: String) {
        // Every directory emission passes here, so an unchanged answer costs no write.
        if (peerDeviceId(binding) != deviceId) preferences.edit { putString(key(PEER_PREFIX, binding), deviceId) }
    }

    override fun isWithdrawn(binding: ExchangeBinding): Boolean =
        preferences.getBoolean(key(WITHDRAWN_PREFIX, binding), false)

    override fun setWithdrawn(binding: ExchangeBinding, withdrawn: Boolean): Boolean {
        val changed = isWithdrawn(binding) != withdrawn
        if (changed) {
            preferences.edit {
                val key = key(WITHDRAWN_PREFIX, binding)
                if (withdrawn) putBoolean(key, true) else remove(key)
            }
        }
        return changed
    }

    private fun key(prefix: String, binding: ExchangeBinding) = "$prefix|${binding.sourceKey}|${binding.resourceId}"

    private companion object {
        const val FILE_NAME = "exchange_resource_peers"
        const val PEER_PREFIX = "peer"
        const val WITHDRAWN_PREFIX = "withdrawn"
    }
}
