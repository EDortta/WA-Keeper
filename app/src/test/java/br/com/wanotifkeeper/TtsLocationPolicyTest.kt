package br.com.wanotifkeeper

import org.junit.Assert.assertEquals
import org.junit.Test

class TtsLocationPolicyTest {
    private fun place(mode: Prefs.TtsLocationMode, lat: Double = -23.55, lon: Double = -46.63) =
        Prefs.TtsLocationPlace(1L, "teste", lat, lon, 150f, mode)

    @Test fun outsideConfiguredPlaceRemainsAutomatic() {
        assertEquals(
            TtsLocationPolicy.Decision.AUTO,
            TtsLocationPolicy.decision(listOf(place(Prefs.TtsLocationMode.ALWAYS)), -23.56, -46.63)
        )
    }

    @Test fun silentPlaceOverridesMotionAndAlwaysPlace() {
        assertEquals(
            TtsLocationPolicy.Decision.SILENT,
            TtsLocationPolicy.decision(
                listOf(place(Prefs.TtsLocationMode.ALWAYS), place(Prefs.TtsLocationMode.SILENT)),
                -23.55,
                -46.63
            )
        )
    }

    @Test fun alwaysPlaceMatchesStationaryLocation() {
        assertEquals(
            TtsLocationPolicy.Decision.ALWAYS,
            TtsLocationPolicy.decision(listOf(place(Prefs.TtsLocationMode.ALWAYS)), -23.55001, -46.63001)
        )
    }

    @Test fun geofenceButtonCanSilenceAnAlwaysPlace() {
        assertEquals(
            false,
            TtsLocationPolicy.effectiveAllowed(
                decision = TtsLocationPolicy.Decision.ALWAYS,
                motion = true,
                manual = true,
                geofenceOverride = false
            )
        )
    }

    @Test fun geofenceButtonCanEnableASilentPlace() {
        assertEquals(
            true,
            TtsLocationPolicy.effectiveAllowed(
                decision = TtsLocationPolicy.Decision.SILENT,
                motion = false,
                manual = false,
                geofenceOverride = true
            )
        )
    }

    @Test fun overrideDoesNotReplaceAutomaticRuleOutsideGeofence() {
        assertEquals(
            false,
            TtsLocationPolicy.effectiveAllowed(
                decision = TtsLocationPolicy.Decision.AUTO,
                motion = false,
                manual = false,
                geofenceOverride = true
            )
        )
        assertEquals(
            true,
            TtsLocationPolicy.effectiveAllowed(
                decision = TtsLocationPolicy.Decision.AUTO,
                motion = true,
                manual = false,
                geofenceOverride = false
            )
        )
    }

    @Test fun leavingPlaceChangesItsGeofenceScope() {
        val places = listOf(place(Prefs.TtsLocationMode.ALWAYS))
        assertEquals(setOf(1L), TtsLocationPolicy.state(places, -23.55, -46.63).matchingPlaceIds)
        assertEquals(emptySet<Long>(), TtsLocationPolicy.state(places, -23.56, -46.63).matchingPlaceIds)
    }
}
