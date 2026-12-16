package com.sza.fastmediasorter.domain.model

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject

/**
 * Producer of the contract artifact `anywhere-access/vectors/descriptor-v2.json`
 * (ANYWHERE-ACCESS 1.1 section 4 and amendment M, DEVICE-EXCHANGE 1.34 item HO).
 * Every positive and record-access code is encoded by [SftpPairingPayload.encode], so
 * [render] reproduces `descriptor_v2_vectors.json` byte for byte.
 */
object SftpPairingPayloadVectorsGenerator {

    private const val DEFAULT_PORT = 2022
    private const val DEFAULT_USER = "fms"
    private const val DEFAULT_PASS = "k7PmQ2wXr9TzS4vGnHb3JdLe"
    private const val DEFAULT_FP = "SHA256:8f6TQvCbXjDMOyu4A9JzKcWlEHmR5pNsGgVaU2wYqhk"
    private const val DEFAULT_FP_ENCODED = "SHA256%3A8f6TQvCbXjDMOyu4A9JzKcWlEHmR5pNsGgVaU2wYqhk"
    private const val DEFAULT_EXCHANGE = "relay.example.net:44022"
    private const val DEFAULT_EXCHANGE_ENCODED = "relay.example.net%3A44022"
    private const val DEFAULT_SHARE_ID = "q3Vb7YtK0xP2mN9sLfR4wA"
    private const val IPV6_EXCHANGE = "[2001:db8::7]:44022"
    private const val ZERO_SHARE_ID = "AAAAAAAAAAAAAAAAAAAAAA"
    private const val HOST_PRIMARY = "192.168.1.23"
    private const val HOST_SECONDARY = "100.64.0.7"
    private const val HOST_MALFORMED_LIST = ",192.168.1.5"
    private const val BAD_PORT = 70_000
    private const val RUNG_ONE = 1

    fun generate(): JsonObject = JsonObject().apply {
        addProperty("contract", "ANYWHERE-ACCESS")
        addProperty("section", "4")
        addProperty("rung", RUNG_ONE)
        addProperty("producer", "FastMediaSorter Android (SftpPairingPayload, CompanionAccessPathDto)")
        add("notes", notes())
        add("valid", valid())
        add("v1IgnoresV2Keys", v1IgnoresV2Keys())
        add("recordAccessOnly", recordAccessOnly())
        add("refused", refused())
        add("fmscfgTunnelPath", fmscfgTunnelPath())
    }

    fun render(root: JsonObject): String =
        GsonBuilder().serializeNulls().setPrettyPrinting().disableHtmlEscaping().create().toJson(root) + "\n"

    private fun notes(): JsonArray = JsonArray().apply {
        add("Every valid code decodes to its fields and re-encodes byte for byte.")
        add(
            "Values are URL-encoded (application/x-www-form-urlencoded, UTF-8); " +
                "the host list separator ',' and the share id are written raw.",
        )
        add("A code without x, sid and drv is always written with the FMSSFTP1 prefix.")
        add("Every refused code decodes to nothing.")
        add("A FMSSFTP1 code is read by the v1 rules only: v2 keys inside it are ignored.")
        add(
            "Since 1.1 (amendment M): an FMSSFTP2 code may have an empty h when x+sid or drv=1 is present; " +
                "an empty element in a host list is refused.",
        )
        add(
            "recordAccessOnly codes carry empty h alone and are valid only as DEVICE-EXCHANGE resource " +
                "access.descriptor (1.34 item HO); phone-code intake refuses them.",
        )
    }

    private fun valid(): JsonArray = JsonArray().apply {
        add(
            vector(
                name = "v1-unchanged",
                payload = payload(hosts = listOf(HOST_PRIMARY)),
            ),
        )
        add(
            vector(
                name = "v2-server-channel",
                payload = payload(
                    hosts = listOf(HOST_PRIMARY),
                    exchange = DEFAULT_EXCHANGE,
                    shareId = DEFAULT_SHARE_ID,
                ),
            ),
        )
        add(
            vector(
                name = "v2-server-and-drive-two-hosts",
                payload = payload(
                    hosts = listOf(HOST_PRIMARY, HOST_SECONDARY),
                    exchange = DEFAULT_EXCHANGE,
                    shareId = DEFAULT_SHARE_ID,
                    drive = true,
                ),
            ),
        )
        add(
            vector(
                name = "v2-drive-only-key-login",
                payload = payload(hosts = listOf(HOST_PRIMARY), password = null, drive = true),
            ),
        )
        add(
            vector(
                name = "v2-ipv6-exchange",
                payload = payload(
                    hosts = listOf(HOST_PRIMARY),
                    exchange = IPV6_EXCHANGE,
                    shareId = ZERO_SHARE_ID,
                ),
            ),
        )
        add(
            vector(
                name = "v2-empty-hosts-server-channel",
                payload = payload(hosts = emptyList(), exchange = DEFAULT_EXCHANGE, shareId = DEFAULT_SHARE_ID),
            ),
        )
        add(
            vector(
                name = "v2-empty-hosts-drive-only",
                payload = payload(hosts = emptyList(), password = null, drive = true),
            ),
        )
    }

    private fun v1IgnoresV2Keys(): JsonArray = JsonArray().apply {
        val basePayload = payload(hosts = listOf(HOST_PRIMARY))
        val v1Base = basePayload.encode()
        val withV2Keys = "$v1Base&x=$DEFAULT_EXCHANGE_ENCODED&sid=$DEFAULT_SHARE_ID&drv=1"
        add(
            JsonObject().apply {
                addProperty("code", withV2Keys)
                addProperty("reencoded", v1Base)
            },
        )
    }

