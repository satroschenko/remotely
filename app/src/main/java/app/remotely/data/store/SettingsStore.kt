package app.remotely.data.store

import app.remotely.core.tr

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import app.remotely.ui.theme.FontSize
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Video height cap; the steps Zala streams. MAX keeps its name: it is what older versions stored for 1080p. */
enum class Quality(val height: Int) {
    AUTO(0), MAX(1080), P720(720), P576(576), P360(360);

    val label: String get() = if (this == AUTO) tr("Авто", "Аўта", "Auto") else "${height}p"

    fun next(): Quality = entries[(ordinal + 1) % entries.size]
}

@Serializable
data class Settings(
    val favorites: List<String> = emptyList(),
    val hidden: Set<String> = emptySet(),
    /** Custom order of channel codes; channels not listed follow by number. */
    val order: List<String> = emptyList(),
    val lastChannel: String? = null,
    /** The channel list chosen last; null until one is: then favourites, if there are any. */
    val listMode: ListMode? = null,
    /** Category code while [listMode] is [ListMode.GROUP]. */
    val listGroup: String? = null,
    val fontSize: FontSize = FontSize.LARGE,
    val quality: Quality = Quality.AUTO,
    val autostart: Boolean = false,
    /** Software video decoder instead of hardware; helps when a box's hardware decoder glitches. */
    val softwareDecoder: Boolean = false,
    /** Zala's subtitles where a channel has them (about a quarter of the channels). */
    val subtitles: Boolean = false,
    /** A coloured stripe by genre at programmes (guide, list preview, banner). */
    val genreColors: Boolean = false,
    /** Sound track language chosen per channel code (only channels with several tracks), kept across restarts. */
    val audio: Map<String, String> = emptyMap(),
    /** Look for a new version on start and once a day; off = only «Проверить сейчас». */
    val autoCheckUpdates: Boolean = true,
    /** The newest version already announced with a toast: each update is announced once. */
    val announcedUpdate: String? = null,
    /** Stop the picture this many minutes into a broadcast break so the device can fall asleep; 0 = never. */
    val breakStopMinutes: Int = 0,
    /** The account's balance under «Меню»; some would rather not have it on show. */
    val showBalance: Boolean = true,
    /** The operator's announcement as a ticker at start (see OperatorMessageLogic). */
    val operatorMessages: Boolean = true,
    /** Which announcement was shown and how many times, on this device. */
    val operatorMessageKey: String? = null,
    val operatorMessageShows: Int = 0,
    /** Interface language; also what the portal is asked for (categories, some programmes). */
    val language: app.remotely.core.AppLanguage = app.remotely.core.AppLanguage.RU,
)

/** Which channels the list shows. */
enum class ListMode { FAVORITES, ALL, GROUP }

interface SettingsSource {
    val settings: Flow<Settings>
    suspend fun update(transform: (Settings) -> Settings)
}

class SettingsStore(private val dataStore: DataStore<Preferences>) : SettingsSource {
    private val key = stringPreferencesKey("settings")
    private val json = Json { ignoreUnknownKeys = true }

    override val settings: Flow<Settings> = dataStore.data.map { prefs ->
        prefs[key]?.let { runCatching { json.decodeFromString<Settings>(it) }.getOrNull() } ?: Settings()
    }

    override suspend fun update(transform: (Settings) -> Settings) {
        dataStore.edit { prefs ->
            val cur = prefs[key]?.let { runCatching { json.decodeFromString<Settings>(it) }.getOrNull() } ?: Settings()
            prefs[key] = json.encodeToString(Settings.serializer(), transform(cur))
        }
    }
}
