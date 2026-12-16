package com.sza.fastmediasorter.data.cloud.helpers

/**
 * The key a Dropbox resource (`credentialsId`) and its stored token are filed under (FMSAND-5673).
 *
 * Dropbox's `account_id` is the identity. An e-mail is neither unique nor stable: one e-mail can own
 * several Dropbox accounts or workspaces, and a user can change it. Older builds keyed everything by
 * the e-mail, so a key that is not an account id is such a legacy key; it is resolved through the
 * token stored under it, never by comparing it with a live account's e-mail.
 */
object DropboxAccountKeys {

    /** Dropbox documents every user `account_id` with this prefix. */
    private const val ACCOUNT_ID_PREFIX = "dbid:"

    fun isAccountId(key: String?): Boolean = key?.startsWith(ACCOUNT_ID_PREFIX) == true

    /** The account picker label: two accounts sharing one e-mail differ by their team. */
    fun label(email: String, teamName: String?): String =
        if (teamName.isNullOrBlank()) email else "$email ($teamName)"
}
