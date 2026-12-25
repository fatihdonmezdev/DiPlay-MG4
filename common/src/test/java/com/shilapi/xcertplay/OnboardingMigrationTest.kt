package com.shilapi.xcertplay

import android.content.Context
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class OnboardingMigrationTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val appPrefs get() = context.getSharedPreferences("diplay", Context.MODE_PRIVATE)
    private val airplayPrefs get() = context.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE)

    @Before fun clearPrefs() {
        appPrefs.edit().clear().apply()
        airplayPrefs.edit().clear().apply()
    }

    @Test fun freshInstallNeedsOnboarding() {
        assertFalse(DiPlayPreferences.setupCompletedOrMigrate(context))
    }

    @Test fun completedOnboardingIsRememberedAcrossUpdates() {
        DiPlayPreferences.markSetupCompleted(context)
        assertTrue(DiPlayPreferences.setupCompletedOrMigrate(context))
        assertTrue(appPrefs.getBoolean("setup_completed", false))
    }

    @Test fun otaUpgradeWithSavedHotspotSkipsOnboarding() {
        AirPlayPersistence.saveManualHotspotSsid(context, "MG4 Hotspot")
        assertTrue(DiPlayPreferences.setupCompletedOrMigrate(context))
        assertTrue(appPrefs.getBoolean("setup_completed", false))
    }

    @Test fun otaUpgradeWithExistingPairingSkipsOnboarding() {
        airplayPrefs.edit().putString("identity_private", "legacy").apply()
        assertTrue(DiPlayPreferences.setupCompletedOrMigrate(context))
        assertTrue(appPrefs.getBoolean("setup_completed", false))
    }

    @Test fun otaUpgradeWithSavedPhoneSkipsOnboarding() {
        DiPlayPreferences.savePhone(context, "AA:BB:CC:DD:EE:FF", "iPhone")
        assertTrue(DiPlayPreferences.setupCompletedOrMigrate(context))
        assertTrue(appPrefs.getBoolean("setup_completed", false))
    }
}
