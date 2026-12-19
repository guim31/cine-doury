package fr.guim.cinedoury.core.playback

import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStoreFile
import fr.guim.cinedoury.core.model.DeviceCapabilities
import fr.guim.cinedoury.core.model.PlayerSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module

/** Makes the player of a playback: ExoPlayer on the device, a fake in the tests of the screens. */
fun interface VideoPlayerFactory {
    fun create(
        capabilities: DeviceCapabilities,
        settings: PlayerSettings,
    ): VideoPlayer
}

/**
 * Where the reports of the player run: it outlives the screen of the player, for « stopped » to
 * reach the server after the screen is gone.
 */
class PlaybackScope(
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
)

/** The open profile, for the settings kept per profile ([PlayerSettingsStore]); null before one opens. */
fun interface CurrentProfile {
    fun key(): String?
}

/** `:core:playback` for Koin. */
val playbackModule =
    module {
        single { DeviceCapabilitiesReader(androidContext()) }
        single { PlaybackScope() }
        single {
            PlayerSettingsStore(
                // S7: a settings file unreadable starts over rather than crashing at every start.
                PreferenceDataStoreFactory.create(ReplaceFileCorruptionHandler { emptyPreferences() }) {
                    androidContext().preferencesDataStoreFile(
                        PlayerSettingsStore.FILE,
                    )
                },
                profile = { getOrNull<CurrentProfile>()?.key() },
            )
        }
        single<VideoPlayerFactory> {
            val context = androidContext()
            VideoPlayerFactory { capabilities, settings ->
                ExoVideoPlayer(
                    context,
                    capabilities,
                    settings.profileOptions().passthrough,
                    settings.matchFrameRate,
                    audioOffsetMillis = settings.audioOffsetMillis,
                    allowDolbyVision = settings.allowDolbyVision,
                    forceStereo = settings.forceStereo,
                )
            }
        }
    }