    private fun recordAccessOnly(): JsonArray = JsonArray().apply {
        val emptyDirect = payload(hosts = emptyList())
        val v1Code = emptyDirect.encode()
        val v2Code = SftpPairingPayload.PREFIX_V2 + v1Code.removePrefix(SftpPairingPayload.PREFIX)
        add(vector(name = "v1-empty-hosts-record-access", payload = emptyDirect, codeOverride = v1Code))
        add(vector(name = "v2-empty-hosts-record-access", payload = emptyDirect, codeOverride = v2Code))
    }

    private fun refused(): JsonArray = JsonArray().apply {
        val v2Base = "${SftpPairingPayload.PREFIX_V2}h=$HOST_PRIMARY&p=$DEFAULT_PORT" +
            "&u=$DEFAULT_USER&pw=$DEFAULT_PASS&fp=$DEFAULT_FP_ENCODED"
        val emptyV1 = payload(hosts = emptyList()).encode()
        val emptyV2 = SftpPairingPayload.PREFIX_V2 + emptyV1.removePrefix(SftpPairingPayload.PREFIX)
        add(refusedCase("exchange without share id", "$v2Base&x=$DEFAULT_EXCHANGE_ENCODED"))
        add(refusedCase("share id without exchange", "$v2Base&sid=$DEFAULT_SHARE_ID"))
        add(
            refusedCase(
                "share id spare bits not zero",
                "$v2Base&x=$DEFAULT_EXCHANGE_ENCODED&sid=q3Vb7YtK0xP2mN9sLfR4wB",
            ),
        )
        add(
            refusedCase(
                "share id padded",
                "$v2Base&x=$DEFAULT_EXCHANGE_ENCODED&sid=$DEFAULT_SHARE_ID%3D%3D",
            ),
        )
        add(refusedCase("exchange without port", "$v2Base&x=relay.example.net&sid=$DEFAULT_SHARE_ID"))
        add(
            refusedCase(
                "exchange port out of range",
                "$v2Base&x=relay.example.net%3A$BAD_PORT&sid=$DEFAULT_SHARE_ID",
            ),
        )
        add(
            refusedCase(
                "bare IPv6 exchange",
                "$v2Base&x=2001%3Adb8%3A%3A7%3A44022&sid=$DEFAULT_SHARE_ID",
            ),
        )
        add(refusedCase("drive marker not 1", "$v2Base&drv=true"))
        add(
            refusedCase(
                "v1 field missing",
                "${SftpPairingPayload.PREFIX_V2}h=$HOST_PRIMARY&p=$DEFAULT_PORT&u=$DEFAULT_USER&drv=1",
            ),
        )
        add(refusedCase("v1 empty hosts without tunnel or drive", emptyV1))
        add(refusedCase("v2 empty hosts without tunnel or drive", emptyV2))
        add(
            refusedCase(
                "empty element in host list",
                "${SftpPairingPayload.PREFIX_V2}h=$HOST_MALFORMED_LIST&p=$DEFAULT_PORT&u=$DEFAULT_USER" +
                    "&pw=$DEFAULT_PASS&fp=$DEFAULT_FP_ENCODED" +
                    "&x=$DEFAULT_EXCHANGE_ENCODED&sid=$DEFAULT_SHARE_ID",
            ),
        )
    }

    private fun fmscfgTunnelPath(): JsonObject = JsonObject().apply {
        addProperty(
            "note",
            "schema 2; the rendezvousTunnel path is last and its host/port name the exchange server, " +
                "so a reader without the kind still accepts the file.",
        )
        val json = """{"schemaVersion":2,"resourceName":"Phone","protocol":"sftp","accessPaths":[""" +
            """{"kind":"lan","host":"$HOST_PRIMARY","port":$DEFAULT_PORT},""" +
            """{"kind":"rendezvousTunnel","host":"relay.example.net","port":44022,""" +
            """"shareId":"$DEFAULT_SHARE_ID"}],"username":"$DEFAULT_USER","password":"$DEFAULT_PASS",""" +
            """"hostKeyFingerprintSha256":"$DEFAULT_FP",""" +
            """"roots":[{"virtualPath":"/Camera","label":"Camera"}]}"""
        addProperty("json", json)
    }

    private fun payload(
        hosts: List<String>,
        password: String? = DEFAULT_PASS,
        exchange: String? = null,
        shareId: String? = null,
        drive: Boolean = false,
    ): SftpPairingPayload = SftpPairingPayload(
        hosts = hosts,
        port = DEFAULT_PORT,
        username = DEFAULT_USER,
        password = password,
        hostKeyFingerprint = DEFAULT_FP,
        exchangeEndpoint = exchange,
        shareId = shareId,
        driveChannel = drive,
    )

    private fun vector(
        name: String,
        payload: SftpPairingPayload,
        codeOverride: String? = null,
    ): JsonObject = JsonObject().apply {
        addProperty("name", name)
        addProperty("code", codeOverride ?: payload.encode())
        add("hosts", JsonArray().apply { payload.hosts.forEach(::add) })
        addProperty("port", payload.port)
        addProperty("username", payload.username)
        addStringOrNull("password", payload.password)
        addProperty("fingerprint", payload.hostKeyFingerprint)
        addStringOrNull("exchange", payload.exchangeEndpoint)
        addStringOrNull("shareId", payload.shareId)
        addProperty("drive", payload.driveChannel)
    }

    private fun refusedCase(reason: String, code: String): JsonObject = JsonObject().apply {
        addProperty("reason", reason)
        addProperty("code", code)
    }

    private fun JsonObject.addStringOrNull(key: String, value: String?) {
        if (value == null) add(key, JsonNull.INSTANCE) else addProperty(key, value)
    }
}
