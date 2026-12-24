package com.qingping.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilitySelfHealerTest {

    private val pkg = "com.qingping.app"
    private val fullCls = "com.qingping.app.service.QingPingAccessibilityService"
    private val fullEntry = "$pkg/$fullCls"
    private val shortEntry = "$pkg/.service.QingPingAccessibilityService"
    private val talkBack =
        "com.google.android.marvin.talkback/com.google.android.marvin.talkback.TalkBackService"
    private val passwordManager =
        "com.example.vault/.service.AutofillAccessibilityService"
    private val voiceAccess =
        "com.google.android.apps.accessibility.voiceaccess/com.google.android.apps.accessibility.voiceaccess.JustSpeakService"

    @Test
    fun componentShortName_compressesSamePackageAndKeepsExternalClass() {
        assertEquals(shortEntry, AccessibilitySelfHealer.componentShortName(pkg, fullCls))
        assertEquals(
            shortEntry,
            AccessibilitySelfHealer.componentShortName(pkg, ".service.QingPingAccessibilityService")
        )
        assertEquals(
            "com.demo.host/org.external.Service",
            AccessibilitySelfHealer.componentShortName("com.demo.host", "org.external.Service")
        )
    }

    @Test
    fun parseServiceTokens_trimsAndSkipsBlankSegments() {
        assertEquals(emptyList<String>(), AccessibilitySelfHealer.parseServiceTokens(null))
        assertEquals(emptyList<String>(), AccessibilitySelfHealer.parseServiceTokens(""))
        assertEquals(emptyList<String>(), AccessibilitySelfHealer.parseServiceTokens("  : :  "))
        assertEquals(
            listOf(talkBack, shortEntry),
            AccessibilitySelfHealer.parseServiceTokens(" $talkBack : :  $shortEntry  : ")
        )
    }

    @Test
    fun containsService_matchesFullShortCaseInsensitiveAndWhitespace() {
        assertTrue(AccessibilitySelfHealer.containsService(fullEntry, pkg, fullCls))
        assertTrue(AccessibilitySelfHealer.containsService(shortEntry, pkg, fullCls))
        assertTrue(
            AccessibilitySelfHealer.containsService(
                "$talkBack :  ${shortEntry.uppercase()} ",
                pkg,
                fullCls
            )
        )
        assertTrue(
            AccessibilitySelfHealer.containsService(
                "${fullEntry.uppercase()}:$passwordManager",
                pkg,
                fullCls
            )
        )
    }

    @Test
    fun containsService_returnsFalseForNullBlankOrUnrelatedServices() {
        assertFalse(AccessibilitySelfHealer.containsService(null, pkg, fullCls))
        assertFalse(AccessibilitySelfHealer.containsService("", pkg, fullCls))
        assertFalse(AccessibilitySelfHealer.containsService("   ", pkg, fullCls))
        assertFalse(
            AccessibilitySelfHealer.containsService("$talkBack:$passwordManager", pkg, fullCls)
        )
        assertFalse(
            AccessibilitySelfHealer.containsService(
                "$pkg/com.qingping.app.service.OtherAccessibilityService",
                pkg,
                fullCls
            )
        )
    }

    @Test
    fun matchesTargetComponent_rejectsPartialPrefixMatches() {
        assertFalse(
            AccessibilitySelfHealer.matchesTargetComponent(
                "$fullEntry.Extra",
                pkg,
                fullCls
            )
        )
        assertFalse(
            AccessibilitySelfHealer.matchesTargetComponent(
                "com.qingping.app.fake/.service.QingPingAccessibilityService",
                pkg,
                fullCls
            )
        )
    }

    @Test
    fun removeServiceFromSetting_preservesOtherServicesOrderAndDeduplicates() {
        val raw = listOf(
            talkBack,
            shortEntry,
            passwordManager,
            fullEntry,
            talkBack,
            voiceAccess,
            "com.google.android.marvin.talkback/.TalkBackService"
        ).joinToString(":")

        val result = AccessibilitySelfHealer.removeServiceFromSetting(raw, pkg, fullCls)
        assertEquals("$talkBack:$passwordManager:$voiceAccess", result)
        assertFalse(AccessibilitySelfHealer.containsService(result, pkg, fullCls))
    }

    @Test
    fun removeServiceFromSetting_returnsEmptyWhenOnlySelfPresent() {
        assertEquals(
            "",
            AccessibilitySelfHealer.removeServiceFromSetting(shortEntry, pkg, fullCls)
        )
        assertEquals(
            "",
            AccessibilitySelfHealer.removeServiceFromSetting(
                "$fullEntry:$shortEntry",
                pkg,
                fullCls
            )
        )
        assertEquals("", AccessibilitySelfHealer.removeServiceFromSetting(null, pkg, fullCls))
    }

    @Test
    fun addServiceToSetting_writesCleanEntryWhenEmptyOrNull() {
        assertEquals(fullEntry, AccessibilitySelfHealer.addServiceToSetting(null, pkg, fullCls))
        assertEquals(fullEntry, AccessibilitySelfHealer.addServiceToSetting("", pkg, fullCls))
        assertEquals(fullEntry, AccessibilitySelfHealer.addServiceToSetting(" : ", pkg, fullCls))
    }

    @Test
    fun addServiceToSetting_deduplicatesExistingSelfAndPreservesOthersOrder() {
        val raw = "$shortEntry:$talkBack:$fullEntry:$passwordManager:$talkBack"
        val result = AccessibilitySelfHealer.addServiceToSetting(raw, pkg, fullCls)

        assertEquals("$talkBack:$passwordManager:$fullEntry", result)
        assertEquals(3, AccessibilitySelfHealer.parseServiceTokens(result).size)
    }

    @Test
    fun repeatedToggleRoundTrips_preserveAllOtherServicesWithoutLossOrDuplication() {
        val initial = "$talkBack:$shortEntry:$passwordManager:$voiceAccess"
        var current = initial

        repeat(5) {
            val withoutSelf = AccessibilitySelfHealer.removeServiceFromSetting(current, pkg, fullCls)
            assertEquals("$talkBack:$passwordManager:$voiceAccess", withoutSelf)
            assertFalse(AccessibilitySelfHealer.containsService(withoutSelf, pkg, fullCls))

            val withSelf = AccessibilitySelfHealer.addServiceToSetting(withoutSelf, pkg, fullCls)
            assertEquals("$talkBack:$passwordManager:$voiceAccess:$fullEntry", withSelf)
            assertTrue(AccessibilitySelfHealer.containsService(withSelf, pkg, fullCls))
            current = withSelf
        }

        val finalTokens = AccessibilitySelfHealer.parseServiceTokens(current)
        assertEquals(listOf(talkBack, passwordManager, voiceAccess, fullEntry), finalTokens)
    }
}
