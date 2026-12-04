package com.sza.fastmediasorter.domain.usecase

import java.util.Locale

/**
 * Finds the resource a network file belongs to, so its own credential row is used.
 *
 * One server can hold a credential row per user, and a lookup by server key returns whichever row
 * comes first. The resource whose path is the longest prefix of the file path owns the file, and its
 * `credentialsId` names the right row.
 */
object ResourcePathCredentialMatcher {

    private const val SMB_DEFAULT_PORT = 445
    private const val SFTP_DEFAULT_PORT = 22
    private const val FTP_DEFAULT_PORT = 21

    private val defaultPorts = mapOf(
        "smb" to SMB_DEFAULT_PORT,
        "sftp" to SFTP_DEFAULT_PORT,
        "ftp" to FTP_DEFAULT_PORT
    )

    /** A resource path and the credential id stored on that resource. */
    data class ResourceRef(val path: String, val credentialsId: String?)

    /** Credential id of the resource with the longest path that contains [filePath], or null. */
    fun match(filePath: String, resources: List<ResourceRef>): String? {
        val file = normalize(filePath) ?: return null
        return resources
            .asSequence()
            .filter { !it.credentialsId.isNullOrBlank() }
            .mapNotNull { ref -> normalize(ref.path)?.let { it to ref.credentialsId } }
            .filter { (root, _) -> file == root || file.startsWith("$root/") }
            .maxByOrNull { (root, _) -> root.length }
            ?.second
    }

    /** Lower-cased scheme and host, default port dropped, trailing slashes dropped; null for a non-network path. */
    internal fun normalize(path: String): String? {
        val groups = networkPath.matchEntire(path)?.groups ?: return null
        val scheme = groups["scheme"]?.value.orEmpty().lowercase(Locale.ROOT)
        return defaultPorts[scheme]?.let { defaultPort ->
            val host = groups["host"]?.value.orEmpty().lowercase(Locale.ROOT)
            val port = groups["port"]?.value?.toIntOrNull()
            val hostPort = if (port == null || port == defaultPort) host else "$host:$port"
            "$scheme://$hostPort${groups["tail"]?.value.orEmpty().trimEnd('/')}"
        }
    }

    private val networkPath =
        // A user prefix names who to log in as, not which resource; java.io.File folds "://" to ":/".
        Regex("""^(?<scheme>[A-Za-z]+):/+(?:[^/@]*@)?(?<host>[^/:@]+)(?::(?<port>\d*))?(?<tail>/.*)?$""")
}
