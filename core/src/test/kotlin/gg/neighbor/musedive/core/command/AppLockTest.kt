// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.command

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppLockTest {
    @Test
    fun defaultsLimitYoutubeTo20MinAndGroupGamesSocialOnly() {
        val policy = AppLockPolicy()
        assertEquals(20, policy.rules[AppLockPolicy.YOUTUBE_PACKAGE]?.dailyLimitMinutes)
        assertEquals(AppGroup.GAMES, AppLockClassifier.classify("com.supercell.clashroyale", -1))
        assertEquals(AppGroup.GAMES, AppLockClassifier.classify("com.example.game", 0))
        assertEquals(AppGroup.SOCIAL, AppLockClassifier.classify("com.instagram.android", -1))
        assertEquals(AppGroup.UNGROUPED, AppLockClassifier.classify("com.google.android.apps.maps", -1))

        val installed = listOf(
            InstalledAppMeta(AppLockPolicy.YOUTUBE_PACKAGE, "YouTube", AppGroup.UNGROUPED),
            InstalledAppMeta("com.supercell.clashroyale", "Clash Royale", AppGroup.GAMES),
            InstalledAppMeta("com.miHoYo.GenshinImpact", "Genshin", AppGroup.GAMES),
            InstalledAppMeta("com.instagram.android", "Instagram", AppGroup.SOCIAL),
            InstalledAppMeta("com.google.android.apps.maps", "Maps", AppGroup.UNGROUPED),
        )
        val detected = installed.associate { it.packageName to it.detectedGroup }

        // Maps (ungrouped) stays unlimited even after heavy use.
        val maps = AppLockEvaluator.evaluate("com.google.android.apps.maps", AppGroup.UNGROUPED, policy, mapOf("com.google.android.apps.maps" to 99_999), detected, 10_000L)
        assertFalse(maps.locked)

        // YouTube locks at 20 min (1200 sec).
        assertFalse(AppLockEvaluator.evaluate(AppLockPolicy.YOUTUBE_PACKAGE, AppGroup.UNGROUPED, policy, mapOf(AppLockPolicy.YOUTUBE_PACKAGE to 1199), detected, 10_000L).locked)
        assertTrue(AppLockEvaluator.evaluate(AppLockPolicy.YOUTUBE_PACKAGE, AppGroup.UNGROUPED, policy, mapOf(AppLockPolicy.YOUTUBE_PACKAGE to 1200), detected, 10_000L).locked)

        // Shared Games pool: 35 min Clash + 25 min Genshin = 60 min -> locks ALL games including newly installed ones!
        val usage = mapOf("com.supercell.clashroyale" to 35 * 60, "com.miHoYo.GenshinImpact" to 25 * 60)
        val locked = AppLockEvaluator.lockedPackages(installed + InstalledAppMeta("com.roblox.client", "Roblox", AppGroup.GAMES), policy, usage, 10_000L)
        assertTrue("com.supercell.clashroyale" in locked)
        assertTrue("com.miHoYo.GenshinImpact" in locked)
        assertTrue("com.roblox.client" in locked)
        assertFalse("com.instagram.android" in locked)
        assertFalse("com.google.android.apps.maps" in locked)
    }

    @Test
    fun overridesMoveGroupAndProtectedPackagesWork() {
        val policy = AppLockPolicy(
            gamesLimitMinutes = 30,
            rules = AppLockPolicy.defaultRules() + mapOf(
                "com.supercell.clashroyale" to AppLockRule("com.supercell.clashroyale", mode = AppOverrideMode.UNLIMITED),
                "com.example.chat" to AppLockRule("com.example.chat", manualGroup = AppGroup.SOCIAL, mode = AppOverrideMode.INHERIT),
                "com.android.settings" to AppLockRule("com.android.settings", mode = AppOverrideMode.BLOCK),
            ),
        )
        val detected = mapOf(
            "com.supercell.clashroyale" to AppGroup.GAMES,
            "com.miHoYo.GenshinImpact" to AppGroup.GAMES,
            "com.example.chat" to AppGroup.UNGROUPED,
        )
        val usage = mapOf("com.supercell.clashroyale" to 40 * 60, "com.miHoYo.GenshinImpact" to 10 * 60)

        // Unlimited override exempts Clash from locking and from eating the shared Games pool.
        assertFalse(AppLockEvaluator.evaluate("com.supercell.clashroyale", AppGroup.GAMES, policy, usage, detected, 10_000L).locked)
        assertFalse(AppLockEvaluator.evaluate("com.miHoYo.GenshinImpact", AppGroup.GAMES, policy, usage, detected, 10_000L).locked)

        // Protected system packages can never be locked.
        assertFalse(AppLockEvaluator.evaluate("com.android.settings", AppGroup.UNGROUPED, policy, emptyMap(), detected, 10_000L).locked)

        // Manual group move puts com.example.chat into SOCIAL.
        assertEquals(AppGroup.SOCIAL, AppLockEvaluator.effectiveGroup("com.example.chat", AppGroup.UNGROUPED, policy))
    }

    @Test
    fun ownerPinHashAndJsonRoundTripPreservePolicy() {
        val salt = OwnerPinCrypto.createSaltHex()
        val hash = OwnerPinCrypto.hashPin("2468", salt)
        assertTrue(OwnerPinCrypto.verifyPin("2468", salt, hash))
        assertFalse(OwnerPinCrypto.verifyPin("1234", salt, hash))

        val original = AppLockPolicy(
            enabled = true,
            gamesLimitMinutes = 45,
            socialLimitMinutes = null,
            ownerPinHash = hash,
            ownerPinSalt = salt,
            hideFromRecents = true,
        )
        val decoded = AppLockJson.decodePolicy(AppLockJson.encodePolicy(original))
        assertEquals(original, decoded)
    }
}
