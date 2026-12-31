package com.sza.fastmediasorter.data.remotecontrol

import com.sza.fastmediasorter.domain.remotecontrol.RemoteAccessLevel
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandGrantTable
import com.sza.fastmediasorter.domain.remotecontrol.RemoteConfirm
import com.sza.fastmediasorter.domain.remotecontrol.RemoteConsentMode
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerGrant
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerKey
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteControlDecisionStoreTest {
    @Test
    fun `the store is not the exported settings store`() {
        assertNotEquals("settings", RemoteControlDecisionStore.STORE_NAME)
    }

    @Test
    fun `a new grant carries only safe with always`() {
        val specs = listOf(
            RemoteVerbSpec("status", "status", RemoteRiskClass.SAFE, RemoteConfirm.GRANT),
            RemoteVerbSpec("device screenshot", "shot", RemoteRiskClass.READS_USER_DATA, RemoteConfirm.GRANT),
        )
        val grant = RemoteControllerGrant.defaultFor("dev", "Laptop", specs)

        assertEquals(RemoteAccessLevel.ALWAYS, grant.levelFor(specs[0], specs))
        assertEquals(RemoteAccessLevel.NO_ACCESS, grant.levelFor(specs[1], specs))
        assertEquals(RemoteConsentMode.ASK, RemoteControllerGrant.defaultMode(RemoteRiskClass.LEAVES_MACHINE))
    }

    @Test
    fun `grants round-trip through the v2 codec and keep backward-compatible v1 summary`() {
        val grants = listOf(
            RemoteControllerGrant(
                deviceId = "dev",
                deviceName = "Laptop",
                classes = mapOf(
                    RemoteRiskClass.SAFE to RemoteConsentMode.ALWAYS,
                    RemoteRiskClass.LEAVES_MACHINE to RemoteConsentMode.ASK,
                ),
                verbs = mapOf(
                    "status" to RemoteAccessLevel.ALWAYS,
                    "share add" to RemoteAccessLevel.ASK,
                ),
            ),
        )

        assertEquals(grants, RemoteControllerGrantCodec.decodeV2(RemoteControllerGrantCodec.encodeV2(grants)))
    }

    @Test
    fun `unreadable v2 level fails closed to no-access while v1 reads as ask`() {
        val rawV1 = """{"v":1,"grants":[{"deviceId":"dev","classes":{"safe":"sometimes","teleport":"always"}}]}"""
        val grantV1 = RemoteControllerGrantCodec.decode(rawV1).single()
        assertEquals(mapOf(RemoteRiskClass.SAFE to RemoteConsentMode.ASK), grantV1.classes)

        val rawV2 = """{"v":2,"grants":[{"deviceId":"dev","verbs":{"status":"sometimes"}}]}"""
        val grantV2 = RemoteControllerGrantCodec.decodeV2(rawV2).single()
        assertEquals(mapOf("status" to RemoteAccessLevel.NO_ACCESS), grantV2.verbs)
    }

    @Test
    fun `v1 grant migrates without widening and mirrors lowest class level`() {
        val specs = listOf(
            RemoteVerbSpec("status", "status", RemoteRiskClass.SAFE, RemoteConfirm.GRANT),
            RemoteVerbSpec("device screenshot", "shot", RemoteRiskClass.READS_USER_DATA, RemoteConfirm.GRANT),
            RemoteVerbSpec("resource list", "res", RemoteRiskClass.READS_USER_DATA, RemoteConfirm.GRANT),
        )
        val legacy = RemoteControllerGrant(
            "dev",
            "Laptop",
            mapOf(
                RemoteRiskClass.SAFE to RemoteConsentMode.ALWAYS,
                RemoteRiskClass.READS_USER_DATA to RemoteConsentMode.ASK,
            ),
        )
        val migrated = RemoteCommandGrantTable.migrateLegacyGrant(legacy, specs)
        assertEquals(RemoteAccessLevel.ASK, migrated.levelFor(specs[1], specs))
        assertEquals(RemoteAccessLevel.ASK, migrated.levelFor(specs[2], specs))
    }

    @Test
    fun `an unknown version or broken text grants nothing`() {
        assertTrue(RemoteControllerGrantCodec.decode("""{"v":2,"grants":[{"deviceId":"dev"}]}""").isEmpty())
        assertTrue(RemoteControllerGrantCodec.decodeV2("""{"v":99,"grants":[{"deviceId":"dev"}]}""").isEmpty())
        assertTrue(RemoteControllerGrantCodec.decodeV3("""{"v":2,"grants":[{"deviceId":"dev"}]}""").isEmpty())
        assertTrue(RemoteControllerGrantCodec.decodeV2("not json").isEmpty())
        assertTrue(RemoteControllerGrantCodec.decodeV3("not json").isEmpty())
    }

    @Test
    fun `v3 codec keeps server and drive grants with same deviceId separate and fails closed on unknown transport`() {
        val grants = listOf(
            RemoteControllerGrant(
                deviceId = "dev",
                deviceName = "Laptop",
                verbs = mapOf("status" to RemoteAccessLevel.ALWAYS),
                transport = RemoteTransport.SERVER,
            ),
            RemoteControllerGrant(
                deviceId = "dev",
                deviceName = "Laptop",
                verbs = mapOf("status" to RemoteAccessLevel.ASK),
                transport = RemoteTransport.VIA_GD,
            ),
        )

        val decoded = RemoteControllerGrantCodec.decodeV3(RemoteControllerGrantCodec.encodeV3(grants))
        assertEquals(grants, decoded)

        val unknownTransport = """
            {"v":3,"grants":[
              {"deviceId":"dev","transport":"bluetooth","verbs":{"status":"always"}},
              {"deviceId":"dev","verbs":{"status":"always"}},
              {"deviceId":"dev","transport":"drive","verbs":{"status":"ask"}}
            ]}
        """.trimIndent()
        val filtered = RemoteControllerGrantCodec.decodeV3(unknownTransport)
        assertEquals(1, filtered.size)
        assertEquals(RemoteTransport.VIA_GD, filtered.single().transport)
    }

    @Test
    fun `new-devices template seen and blocked codecs round-trip per carrier and fail closed`() {
        val templates = mapOf(
            RemoteTransport.SERVER to mapOf("status" to RemoteAccessLevel.ALWAYS),
            RemoteTransport.VIA_GD to mapOf("status" to RemoteAccessLevel.ASK),
        )
        assertEquals(
            templates,
            RemoteNewDeviceTemplateCodec.decodeTemplates(RemoteNewDeviceTemplateCodec.encodeTemplates(templates)),
        )
        val broken = """{"v":1,"templates":{"unknown":{"status":"always"},"server":{"status":"bad"}}}"""
        assertTrue(RemoteNewDeviceTemplateCodec.decodeTemplates(broken).isEmpty())

        val seen = mapOf(
            RemoteControllerKey("pc-1", RemoteTransport.SERVER) to "kem-1",
            RemoteControllerKey("pc-2", RemoteTransport.VIA_GD) to "kem-2",
        )
        assertEquals(seen, RemoteNewDeviceTemplateCodec.decodeSeen(RemoteNewDeviceTemplateCodec.encodeSeen(seen)))

        val blocked = setOf(
            RemoteControllerKey("pc-1", RemoteTransport.SERVER),
            RemoteControllerKey("pc-2", RemoteTransport.VIA_GD),
        )
        assertEquals(
            blocked,
            RemoteNewDeviceTemplateCodec.decodeKeySet(RemoteNewDeviceTemplateCodec.encodeKeySet(blocked)),
        )
    }
}
