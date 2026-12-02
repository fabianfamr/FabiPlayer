package com.fabian.player.data.worker

import com.fabian.player.data.jellyfin.JellyfinRepository
import com.fabian.player.data.navidrome.NavidromeRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import timber.log.Timber

@Singleton
class CloudSyncCoordinator @Inject constructor(
    private val navidromeRepository: NavidromeRepository,
    private val jellyfinRepository: JellyfinRepository
) {
    val needsActiveCloudSync: Boolean
        get() {
            val navidromeDue = navidromeRepository.isLoggedIn &&
                (System.currentTimeMillis() - navidromeRepository.lastFullSyncTime >= NavidromeRepository.SYNC_THRESHOLD_MS)
            val jellyfinDue = jellyfinRepository.isLoggedIn && jellyfinRepository.isFullSyncDue
            return navidromeDue || jellyfinDue
        }

    suspend fun syncUnifiedCloudLibraries() {
        syncNavidromeData()
        syncJellyfinData()
    }

    private suspend fun syncNavidromeData() {
        if (!navidromeRepository.isLoggedIn) return

        val lastSync = navidromeRepository.lastFullSyncTime
        val currentTime = System.currentTimeMillis()

        if (currentTime - lastSync < NavidromeRepository.SYNC_THRESHOLD_MS) {
            Timber.tag(TAG).d("Skipping Navidrome server sync - last sync was recent.")
            navidromeRepository.syncUnifiedLibrarySongsFromNavidrome()
            return
        }

        Timber.tag(TAG).i("Syncing Navidrome data from server...")
        try {
            val result = navidromeRepository.syncAllPlaylistsAndSongs()
            result.fold(
                onSuccess = { summary ->
                    Timber.tag(TAG).i(
                        "Navidrome sync complete: ${summary.playlistCount} playlists, " +
                            "${summary.syncedSongCount} songs synced (${summary.failedPlaylistCount} failed)"
                    )
                },
                onFailure = { error ->
                    Timber.tag(TAG).w(error, "Navidrome server sync failed, falling back to local cache sync")
                    navidromeRepository.syncUnifiedLibrarySongsFromNavidrome()
                }
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.tag(TAG).e(error, "Failed to sync Navidrome data")
        }
    }

    private suspend fun syncJellyfinData() {
        if (!jellyfinRepository.isLoggedIn) return

        try {
            if (!jellyfinRepository.isFullSyncDue) {
                Timber.tag(TAG).d("Skipping Jellyfin server sync - last sync was recent.")
                jellyfinRepository.syncUnifiedLibrarySongsFromJellyfinIfChanged()
                jellyfinRepository.syncFavorites()
                return
            }

            Timber.tag(TAG).i("Syncing Jellyfin data from server...")
            val result = jellyfinRepository.syncAllPlaylistsAndSongs()
            result.fold(
                onSuccess = { summary ->
                    Timber.tag(TAG).i(
                        "Jellyfin sync complete: ${summary.playlistCount} playlists, " +
                            "${summary.syncedSongCount} songs synced (${summary.failedPlaylistCount} failed)"
                    )
                },
                onFailure = { error ->
                    Timber.tag(TAG).w(error, "Jellyfin server sync failed, falling back to local cache sync")
                    jellyfinRepository.syncUnifiedLibrarySongsFromJellyfinIfChanged()
                }
            )
            jellyfinRepository.syncFavorites()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.tag(TAG).e(error, "Failed to sync Jellyfin data")
        }
    }

    private companion object {
        private const val TAG = "CloudSyncCoordinator"
    }
}
