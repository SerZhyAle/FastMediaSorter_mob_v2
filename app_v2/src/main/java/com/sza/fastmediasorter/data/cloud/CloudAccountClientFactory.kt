package com.sza.fastmediasorter.data.cloud

/**
 * Creates cloud clients that hold a session of their own, one per account.
 *
 * The contract lives in `src/main` because the registry does, while the SDK-backed clients exist
 * only in the `cloudSdk` source set; the `cloudNoSdk` implementation returns null so a flavor
 * without the SDKs answers "sign-in required" instead of failing at runtime. Every call returns a
 * new, unscoped instance - a shared one would bring back the single live session this exists to remove.
 */
interface CloudAccountClientFactory {

    /** A new Dropbox client with no session, or null when the build carries no Dropbox SDK. */
    fun createDropbox(): DropboxClient?

    /**
     * A new Google Drive client answering for [boundAccount] only, with a browser credential holder
     * of its own, or null when the build carries no AppAuth.
     */
    fun createGoogleDrive(boundAccount: String): GoogleDriveRestClient?

    /**
     * A new OneDrive client answering for [boundAccount] only, backed by the shared MSAL
     * multi-account provider, or null when the build carries no MSAL SDK.
     */
    fun createOneDrive(boundAccount: String): OneDriveRestClient?
}
