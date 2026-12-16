package com.sza.fastmediasorter.domain.cloud

/** Lists cloud accounts cached by a provider SDK (such as MSAL) for the add-resource account picker. */
interface CloudCachedAccountSource {
    suspend fun listCachedAccountEmails(providerName: String): List<String>
}
