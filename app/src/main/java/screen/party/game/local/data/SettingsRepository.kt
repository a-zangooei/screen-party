package screen.party.game.local.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.mesclaDataStore: DataStore<Preferences> by preferencesDataStore(name = "mescla_settings")

enum class AppLanguage(val tag: String, val isRtl: Boolean) {
    PERSIAN("fa", true),
    ENGLISH("en", false);

    companion object {
        fun fromTag(tag: String?): AppLanguage =
            if (tag == ENGLISH.tag) ENGLISH else PERSIAN
    }
}

enum class ThemePreference {
    SYSTEM,
    DARK,
    LIGHT;

    companion object {
        fun fromName(name: String?): ThemePreference =
            entries.firstOrNull { it.name == name } ?: DARK
    }
}

data class UserSettings(
    val language: AppLanguage = AppLanguage.PERSIAN,
    val themePreference: ThemePreference = ThemePreference.DARK,
    val soundEnabled: Boolean = true,
    val vibrationEnabled: Boolean = true,
    val boostBrightness: Boolean = true,
    val highContrastSymbols: Boolean = true,
    val playerName: String = ""
)

class SettingsRepository(private val context: Context) {
    private object Keys {
        val LANGUAGE = stringPreferencesKey("language")
        val THEME = stringPreferencesKey("theme")
        val SOUND = booleanPreferencesKey("sound")
        val VIBRATION = booleanPreferencesKey("vibration")
        val BRIGHTNESS = booleanPreferencesKey("boost_brightness")
        val HIGH_CONTRAST = booleanPreferencesKey("high_contrast_symbols")
        val PLAYER_NAME = stringPreferencesKey("player_name")
    }

    val settingsFlow: Flow<UserSettings> = context.mesclaDataStore.data.map { prefs ->
        UserSettings(
            language = AppLanguage.fromTag(prefs[Keys.LANGUAGE]),
            themePreference = ThemePreference.fromName(prefs[Keys.THEME]),
            soundEnabled = prefs[Keys.SOUND] ?: true,
            vibrationEnabled = prefs[Keys.VIBRATION] ?: true,
            boostBrightness = prefs[Keys.BRIGHTNESS] ?: true,
            highContrastSymbols = prefs[Keys.HIGH_CONTRAST] ?: true,
            playerName = prefs[Keys.PLAYER_NAME].orEmpty()
        )
    }

    suspend fun setLanguage(language: AppLanguage) {
        context.mesclaDataStore.edit { it[Keys.LANGUAGE] = language.tag }
    }

    suspend fun setTheme(theme: ThemePreference) {
        context.mesclaDataStore.edit { it[Keys.THEME] = theme.name }
    }

    suspend fun setSound(enabled: Boolean) {
        context.mesclaDataStore.edit { it[Keys.SOUND] = enabled }
    }

    suspend fun setVibration(enabled: Boolean) {
        context.mesclaDataStore.edit { it[Keys.VIBRATION] = enabled }
    }

    suspend fun setBoostBrightness(enabled: Boolean) {
        context.mesclaDataStore.edit { it[Keys.BRIGHTNESS] = enabled }
    }

    suspend fun setHighContrastSymbols(enabled: Boolean) {
        context.mesclaDataStore.edit { it[Keys.HIGH_CONTRAST] = enabled }
    }

    suspend fun setPlayerName(name: String) {
        context.mesclaDataStore.edit { it[Keys.PLAYER_NAME] = name.trim().take(20) }
    }
}
