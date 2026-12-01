package com.fabian.player.data.model

import kotlinx.serialization.Serializable

/**
 * Perfil de configuración de audio guardado para un dispositivo de salida específico.
 * Se almacena en el DataStore y se aplica automáticamente cuando se detecta el dispositivo.
 */
@Serializable
data class DeviceAudioProfile(
    val deviceIdentifier: String, // Identificador único del dispositivo (MAC BT, USB id, etc.)
    val equalizerPreset: String,  // Nombre del preset ecualizador guardado
    val bassBoostLevel: Int,      // Nivel de graves (0-1000)
    val replayGainMode: String,   // "album" o "track" o "off"
    val isEnabled: Boolean = true
) {
    companion object {
        const val DEFAULT_PRESET = "flat"
        const val DEFAULT_BASS_BOOST = 0
        const val DEFAULT_REPLAY_GAIN = "off"

        fun emptyProfile(deviceIdentifier: String): DeviceAudioProfile =
            DeviceAudioProfile(
                deviceIdentifier = deviceIdentifier,
                equalizerPreset = DEFAULT_PRESET,
                bassBoostLevel = DEFAULT_BASS_BOOST,
                replayGainMode = DEFAULT_REPLAY_GAIN,
                isEnabled = false
            )
    }
}