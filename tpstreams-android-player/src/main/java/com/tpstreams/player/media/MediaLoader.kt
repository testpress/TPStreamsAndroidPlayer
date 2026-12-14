package com.tpstreams.player.media

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import com.tpstreams.player.TPStreamsSDK
import com.tpstreams.player.constants.PlaybackError
import com.tpstreams.player.data.AssetRepository
import com.tpstreams.player.data.network.model.AssetInfo
import com.tpstreams.player.download.DownloadController
import com.tpstreams.player.download.DownloadPlaybackHandler
import com.tpstreams.player.drm.DrmHandler
import com.tpstreams.player.shield.ManifestShieldSession
import com.tpstreams.player.shield.ShieldedDashDataSourceFactory
import com.tpstreams.player.tracks.TextTrackManager
import com.tpstreams.player.util.MediaItemUtils
import com.tpstreams.player.util.NetworkDiagnosticsManager
import com.tpstreams.player.util.WidevineDrmSessionManagerProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Handles fetching asset metadata, building MediaItems, and preparing ExoPlayer.
 */
@OptIn(UnstableApi::class)
internal class MediaLoader(
    private val context: Context,
    private val exoPlayer: ExoPlayer,
    private val playerScope: CoroutineScope,
    private val assetId: String,
    private val accessToken: String,
    private val drmHandler: DrmHandler,
    private val textTrackManager: TextTrackManager,
    private val downloadPlaybackHandler: DownloadPlaybackHandler,
    private val networkDiagnosticsManager: NetworkDiagnosticsManager,
    private val onMediaPrepared: () -> Unit,
    private val shouldPlayOnPrepared: () -> Boolean,
    private val onLiveStreamStatusChanged: (Boolean) -> Unit,
    private val onAssetFetchError: (AssetRepository.AssetFetchFailure) -> String,
    private val onPlaybackError: (PlaybackError, String) -> Unit,
    private val logDebug: (String) -> Unit,
) {

    @Volatile
    private var loadedAssetInfo: AssetInfo? = null
    @Volatile
    var cdnHostname: String? = null
        private set

    @Volatile
    var mediaUrl: String? = null
        private set

    @Volatile
    var isLiveStream: Boolean = false
        private set

    @Volatile
    private var activeShieldSession: ManifestShieldSession? = null

    fun load() {
        CoroutineScope(Dispatchers.IO).launch {
            if (downloadPlaybackHandler.playFromDownload(assetId)) return@launch

            AssetRepository.fetchAssetInfo(assetId, accessToken, object : AssetRepository.AssetCallback {
                override fun onSuccess(assetInfo: AssetInfo) {
                    loadedAssetInfo = assetInfo
                    val safeHost = try { Uri.parse(assetInfo.mediaUrl).host } catch (_: Exception) { "unknown" }
                    logDebug("fetchAndPrepare SUCCESS — cdnHost=$safeHost")
                    preparePlayer(assetInfo)
                }

                override fun onError(failure: AssetRepository.AssetFetchFailure) {
                    handleFetchFailure(failure)
                }
            })
        }
    }

    private fun handleFetchFailure(failure: AssetRepository.AssetFetchFailure) {
        playerScope.launch(Dispatchers.Main) {
            val message = onAssetFetchError(failure)
            logDebug("fetchAndPrepare onError — error=${failure.error}, message=$message")
            if (failure.error == PlaybackError.NETWORK_CONNECTION_FAILED ||
                failure.error == PlaybackError.NETWORK_CONNECTION_TIMEOUT) {
                networkDiagnosticsManager.handleError(
                    failure.error,
                    cdnHostname = cdnHostname,
                    mediaUrl = mediaUrl
                )
            } else {
                onPlaybackError(failure.error, message)
            }
        }
    }

    /** Releases any active native Manifest Shield session. */
    fun release() {
        activeShieldSession?.close()
        activeShieldSession = null
    }

    /** Rebuilds the current DRM media item after the host app supplies a fresh token. */
    fun retryWithAccessToken(newAccessToken: String): Boolean {
        val assetInfo = loadedAssetInfo ?: return false
        val resumePositionMs = exoPlayer.currentPosition
        val resumePlayWhenReady = exoPlayer.playWhenReady
        preparePlayer(assetInfo, newAccessToken, resumePositionMs, resumePlayWhenReady)
        return true
    }

    private fun preparePlayer(
        assetInfo: AssetInfo,
        mediaAccessToken: String = accessToken,
        resumePositionMs: Long? = null,
        resumePlayWhenReady: Boolean? = null,
    ) {
        val orgId = TPStreamsSDK.requireOrgId()
        val playbackUrl = assetInfo.shieldedManifestUrl ?: assetInfo.mediaUrl
        cdnHostname = try {
            Uri.parse(playbackUrl).host?.takeIf { it.isNotBlank() }
        } catch (_: Exception) { null }
        logDebug("CDN hostname extracted: $cdnHostname")

        val result = MediaItemUtils.buildMediaItem(
            assetInfo,
            assetInfo.title,
            orgId,
            assetId,
            mediaAccessToken,
        )
        drmHandler.onLicenseResolved(result.drmLicenseUrl)
        textTrackManager.updateSubtitleMetadata(result.subtitleMetadata)
        mediaUrl = result.mediaItem.localConfiguration?.uri?.toString()

        val shieldedUrl = assetInfo.shieldedManifestUrl
        if (shieldedUrl != null) {
            prepareShieldedPlayback(
                assetInfo = assetInfo,
                orgId = orgId,
                shieldedUrl = shieldedUrl,
                mediaItem = result.mediaItem,
                mediaAccessToken = mediaAccessToken,
                resumePositionMs = resumePositionMs,
                resumePlayWhenReady = resumePlayWhenReady,
            )
            return
        }

        attachAndPreparePlayer(
            assetInfo = assetInfo,
            mediaItem = result.mediaItem,
            mediaSource = null,
            resumePositionMs = resumePositionMs,
            resumePlayWhenReady = resumePlayWhenReady,
        )
    }

    private fun prepareShieldedPlayback(
        assetInfo: AssetInfo,
        orgId: String,
        shieldedUrl: String,
        mediaItem: MediaItem,
        mediaAccessToken: String,
        resumePositionMs: Long?,
        resumePlayWhenReady: Boolean?,
    ) {
        playerScope.launch(Dispatchers.IO) {
            when (val result = AssetRepository.fetchShieldedManifest(orgId, assetId, mediaAccessToken, shieldedUrl)) {
                is AssetRepository.ShieldedManifestResult.Failure -> {
                    handleShieldLoadFailure(
                        assetInfo = assetInfo,
                        shieldedUrl = shieldedUrl,
                        failure = result.failure,
                        mediaAccessToken = mediaAccessToken,
                        resumePositionMs = resumePositionMs,
                        resumePlayWhenReady = resumePlayWhenReady,
                    )
                }
                is AssetRepository.ShieldedManifestResult.Success -> {
                    val mediaSource = try {
                        buildShieldedMediaSource(
                            mediaItem = mediaItem,
                            shieldedUrl = shieldedUrl,
                            mpdXml = result.mpdXml,
                            session = result.session,
                        )
                    } catch (e: Exception) {
                        result.session.close()
                        handleShieldLoadFailure(
                            assetInfo = assetInfo,
                            shieldedUrl = shieldedUrl,
                            failure = AssetRepository.AssetFetchFailure(
                                error = PlaybackError.UNSPECIFIED,
                                exception = e,
                                responseCode = null,
                                requestUrl = shieldedUrl,
                            ),
                            mediaAccessToken = mediaAccessToken,
                            resumePositionMs = resumePositionMs,
                            resumePlayWhenReady = resumePlayWhenReady,
                        )
                        return@launch
                    }
                    attachAndPreparePlayer(
                        assetInfo = assetInfo,
                        mediaItem = mediaItem,
                        mediaSource = mediaSource,
                        shieldSession = result.session,
                        resumePositionMs = resumePositionMs,
                        resumePlayWhenReady = resumePlayWhenReady,
                    )
                }
            }
        }
    }

    private fun handleShieldLoadFailure(
        assetInfo: AssetInfo,
        shieldedUrl: String,
        failure: AssetRepository.AssetFetchFailure,
        mediaAccessToken: String,
        resumePositionMs: Long?,
        resumePlayWhenReady: Boolean?,
    ) {
        val shouldFallbackToPlainDash =
            !assetInfo.manifestShieldStatus.equals("manifest_only", ignoreCase = true) &&
                assetInfo.mediaUrl.isNotBlank() &&
                assetInfo.mediaUrl != shieldedUrl

        if (shouldFallbackToPlainDash) {
            logDebug("Manifest Shield failed (${failure.exception.message}); falling back to mediaUrl")
            preparePlayer(
                assetInfo.copy(shieldedManifestUrl = null),
                mediaAccessToken,
                resumePositionMs,
                resumePlayWhenReady,
            )
        } else {
            handleFetchFailure(failure)
        }
    }

    private fun buildShieldedMediaSource(
        mediaItem: MediaItem,
        shieldedUrl: String,
        mpdXml: String,
        session: ManifestShieldSession,
    ): MediaSource {
        val cacheDataSourceFactory = CacheDataSource.Factory()
            .setCache(DownloadController.downloadCache)
            .setUpstreamDataSourceFactory(DownloadController.httpDataSourceFactory)
            .setCacheWriteDataSinkFactory(null)

        val shieldDataSourceFactory = ShieldedDashDataSourceFactory(
            upstreamFactory = cacheDataSourceFactory,
            shieldedManifestUrl = shieldedUrl,
            mpdXml = mpdXml,
            session = session,
        )
        val drmSessionManagerProvider = WidevineDrmSessionManagerProvider(
            DownloadController.httpDataSourceFactory,
        )
        return DefaultMediaSourceFactory(context)
            .setDataSourceFactory(shieldDataSourceFactory)
            .setDrmSessionManagerProvider(drmSessionManagerProvider)
            .createMediaSource(mediaItem)
    }

    private fun attachAndPreparePlayer(
        assetInfo: AssetInfo,
        mediaItem: MediaItem,
        mediaSource: MediaSource?,
        shieldSession: ManifestShieldSession? = null,
        resumePositionMs: Long?,
        resumePlayWhenReady: Boolean?,
    ) {
        val job = playerScope.launch(Dispatchers.Main) {
            if (!isActive) {
                shieldSession?.close()
                return@launch
            }
            isLiveStream = assetInfo.isLiveStream
            onLiveStreamStatusChanged(isLiveStream)

            networkDiagnosticsManager.onMediaLoaded()

            val audioAttributes = downloadPlaybackHandler.buildAudioAttributes(assetInfo.enableDrm)
            exoPlayer.setAudioAttributes(audioAttributes, true)
            logDebug("MediaItem SET - ${mediaItem.mediaId}")
            if (mediaSource != null) {
                exoPlayer.setMediaSource(mediaSource)
            } else {
                exoPlayer.setMediaItem(mediaItem)
            }

            // Close the previous session only after ExoPlayer switches to the new MediaSource.
            val previousSession = activeShieldSession
            activeShieldSession = shieldSession
            if (previousSession != null && previousSession !== shieldSession) {
                previousSession.close()
            }
            if (resumePositionMs != null) {
                exoPlayer.seekTo(resumePositionMs)
                exoPlayer.playWhenReady = resumePlayWhenReady == true
            }
            logDebug("Player PREPARE")
            exoPlayer.prepare()
            onMediaPrepared()

            if (resumePlayWhenReady != null) {
                if (resumePlayWhenReady) {
                    exoPlayer.play()
                } else {
                    exoPlayer.pause()
                }
            } else if (shouldPlayOnPrepared()) {
                exoPlayer.play()
            }
        }
        job.invokeOnCompletion { cause ->
            if (cause != null && shieldSession != null && activeShieldSession !== shieldSession) {
                shieldSession.close()
            }
        }
    }
}
