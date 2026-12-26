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
}
