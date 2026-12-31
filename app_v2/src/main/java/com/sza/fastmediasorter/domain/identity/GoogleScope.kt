package com.sza.fastmediasorter.domain.identity

import com.google.gson.annotations.SerializedName

/**
 * Strongly-typed wrapper for a Google OAuth 2.0 scope URI.
 *
 * Per Google's 2026-12-21 reply (`FMSAND-0639`), the full Drive scopes defined here
 * ([DRIVE], [DRIVE_READONLY]) are RESTRICTED scopes requiring annual ADA-CASA AL1 security
 * assessment even for purely client-only applications with no developer backend.
 *
 * Channel separation is enforced through [GoogleDriveScopePolicy]:
 * - Play flavors (`standard`, `photos`, `legacy`, `xr`) request only non-sensitive [DRIVE_FILE]
 *   plus [DRIVE_APPDATA] and identity scopes (`src/driveFullScopeDisabled`), avoiding CASA.
 * - Sideload flavors (`noLegal`, `vr`) retain [DRIVE], [DRIVE_READONLY], and [DRIVE_APPDATA]
 *   (`src/driveFullScope`) against a separate unverified Google Cloud project.
 *
 * No additional restricted scopes (Gmail, Photos, YouTube user-data) may be added here without
 * an explicit separate ticket.
 *
 * @see <a href="https://developers.google.com/identity/protocols/oauth2/scopes">Google OAuth 2.0 Scopes</a>
 * @see <a href="https://developers.google.com/identity/protocols/oauth2/production-readiness/restricted-scope-verification">Restricted scope verification</a>
 */
// S1657: a scope reaches Gson boxed, as an element of PrimaryGoogleAccount.grantedScopes, so what is written
// to the encrypted preferences is this class's backing field and not the scope URI on its own. The field name
// is an ordinary identifier that R8 renames, which would desync the stored binding across an app update -
// pinning it is the same fix as on the enclosing model, applied where the name actually travels.
@JvmInline value class GoogleScope(@SerializedName("value") val value: String) {
    companion object {
        /**
         * Full read-write access to user's Drive. RESTRICTED scope requiring annual ADA-CASA AL1
         * (even for client-only apps, per Google's 2026-12-21 reply). Sideload flavors only.
         */
        val DRIVE = GoogleScope("https://www.googleapis.com/auth/drive")

        /**
         * Read-only access to user's Drive metadata + content. RESTRICTED scope requiring annual
         * ADA-CASA AL1 (even for client-only apps, per Google's 2026-12-21 reply). Sideload flavors only.
         */
        val DRIVE_READONLY = GoogleScope("https://www.googleapis.com/auth/drive.readonly")

        /** Non-sensitive per-file access to files created or opened by this app (no CASA required). */
        val DRIVE_FILE = GoogleScope("https://www.googleapis.com/auth/drive.file")

        /**
         * S3040: the app's own isolated `appDataFolder` space. NOT a restricted or sensitive scope
         * per Google's scope table - it grants no sight of the user's own documents, which is why
         * the cross-device transfer queue lives there rather than in the browsable Drive tree.
         */
        val DRIVE_APPDATA = GoogleScope("https://www.googleapis.com/auth/drive.appdata")

        /** User's primary email address. */
        val EMAIL = GoogleScope("email")

        /** Basic profile information (name, photo URL). */
        val PROFILE = GoogleScope("profile")

        /** Required for ID token issuance via Credential Manager. */
        val OPENID = GoogleScope("openid")
    }
}
