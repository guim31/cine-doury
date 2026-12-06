package fr.guim.cinedoury.feature.player

import fr.guim.cinedoury.core.data.SessionManager
import fr.guim.cinedoury.core.model.PlaybackRequest
import fr.guim.cinedoury.core.playback.CurrentProfile
import fr.guim.cinedoury.core.playback.DeviceCapabilitiesReader
import fr.guim.cinedoury.core.playback.NetworkMonitor
import fr.guim.cinedoury.core.playback.PlaybackScope
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module
import kotlin.time.Duration.Companion.minutes

/** How long the player of the TV stays paused in the background before it is released (improvement 1). */
val BACKGROUND_RELEASE = 3.minutes

val playerModule =
    module {
        viewModel { (request: PlaybackRequest) ->
            val reader = get<DeviceCapabilitiesReader>()
            val network = getOrNull<NetworkMonitor>()
            PlayerViewModel(
                request = request,
                sessions = get(),
                settingsStore = get(),
                readCapabilities = reader::read,
                players = get(),
                home = get(),
                updates = get(),
                reportScope = get<PlaybackScope>().scope,
                network = network,
                tracks = getOrNull(),
                pendingStops = getOrNull(),
                // The TV lets go of its player in the background; the phone keeps it, and its margin.
                backgroundRelease = BACKGROUND_RELEASE.takeIf { network == null },
            )
        }
        viewModel { PlaybackSettingsViewModel(get(), get()) }
        single<CurrentProfile> {
            val sessions = get<SessionManager>()
            CurrentProfile {
                sessions.active.value
                    ?.profile
                    ?.let { "${it.serverId}/${it.user.id.value}" }
            }
        }
    }
