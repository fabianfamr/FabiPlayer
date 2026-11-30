package com.fabian.player.data.backup.module

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.fabian.player.data.backup.model.BackupSection
import com.fabian.player.data.preferences.PreferenceBackupEntry
import com.fabian.player.data.preferences.UserPreferencesRepository
import com.fabian.player.di.BackupGson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class EqualizerModuleHandler @Inject constructor(
    private val userPreferencesRepository: UserPreferencesRepository,
    @BackupGson private val gson: Gson
) : BackupModuleHandler {

    override val section = BackupSection.EQUALIZER

    override suspend fun export(): String = withContext(Dispatchers.IO) {
        val entries = userPreferencesRepository.exportPreferencesForBackup()
            .filter { it.key in EQUALIZER_KEYS }
        gson.toJson(entries)
    }

    override suspend fun countEntries(): Int = withContext(Dispatchers.IO) {
        userPreferencesRepository.exportPreferencesForBackup()
            .count { it.key in EQUALIZER_KEYS }
    }

    override suspend fun snapshot(): String = export()

    override suspend fun restore(payload: String) = withContext(Dispatchers.IO) {
        val type = TypeToken.getParameterized(List::class.java, PreferenceBackupEntry::class.java).type
        val entries: List<PreferenceBackupEntry> = gson.fromJson(payload, type)
        userPreferencesRepository.clearPreferencesByKeys(EQUALIZER_KEYS)
        if (entries.isNotEmpty()) {
            userPreferencesRepository.importPreferencesFromBackup(entries, clearExisting = false)
        }
    }

    override suspend fun rollback(snapshot: String) = restore(snapshot)

    companion object {
        val EQUALIZER_KEYS = setOf(
            "equalizer_enabled",
            "equalizer_preset",
            "equalizer_custom_bands",
            "bass_boost_strength",
            "virtualizer_strength",
            "bass_boost_enabled",
            "virtualizer_enabled",
            "loudness_enhancer_enabled",
            "loudness_enhancer_strength",
            "bass_boost_dismissed",
            "virtualizer_dismissed",
            "loudness_dismissed",
            "equalizer_view_mode",
            "custom_presets_json",
            "pinned_presets_json"
        )
    }
}
