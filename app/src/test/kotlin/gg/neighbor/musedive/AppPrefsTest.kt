package gg.neighbor.musedive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class AppPrefsTest {
    @Test fun essentialPrefsSurviveReopeningPreferences() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = AppPrefs(app)
        assertFalse(prefs.agreed.value)
        assertFalse(prefs.shouldRun)
        assertFalse(prefs.backgroundDisplay.value)

        prefs.setAgreed(true)
        prefs.shouldRun = true
        prefs.setPaused(true)
        prefs.setBlocked(setOf("com.example.bank"))
        prefs.setBackgroundDisplay(true)

        val reloaded = AppPrefs(app)
        assertTrue(reloaded.agreed.value)
        assertTrue(reloaded.shouldRun)
        assertTrue(reloaded.policy.value.paused)
        assertEquals(setOf("com.example.bank"), reloaded.policy.value.blockedPackages)
        assertTrue(reloaded.backgroundDisplay.value)
    }

    @Test fun lockAllAndOfflineQueuePrefsPersist() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = AppPrefs(app)
        prefs.saveLockAllStateJson("""{"active":true,"mode":"except_camera_gallery"}""")
        prefs.saveLockScheduleJson("""{"enabled":true,"night_lock_time":"23:30","morning_unlock_time":"06:00"}""")
        prefs.saveExtraTimeJson("""{"date":"2026-12-29","bonuses":{"group:games":15}}""")
        prefs.saveUsageFloorJson("""{"com.google.android.youtube":600}""")
        prefs.saveAppliedRequestIds(listOf("req-1", "req-2"))
        prefs.saveParentPendingQueueJson("""[{"id":"q1","kind":"lock_all"}]""")
        prefs.saveParentChildLastSeenMs(123_456_789L)

        val reloaded = AppPrefs(app)
        assertEquals("""{"active":true,"mode":"except_camera_gallery"}""", reloaded.loadLockAllStateJson())
        assertEquals("""{"enabled":true,"night_lock_time":"23:30","morning_unlock_time":"06:00"}""", reloaded.loadLockScheduleJson())
        assertEquals("""{"date":"2026-12-29","bonuses":{"group:games":15}}""", reloaded.loadExtraTimeJson())
        assertEquals("""{"com.google.android.youtube":600}""", reloaded.loadUsageFloorJson())
        assertEquals(listOf("req-1", "req-2"), reloaded.loadAppliedRequestIds())
        assertEquals("""[{"id":"q1","kind":"lock_all"}]""", reloaded.loadParentPendingQueueJson())
        assertEquals(123_456_789L, reloaded.loadParentChildLastSeenMs())
    }
}
