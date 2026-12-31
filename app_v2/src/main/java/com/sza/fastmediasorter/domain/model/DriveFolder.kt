package com.sza.fastmediasorter.domain.model

/** One Google Drive folder as the folder picker lists it. */
data class DriveFolder(val id: String, val name: String, val mimeType: String?)

/** Answer to a Google Drive folder request made for one account. */
sealed interface DriveFoldersResult<out T> {
    data class Success<T>(val value: T) : DriveFoldersResult<T>

    /** The account has no usable session, so the user has to sign in to it. */
    data object SignInRequired : DriveFoldersResult<Nothing>

    /** Drive refused or could not be reached; what it said is in the log. */
    data object Failed : DriveFoldersResult<Nothing>

    /** The request did not succeed and the device has no internet, so the account is not to blame. */
    data object Offline : DriveFoldersResult<Nothing>
}
