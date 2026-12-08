package br.com.wanotifkeeper

import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.Build
import androidx.core.content.ContextCompat
import android.content.pm.PackageManager

/** Decisão de leitura por localização; sem localização confiável, preserva o modo automático. */
object TtsLocationPolicy {
    enum class Decision { AUTO, SILENT, ALWAYS }

    /** Resultado GPS sem informação identificável do lugar. */
    data class GeofenceState(
        val decision: Decision,
        val matchingPlaceIds: Set<Long>
    )

    /** Uma inversão só é válida para o conjunto exato de cercas que a originou. */
    private data class GeofenceReadOverride(
        val matchingPlaceIds: Set<Long>,
        val allowed: Boolean
    )

    @Volatile private var geofenceReadOverride: GeofenceReadOverride? = null

    fun distanceMeters(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Float =
        distanceMetersInternal(aLat, aLon, bLat, bLon)

    fun state(
        places: List<Prefs.TtsLocationPlace>,
        latitude: Double,
        longitude: Double
    ): GeofenceState {
        val matching = places.filter { place ->
            distanceMetersInternal(latitude, longitude, place.latitude, place.longitude) <= place.radiusMeters
        }
        val decision = when {
            matching.any { it.mode == Prefs.TtsLocationMode.SILENT } -> Decision.SILENT
            matching.any { it.mode == Prefs.TtsLocationMode.ALWAYS } -> Decision.ALWAYS
            else -> Decision.AUTO
        }
        return GeofenceState(decision, matching.map { it.id }.toSet())
    }

    fun decision(
        places: List<Prefs.TtsLocationPlace>,
        latitude: Double,
        longitude: Double
    ): Decision = state(places, latitude, longitude).decision

    /**
     * Inverte a autorização exclusivamente na cerca atual. Sem uma cerca com
     * regra explícita, retorna null para que a UI preserve o atalho manual.
     */
    @Synchronized
    fun toggleCurrentGeofenceAuthorization(context: Context): Boolean? {
        if (!BuildConfig.WA_FEATURE_TTS_LOCATION) return null
        val location = lastKnownLocation(context) ?: return null
        val current = state(Prefs.ttsLocationPlaces(context), location.latitude, location.longitude)
        val previousOverride = validGeofenceOverride(current)
        val baseAllowed = when (current.decision) {
            Decision.ALWAYS -> true
            Decision.SILENT -> false
            Decision.AUTO -> return null
        }
        val currentAllowed = previousOverride ?: baseAllowed
        val nextAllowed = !currentAllowed
        geofenceReadOverride = GeofenceReadOverride(current.matchingPlaceIds, nextAllowed)
        return nextAllowed
    }

    fun currentGeofenceAuthorization(context: Context): Boolean? {
        if (!BuildConfig.WA_FEATURE_TTS_LOCATION) return null
        val location = lastKnownLocation(context) ?: return null
        val current = state(Prefs.ttsLocationPlaces(context), location.latitude, location.longitude)
        val override = validGeofenceOverride(current)
        val baseAllowed = when (current.decision) {
            Decision.ALWAYS -> true
            Decision.SILENT -> false
            Decision.AUTO -> return null
        }
        return override ?: baseAllowed
    }

    /**
     * Não monitoramos GPS continuamente. Na primeira avaliação que já encontrar
     * outra cerca — ou nenhuma — a inversão anterior é descartada. Logo, andar
     * dentro da cerca não a altera; sair dela a desarma sem manter histórico
     * para uma volta posterior.
     */
    @Synchronized
    private fun validGeofenceOverride(current: GeofenceState): Boolean? {
        val saved = geofenceReadOverride ?: return null
        if (current.decision == Decision.AUTO || saved.matchingPlaceIds != current.matchingPlaceIds) {
            geofenceReadOverride = null
            return null
        }
        return saved.allowed
    }

    /** Pure helper used by tests for location-first precedence. */
    fun effectiveAllowed(
        decision: Decision,
        motion: Boolean,
        manual: Boolean,
        geofenceOverride: Boolean?
    ): Boolean {
        val fallback = motion || manual
        return when (decision) {
            Decision.SILENT -> geofenceOverride ?: false
            Decision.ALWAYS -> geofenceOverride ?: true
            Decision.AUTO -> fallback
        }
    }

    fun playbackAllowed(context: Context, motion: Boolean, manual: Boolean): Boolean {
        val fallback = motion || manual
        if (!BuildConfig.WA_FEATURE_TTS_LOCATION) return fallback
        val places = Prefs.ttsLocationPlaces(context)
        val location = lastKnownLocation(context)
        val current = location?.let { state(places, it.latitude, it.longitude) }
            ?: GeofenceState(Decision.AUTO, emptySet())
        val override = validGeofenceOverride(current)
        val allowed = effectiveAllowed(current.decision, motion, manual, override)
        android.util.Log.d(
            "WAK-TtsLocation",
            "decision=${current.decision} allowed=$allowed places=${places.size} locationAvailable=${location != null} motion=$motion manual=$manual geofenceOverride=${override != null}"
        )
        return allowed
    }

    fun lastKnownLocation(context: Context): Location? {
        val fine = ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return null
        val manager = context.getSystemService(LocationManager::class.java) ?: return null
        val providers = buildList {
            add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.PASSIVE_PROVIDER)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(LocationManager.FUSED_PROVIDER)
            }
        }
        return providers
            .asSequence()
            .distinct()
            .mapNotNull { provider -> runCatching { manager.getLastKnownLocation(provider) }.getOrNull() }
            .maxByOrNull { it.time }
    }

    private fun distanceMetersInternal(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Float {
        val earthRadiusMeters = 6_371_000.0
        val dLat = Math.toRadians(bLat - aLat)
        val dLon = Math.toRadians(bLon - aLon)
        val sinLat = kotlin.math.sin(dLat / 2.0)
        val sinLon = kotlin.math.sin(dLon / 2.0)
        val h = sinLat * sinLat +
            kotlin.math.cos(Math.toRadians(aLat)) * kotlin.math.cos(Math.toRadians(bLat)) * sinLon * sinLon
        return (2.0 * earthRadiusMeters * kotlin.math.asin(kotlin.math.sqrt(h))).toFloat()
    }
}
