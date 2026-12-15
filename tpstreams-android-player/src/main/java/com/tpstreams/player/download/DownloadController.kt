package com.tpstreams.player.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.DatabaseProvider
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadHelper
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadNotificationHelper
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.core.app.NotificationCompat
import androidx.media3.exoplayer.drm.OfflineLicenseHelper
import androidx.media3.exoplayer.drm.DrmSessionEventListener
import com.tpstreams.player.R
import com.tpstreams.player.shield.ManifestShieldDashDataSourceFactory
import com.tpstreams.player.shield.ManifestShieldException
import com.tpstreams.player.util.PlayerUserAgent
import com.tpstreams.player.util.WidevinePlaybackLevelResolver
import com.tpstreams.player.util.WidevineDrmSessionManagerProvider
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Format
import androidx.media3.common.C
import androidx.media3.exoplayer.DefaultRenderersFactory
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import org.json.JSONObject
import android.net.Uri
import android.database.sqlite.SQLiteOpenHelper
import androidx.media3.exoplayer.offline.DefaultDownloadIndex
import androidx.annotation.VisibleForTesting
import com.tpstreams.player.TPStreamsPlayer
import com.tpstreams.player.TPStreamsSDK
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext


@UnstableApi
object DownloadController {
    private const val TAG = "DownloadController"
    const val DOWNLOAD_CONTENT_DIRECTORY = "downloads"
    const val DOWNLOAD_NOTIFICATION_CHANNEL_ID = "tpstreams_download_channel"
    
    // Download stop reasons
    private const val STOP_REASON_NONE = 0
    private const val STOP_REASON_PAUSED = 1

    lateinit var downloadManager: DownloadManager
        private set
    
    lateinit var downloadCache: Cache
        private set
    
    lateinit var httpDataSourceFactory: DataSource.Factory
        private set

    private lateinit var downloadHttpDataSourceFactory: DataSource.Factory
    
    lateinit var databaseProvider: DatabaseProvider
        private set
    
    private var isInitialized = false
    private lateinit var notificationHelper: DownloadNotificationHelper
    private var downloadExecutor: ExecutorService? = null

    @VisibleForTesting
    @Synchronized
    internal fun resetForTesting() {
        if (::downloadManager.isInitialized) {
            downloadManager.release()
        }
        if (::downloadCache.isInitialized) {
            downloadCache.release()
        }
        if (::databaseProvider.isInitialized) {
            (databaseProvider as? SQLiteOpenHelper)?.close()
        }
        downloadExecutor?.shutdownNow()
        downloadExecutor = null
        ManifestShieldDownloadRegistry.releaseInMemory()
        isInitialized = false
    }

    @VisibleForTesting
    internal fun isInitializedForTesting(): Boolean = isInitialized
    
    @Synchronized
    fun initialize(context: Context) {
        if (isInitialized) return
        
        val appContext = context.applicationContext
        WidevinePlaybackLevelResolver.initialize(appContext, TPStreamsSDK.allowFallbackToL3)
        
        createNotificationChannel(appContext)
        
        databaseProvider = StandaloneDatabaseProvider(appContext)

        val baseDir = appContext.getExternalFilesDir(null)
        if (baseDir == null) {
            Log.e(TAG, "External storage unavailable, cannot initialize downloads")
            throw IllegalStateException("External storage unavailable")
        }
        
        val downloadContentDirectory = File(baseDir, DOWNLOAD_CONTENT_DIRECTORY)
        if (!downloadContentDirectory.exists()) {
            if (!downloadContentDirectory.mkdirs()) {
                Log.e(TAG, "Failed to create download directory")
                throw IllegalStateException("Failed to create download directory")
            }
        }
        
        downloadCache = SimpleCache(
            downloadContentDirectory,
            NoOpCacheEvictor(),
            databaseProvider
        )
        
        val baseDataSourceFactory = DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(30000)
            .setReadTimeoutMs(30000)
            .setAllowCrossProtocolRedirects(true)
            .setUserAgent(PlayerUserAgent.get(appContext))

        val tokenCache = java.util.concurrent.ConcurrentHashMap<String, String>()

        httpDataSourceFactory = ResolvingDataSource.Factory(
            baseDataSourceFactory,
            object : ResolvingDataSource.Resolver {
                override fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
                    var currentUri = dataSpec.uri
                    var currentHeaders = dataSpec.httpRequestHeaders.toMutableMap()

                    currentUri = extractTpToken(currentUri, tokenCache)

                    if (isEncryptionKeyRequest(currentUri)) {
                        currentHeaders = withAuthHeaders(currentHeaders)
                        currentUri = withAccessToken(currentUri, tokenCache)
                    }

                    return dataSpec.buildUpon()
                        .setUri(currentUri)
                        .setHttpRequestHeaders(currentHeaders)
                        .build()
                }

                private fun extractTpToken(
                    uri: Uri,
                    tokenCache: java.util.concurrent.ConcurrentHashMap<String, String>
                ): Uri {
                    val token = uri.getQueryParameter("tp_token") ?: return uri
                    val assetId = getAssetIdFromUri(uri)
                    if (assetId.isNotEmpty()) {
                        tokenCache[assetId] = token
                    }

                    val newUriBuilder = uri.buildUpon().clearQuery()
                    uri.queryParameterNames.forEach { name ->
                        if (name != "tp_token") {
                            uri.getQueryParameters(name).forEach { value ->
                                newUriBuilder.appendQueryParameter(name, value)
                            }
                        }
                    }
                    return newUriBuilder.build()
                }

                private fun withAuthHeaders(headers: MutableMap<String, String>): MutableMap<String, String> {
                    val authHeaders = TPStreamsSDK.getAuthHeaders()
                    if (authHeaders.isNotEmpty()) {
                        headers.putAll(authHeaders)
                    }
                    return headers
                }

                private fun withAccessToken(
                    uri: Uri,
                    tokenCache: java.util.concurrent.ConcurrentHashMap<String, String>
                ): Uri {
                    if (uri.getQueryParameter("access_token")?.isNotBlank() == true) return uri
                    val assetId = getAssetIdFromUri(uri)
                    val accessToken = tokenCache[assetId]
                    if (accessToken.isNullOrBlank()) return uri
                    return uri.buildUpon()
                        .appendQueryParameter("access_token", accessToken)
                        .build()
                }

                private fun isEncryptionKeyRequest(uri: Uri): Boolean {
                    val normalized = uri.toString()
                    return normalized.contains("encryption_key", ignoreCase = true) ||
                        normalized.contains("aes_key", ignoreCase = true)
                }

                private fun getAssetIdFromUri(uri: Uri): String {
                    // TPStreams and Testpress IDs are characteristically 11 characters long.
                    // This finds the ID segment anywhere in the path (master, variant, or key URL).
                    return uri.pathSegments.find { it.length == 11 } ?: ""
                }
            }
        )
        
        notificationHelper = DownloadNotificationHelper(
            appContext,
            DOWNLOAD_NOTIFICATION_CHANNEL_ID
        )

        val downloadIndex = DefaultDownloadIndex(databaseProvider)
        ManifestShieldDownloadRegistry.restorePersistedSessions(appContext) { assetId ->
            val download = try {
                downloadIndex.getDownload(assetId)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to inspect download index for $assetId", e)
                return@restorePersistedSessions true
            }
            download != null && download.state != Download.STATE_COMPLETED
        }

        downloadHttpDataSourceFactory = createManifestShieldDownloadDataSourceFactory(appContext, httpDataSourceFactory)

        downloadExecutor = Executors.newFixedThreadPool(6)
        
        downloadManager = DownloadManager(
            appContext,
            databaseProvider,
            downloadCache,
            DefaultDataSource.Factory(appContext, downloadHttpDataSourceFactory),
            downloadExecutor!!
        ).apply {
            maxParallelDownloads = 3
        }
        
        downloadManager.addListener(object : DownloadManager.Listener {
            override fun onDownloadChanged(
                downloadManager: DownloadManager,
                download: Download,
                finalException: Exception?
            ) {
                Log.d(TAG, "Download state changed: ${getStateString(download.state)}")

                val notificationId = download.request.id.hashCode()
                val notificationManager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val channelId = "download_channel"

                val notification = when (download.state) {
                    Download.STATE_COMPLETED -> {
                        ManifestShieldDownloadRegistry.remove(appContext, download.request.id)
                        Log.d(TAG, "Download completed notification sent for: ${download.request.id}")
                        notificationHelper.buildDownloadCompletedNotification(
                            appContext,
                            R.drawable.ic_download_done,
                            null,
                            null
                        )
                    }

                    Download.STATE_FAILED -> {
                        Log.e(TAG, "Download failed notification sent for: ${download.request.id}, Error: ${finalException?.message}")
                        notificationHelper.buildDownloadFailedNotification(
                            appContext,
                            R.drawable.ic_download,
                            null,
                            null
                        )
                    }

                    Download.STATE_REMOVING -> {
                        ManifestShieldDownloadRegistry.remove(appContext, download.request.id)
                        null
                    }

                    else -> null
                }

                notification?.let {
                    notificationManager.notify(notificationId, it)
                }
            }
        })
        
        isInitialized = true
        Log.d(TAG, "Download manager initialized")
    }
    
    fun getStateString(state: Int): String {
        return when (state) {
            Download.STATE_QUEUED -> "Queued"
            Download.STATE_DOWNLOADING -> "Downloading"
            Download.STATE_COMPLETED -> "Completed"
            Download.STATE_FAILED -> "Failed"
            Download.STATE_REMOVING -> "Removing"
            Download.STATE_RESTARTING -> "Restarting"
            Download.STATE_STOPPED -> "Paused"
            else -> "Unknown"
        }
    }
    
    private fun createNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val name = context.getString(R.string.download_notification_channel_name)
            val description = context.getString(R.string.download_notification_channel_description)
            val importance = NotificationManager.IMPORTANCE_HIGH
            val channel = NotificationChannel(
                DOWNLOAD_NOTIFICATION_CHANNEL_ID, 
                name, 
                importance
            ).apply {
                this.description = description
                enableVibration(true)
                enableLights(true)
            }
            
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)
            
            Log.d(TAG, "Notification channel created")
        }
    }
    
    fun getDownloadManager(context: Context): DownloadManager {
        if (!isInitialized) {
            initialize(context)
        }
        return downloadManager
    }
    
    fun getAvailableResolutions(
        context: Context,
        mediaItem: MediaItem,
        callback: (List<String>, Map<String, Int>) -> Unit
    ) {
        val helper = DownloadHelper.forMediaItem(
            mediaItem,
            TrackSelectionParameters.Builder().build(),
            createRenderersFactory(context),
            getDataSourceFactory(context)
        )

        helper.prepare(object : DownloadHelper.Callback {
            override fun onPrepared(helper: DownloadHelper, tracksInfoAvailable: Boolean) {
                // Track information isn't available yet (commonly for progressive sources).
                // Media3 indicates that mapped track info must not be queried in this case.
                if (!tracksInfoAvailable) {
                    Log.d(TAG, "No track info available for ${mediaItem.mediaId} (progressive source)")
                    helper.release()
                    callback(emptyList(), emptyMap())
                    return
                }
                try {
                    val resolutions = mutableListOf<String>()
                    val bitrates = mutableMapOf<String, Int>()

                    // In Media3, period 0 usually contains the main media tracks
                    val mappedTrackInfo = helper.getMappedTrackInfo(0)
                    for (rendererIndex in 0 until mappedTrackInfo.rendererCount) {
                        if (mappedTrackInfo.getRendererType(rendererIndex) != C.TRACK_TYPE_VIDEO) continue

                        val trackGroups = mappedTrackInfo.getTrackGroups(rendererIndex)
                        for (groupIndex in 0 until trackGroups.length) {
                            val group = trackGroups[groupIndex]
                            for (formatIndex in 0 until group.length) {
                                val format = group.getFormat(formatIndex)
                                if (format.height != Format.NO_VALUE) {
                                    val resolution = "${format.height}p"
                                    if (!resolutions.contains(resolution)) {
                                        resolutions.add(resolution)
                                        if (format.bitrate != Format.NO_VALUE) {
                                            bitrates[resolution] = format.bitrate
                                        }
                                    }
                                }
                            }
                        }
                    }

                    val sortedResolutions = resolutions.sortedByDescending { it.removeSuffix("p").toIntOrNull() ?: 0 }
                    
                    callback(sortedResolutions, bitrates)
                } finally {
                    helper.release()
                }
            }

            override fun onPrepareError(helper: DownloadHelper, e: IOException) {
                Log.e(TAG, "Error preparing DownloadHelper for resolutions: ${e.message}", e)
                callback(emptyList(), emptyMap())
                helper.release()
            }
        })
    }

    fun getDataSourceFactory(context: Context): DataSource.Factory {
        if (!isInitialized) {
            initialize(context)
        }
        return DefaultDataSource.Factory(context, downloadHttpDataSourceFactory)
    }

    private fun createManifestShieldDownloadDataSourceFactory(
        appContext: Context,
        upstreamFactory: DataSource.Factory,
    ): DataSource.Factory {
        return DataSource.Factory {
            ManifestShieldDownloadDataSource(appContext, upstreamFactory.createDataSource())
        }
    }

    private class ManifestShieldDownloadDataSource(
        private val appContext: Context,
        private val upstream: DataSource,
    ) : DataSource {
        private var activeDataSource: DataSource? = null
        private val transferListeners = mutableListOf<TransferListener>()

        override fun addTransferListener(transferListener: TransferListener) {
            transferListeners.add(transferListener)
            upstream.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val entry = ManifestShieldDownloadRegistry.findForUri(dataSpec.uri)
            if (entry != null) {
                if (dataSpec.uri == entry.shieldedManifestUri) {
                    val mpdSource = ByteArrayDataSource(entry.mpdXml.toByteArray(Charsets.UTF_8))
                    transferListeners.forEach { mpdSource.addTransferListener(it) }
                    activeDataSource = mpdSource
                    return mpdSource.open(dataSpec)
                }

                val originalUrl = dataSpec.uri.toString()
                val rewrittenUrl = try {
                    ManifestShieldDashDataSourceFactory.rewriteSegmentUrl(originalUrl) { filename ->
                        entry.session.hashSegmentFilename(filename)
                    }
                } catch (e: ManifestShieldException) {
                    throw IOException("Failed to hash Manifest Shield segment filename", e)
                }
                val resolvedSpec = if (rewrittenUrl != originalUrl) {
                    dataSpec.buildUpon().setUri(Uri.parse(rewrittenUrl)).build()
                } else {
                    dataSpec
                }
                activeDataSource = upstream
                return upstream.open(resolvedSpec)
            }

            activeDataSource = upstream
            return upstream.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            activeDataSource?.read(buffer, offset, length) ?: -1

        override fun getUri(): Uri? = activeDataSource?.uri

        override fun getResponseHeaders(): Map<String, List<String>> =
            activeDataSource?.responseHeaders ?: emptyMap()

        override fun close() {
            try {
                activeDataSource?.close()
            } finally {
                activeDataSource = null
            }
        }
    }
    
    internal fun createRenderersFactory(context: Context): DefaultRenderersFactory {
        return DefaultRenderersFactory(context.applicationContext).setEnableDecoderFallback(true)
    }
    
    fun startDownload(context: Context, mediaItem: MediaItem, resolution: String, metadata: Map<String, String>, totalSize: Long = 0, offlineLicenseExpireTime: Long = DownloadConstants.FIFTEEN_DAYS_IN_SECONDS) {
        Log.d(TAG, "Preparing download for: ${mediaItem.mediaId}")
        val title = mediaItem.mediaMetadata.title?.toString() ?: "Undefined"
        val thumbnailUrl = mediaItem.mediaMetadata.artworkUri?.toString() ?: ""
        
        Log.d(TAG, "Download metadata - Title: $title, Thumbnail: $thumbnailUrl")
        val trackSelectionParameters = buildTrackSelectionParameters(resolution)
        val helper = DownloadHelper.forMediaItem(
            mediaItem,
            trackSelectionParameters,
            createRenderersFactory(context),
            getDataSourceFactory(context)
        )
        
        helper.prepare(object : DownloadHelper.Callback {
            override fun onPrepared(helper: DownloadHelper, tracksInfoAvailable: Boolean) {
                try {
                    Log.d(TAG, "Download prepared for: ${mediaItem.mediaId}")
                    val baseRequest = helper.getDownloadRequest(mediaItem.mediaId.toByteArray())
                    
                    val drmSecurityLevel = if (isMediaItemContainsDrm(mediaItem)) {
                        if (WidevinePlaybackLevelResolver.shouldUseL3Drm()) "L3" else "L1"
                    } else null

                    val metadataJson = createDownloadMetadata(title, thumbnailUrl, totalSize, metadata, drmSecurityLevel)
                    val request = createDownloadRequest(mediaItem.mediaId, baseRequest, metadataJson)
                        
                    Log.d(TAG, "Created download request with ID: ${request.id} for URL: ${request.uri}")

                    // Track information isn't available yet (commonly for progressive sources);
                    // findDrmFormat() must not be called in that case.
                    if (isMediaItemContainsDrm(mediaItem)) {
                        if (!tracksInfoAvailable) {
                            ManifestShieldDownloadRegistry.removeInMemory(mediaItem.mediaId)
                            Log.e(TAG, "DRM download failed: track info unavailable for ${mediaItem.mediaId}")
                        } else {
                            val drmRequest = mediaItem.localConfiguration?.drmConfiguration?.let { drmConfig ->
                                handleDrmDownload(context, drmConfig, helper, request, offlineLicenseExpireTime)
                            }
                            if (drmRequest != null) {
                                enqueueDownload(context, mediaItem.mediaId, drmRequest, "DRM download started for: ${mediaItem.mediaId}, resolution: $resolution")
                            } else {
                                ManifestShieldDownloadRegistry.removeInMemory(mediaItem.mediaId)
                            }
                        }
                    } else {
                        enqueueDownload(context, mediaItem.mediaId, request, "Download started for: ${mediaItem.mediaId}, resolution: $resolution")
                    }
                } finally {
                    helper.release()
                }
            }
            
            override fun onPrepareError(helper: DownloadHelper, e: IOException) {
                try {
                    ManifestShieldDownloadRegistry.removeInMemory(mediaItem.mediaId)
                    Log.e(TAG, "Error preparing download: ${e.message}", e)
                } finally {
                    helper.release()
                }
            }
        })
    }

    private fun enqueueDownload(
        context: Context,
        assetId: String,
        downloadRequest: DownloadRequest,
        logMessage: String,
    ) {
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            ManifestShieldDownloadRegistry.persist(appContext, assetId)
            TPSDownloadService.sendDownload(appContext, downloadRequest, true)
            Log.d(TAG, logMessage)
        }
    }

    private fun buildTrackSelectionParameters(resolution: String): TrackSelectionParameters {
        val targetHeight = resolution.removeSuffix("p").toIntOrNull() ?: 0
        return if (targetHeight > 0) {
            TrackSelectionParameters.Builder()
                .setMaxVideoSize(Int.MAX_VALUE, targetHeight)
                .setMinVideoSize(0, targetHeight)
                .build()
        } else {
            TrackSelectionParameters.Builder().build()
        }
    }

    private fun createDownloadMetadata(
        title: String,
        thumbnailUrl: String,
        totalSize: Long,
        metadata: Map<String, String>,
        drmSecurityLevel: String? = null
    ): String {
        return JSONObject().apply {
            put(DownloadConstants.KEY_TITLE, title)
            put(DownloadConstants.KEY_THUMBNAIL_URL, thumbnailUrl)
            put(DownloadConstants.KEY_CALCULATED_SIZE_BYTES, totalSize)
            drmSecurityLevel?.let { put(DownloadConstants.KEY_DRM_SECURITY_LEVEL, it) }

            if (metadata.isNotEmpty()) {
                put(DownloadConstants.KEY_CUSTOM_METADATA, JSONObject(metadata as Map<*, *>))
            }
        }.toString()
    }

    private fun createDownloadRequest(mediaId: String, baseRequest: DownloadRequest, metadataJson: String): DownloadRequest {
        return DownloadRequest.Builder(mediaId, baseRequest.uri)
            .setMimeType(baseRequest.mimeType)
            .setStreamKeys(baseRequest.streamKeys)
            .setData(metadataJson.toByteArray(Charsets.UTF_8))
            .build()
    }
    
    fun pauseDownload(context: Context, id: String) {
        Log.d(TAG, "Pausing download: $id")
        getDownloadManager(context).setStopReason(id, STOP_REASON_PAUSED)
    }
    
    fun resumeDownload(context: Context, id: String) {
        Log.d(TAG, "Resuming download: $id")
        getDownloadManager(context).setStopReason(id, STOP_REASON_NONE)
        TPSDownloadService.resumeDownloads(context)
    }
    
    fun removeDownload(context: Context, id: String) {
        Log.d(TAG, "Removing download: $id")
        TPSDownloadService.removeDownload(context, id)
    }
    
    fun removeAllDownloads(context: Context) {
        Log.d(TAG, "Removing all downloads")
        TPSDownloadService.removeAllDownloads(context)
    }

    fun handleDrmDownload(
        context: Context,
        drmConfig: MediaItem.DrmConfiguration,
        helper: DownloadHelper,
        baseRequest: DownloadRequest,
        offlineLicenseExpireTime: Long = DownloadConstants.FIFTEEN_DAYS_IN_SECONDS
    ): DownloadRequest? {
        val downloadLicenseUri = buildDownloadLicenseUri(drmConfig.licenseUri?.toString(), offlineLicenseExpireTime) ?: return null
        val drmFormat = findDrmFormat(helper) ?: return null
        val dataSourceFactory = createDataSourceFactory(context, drmConfig)

        return downloadLicenseAndBuildRequest(
            context = context,
            licenseUri = downloadLicenseUri,
            drmFormat = drmFormat,
            baseRequest = baseRequest,
            dataSourceFactory = dataSourceFactory
        )
    }

    internal suspend fun tryRenewOfflineLicense(
        context: Context,
        assetId: String,
        player: TPStreamsPlayer,
    ): Boolean {
        val download = DownloadClient.getInstance(context).getDownload(assetId) ?: return false
        val keySetId = download.request.keySetId ?: return false
        val remainingSeconds = withContext(Dispatchers.IO) {
            try {
                val helper = WidevineDrmSessionManagerProvider.createOfflineLicenseHelper(
                    licenseUri = "", // Media3's duration query uses the stored key set.
                    dataSourceFactory = getDataSourceFactory(context),
                    securityLevel = getStoredDrmSecurityLevel(download.request.data),
                )
                try {
                    val durations = helper.getLicenseDurationRemainingSec(keySetId)
                    minOf(durations.first, durations.second)
                } finally {
                    helper.release()
                }
            } catch (error: androidx.media3.exoplayer.drm.DrmSession.DrmSessionException) {
                Log.w(TAG, "Could not read offline license duration for asset: $assetId", error)
                null
            }
        }
        if (remainingSeconds == null || remainingSeconds == C.TIME_UNSET || remainingSeconds > 60L) return false

        renewDrmLicense(context, assetId, player)
        return true
    }

    fun renewDrmLicense(
        context: Context,
        assetId: String,
        player: TPStreamsPlayer, 
        onSuccess: (() -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ) {
        Log.d(TAG, "Renewing DRM license for asset: $assetId")

        val download = DownloadClient.getInstance(context).getDownload(assetId) ?: run {
            Log.e(TAG, "Download not found for asset: $assetId")
            onError?.invoke("Download not found")
            return
        }

        player.getDownloadDrmLicenseUrl { freshLicenseUrl ->
            if (freshLicenseUrl.isNotEmpty()) {
                Log.d(TAG, "Got fresh license URL: $freshLicenseUrl")
                performLicenseRenewal(context , player, assetId, freshLicenseUrl, download, onSuccess, onError)
            } else {
                Log.e(TAG, "Failed to get fresh license URL")
                onError?.invoke("Failed to get fresh license URL")
            }
        }
    }

    private fun performLicenseRenewal(
        context: Context,
        player: TPStreamsPlayer,
        assetId: String,
        licenseUri: String,
        download: Download,
        onSuccess: (() -> Unit)?,
        onError: ((String) -> Unit)?
    ) {
        val newDrmConfig = MediaItem.DrmConfiguration.Builder(C.WIDEVINE_UUID)
            .setLicenseUri(licenseUri)
            .build()
        
        val mediaItem = buildMediaItemFromDownload(download) ?: run {
            Log.e(TAG, "Failed to build media item for license renewal")
            onError?.invoke("Failed to build media item")
            return
        }
        
        val newMediaItem = mediaItem.buildUpon()
            .setDrmConfiguration(newDrmConfig)
            .build()
        
        val helper = DownloadHelper.forMediaItem(
            newMediaItem,
            TrackSelectionParameters.Builder().build(),
            createRenderersFactory(context),
            getDataSourceFactory(context)
        )
        
        helper.prepare(object : DownloadHelper.Callback {
            override fun onPrepared(helper: DownloadHelper, tracksInfoAvailable: Boolean) {
                // Track information isn't available yet (commonly for progressive sources);
                // license renewal reads track info, which must not be queried in this case.
                if (!tracksInfoAvailable) {
                    Log.e(TAG, "Track info unavailable for license renewal of $assetId")
                    onError?.invoke("Failed to renew license: track info unavailable")
                    helper.release()
                    return
                }
                try {
                    val drmFormat = findDrmFormat(helper)
                    if (drmFormat != null) {
                        val storedLevel = getStoredDrmSecurityLevel(download.request.data)
                        val licenseHelper = WidevineDrmSessionManagerProvider.createOfflineLicenseHelper(
                            licenseUri,
                            getDataSourceFactory(context),
                            DrmSessionEventListener.EventDispatcher(),
                            securityLevel = storedLevel
                        )
                        
                        try {
                            val keySetId = licenseHelper.downloadLicense(drmFormat)
                            Log.d(TAG, "Successfully downloaded fresh license with KeySetId: $keySetId")

                            val newDownloadRequest = cloneDownloadRequestWithNewKeys(
                                download.request,
                                keySetId,
                                securityLevel = storedLevel ?: "L1"
                            )
                            val newDownload = cloneDownloadWithNewDownloadRequest(download, newDownloadRequest)

                            val downloadIndex = downloadManager.downloadIndex as? DefaultDownloadIndex
                            if (downloadIndex != null) {
                                downloadIndex.putDownload(newDownload)
                                DownloadClient.getInstance(context).updateCachedDownload(newDownload)
                                val newMediaItem = buildMediaItemFromDownload(newDownload)
                                if (newMediaItem != null) {
                                    player.refreshPlaybackWithDownloadMediaItem(newMediaItem)
                                    Log.d(TAG, "Download updated with new license for $assetId")
                                    onSuccess?.invoke()
                                } else {
                                    val errorMsg = "Failed to build media item after license renewal for $assetId"
                                    Log.e(TAG, errorMsg)
                                    onError?.invoke(errorMsg)
                                }
                            } else {
                                val errorMsg = "Failed to cast download index to DefaultDownloadIndex for $assetId"
                                Log.e(TAG, errorMsg)
                                onError?.invoke(errorMsg)
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Error downloading license: ${e.message}", e)
                            onError?.invoke("Failed to download license: ${e.message}")
                        } finally {
                            licenseHelper.release()
                        }
                    } else {
                        Log.e(TAG, "No DRM format found for license renewal")
                        onError?.invoke("No DRM format found")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error preparing helper for license download: ${e.message}", e)
                    onError?.invoke("Error preparing download: ${e.message}")
                } finally {
                    helper.release()
                }
            }
            
            override fun onPrepareError(helper: DownloadHelper, e: IOException) {
                Log.e(TAG, "Error preparing helper for license download: ${e.message}", e)
                onError?.invoke("Error preparing download: ${e.message}")
                helper.release()
            }
        })
    }

    private fun cloneDownloadRequestWithNewKeys(
        downloadRequest: DownloadRequest,
        keySetId: ByteArray,
        securityLevel: String
    ): DownloadRequest {
        val updatedData = updateDrmSecurityLevelInData(
            downloadRequest.data,
            securityLevel
        )
        return DownloadRequest.Builder(
            downloadRequest.id,
            downloadRequest.uri
        )
            .setStreamKeys(downloadRequest.streamKeys)
            .setCustomCacheKey(downloadRequest.customCacheKey)
            .setKeySetId(keySetId)
            .setData(updatedData)
            .setMimeType(downloadRequest.mimeType)
            .build()
    }

    private fun updateDrmSecurityLevelInData(data: ByteArray?, level: String): ByteArray {
        return try {
            val json = if (data != null) JSONObject(String(data, Charsets.UTF_8)) else JSONObject()
            json.put(DownloadConstants.KEY_DRM_SECURITY_LEVEL, level)
            json.toString().toByteArray(Charsets.UTF_8)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to update DRM security level in download metadata", e)
            data ?: ByteArray(0)
        }
    }

    private fun cloneDownloadWithNewDownloadRequest(
        download: Download,
        downloadRequest: DownloadRequest
    ): Download {
        return Download(
            download.request.copyWithMergedRequest(downloadRequest),
            download.state,
            download.startTimeMs,
            download.updateTimeMs,
            download.contentLength,
            download.stopReason,
            download.failureReason
        )
    }

    private fun buildDownloadLicenseUri(licenseUri: String?, offlineLicenseExpireTime: Long): String? {
        val uri = licenseUri ?: return null
        val uriBuilder = Uri.parse(uri).buildUpon()
            .appendQueryParameter("download", "true")
        if (offlineLicenseExpireTime > 0) {
            uriBuilder.appendQueryParameter("license_duration_seconds", offlineLicenseExpireTime.toString())
            uriBuilder.appendQueryParameter("rental_duration_seconds", offlineLicenseExpireTime.toString())
        }
        return uriBuilder.build().toString()
    }

    fun isMediaItemContainsDrm(mediaItem: MediaItem): Boolean {
        return mediaItem.localConfiguration?.drmConfiguration != null
    }

    private fun findDrmFormat(helper: DownloadHelper): Format? {
        val trackGroups = helper.getTrackGroups(0)
    
        return (0 until trackGroups.length).firstNotNullOfOrNull { i ->
            (0 until trackGroups[i].length).map { j -> trackGroups[i].getFormat(j) }
                .firstOrNull { it.drmInitData != null }
        }
    }

    private fun createDataSourceFactory(
        context: Context,
        drmConfig: MediaItem.DrmConfiguration
    ): DataSource.Factory {
        val httpDataSourceFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setUserAgent(PlayerUserAgent.get(context))
            .setDefaultRequestProperties(drmConfig.licenseRequestHeaders)

        return DefaultDataSource.Factory(context, httpDataSourceFactory)
    }

    private fun downloadLicenseAndBuildRequest(
        context: Context,
        licenseUri: String,
        drmFormat: Format,
        baseRequest: DownloadRequest,
        dataSourceFactory: DataSource.Factory
    ): DownloadRequest? {
        val actualLevel = if (WidevinePlaybackLevelResolver.shouldUseL3Drm()) "L3" else "L1"
        val licenseHelper = WidevineDrmSessionManagerProvider.createOfflineLicenseHelper(
            licenseUri,
            dataSourceFactory,
            DrmSessionEventListener.EventDispatcher(),
            securityLevel = actualLevel
        )

        return licenseHelper.run {
            try {
                val keySetId = downloadLicense(drmFormat)
                Log.d("DRM", "DRM download started with the KeySetId: ${keySetId?.contentToString()}")

                val updatedData = updateDrmSecurityLevelInData(baseRequest.data, actualLevel)

                DownloadRequest.Builder(baseRequest.id, baseRequest.uri)
                    .setMimeType(baseRequest.mimeType)
                    .setStreamKeys(baseRequest.streamKeys)
                    .setKeySetId(keySetId)
                    .setData(updatedData)
                    .build()
            } catch (e: Exception) {
                Log.e("DRM", "Failed to handle DRM content: ${e.message}", e)
                null
            } finally {
                release()
            }
        }
    }

    fun buildMediaItemFromDownload(download: Download): MediaItem? {
        val request = download.request
        val builder = request.toMediaItem().buildUpon()
            .setMediaId(request.id)
    
        val keySetId = request.keySetId
    
        if (keySetId != null) {
            val headers = mutableMapOf<String, String>()
            val storedLevel = getStoredDrmSecurityLevel(request.data)
            val effectiveLevel = storedLevel ?: WidevinePlaybackLevelResolver.getNativeWidevineLevel()?.let { if (it == "L3") "L3" else "L1" } ?: "L1"
            headers["X-TPStreams-Security-Level"] = effectiveLevel

            val drmConfig = MediaItem.DrmConfiguration.Builder(C.WIDEVINE_UUID)
                .setKeySetId(keySetId)
                .setLicenseRequestHeaders(headers)
                .setMultiSession(false)
                .build()
    
            builder.setDrmConfiguration(drmConfig)
        }
        
        Log.d("TPStreamsPlayer", "Building media item from download with ID: ${request.id}")
        return builder.build()
    }

    internal fun getStoredDrmSecurityLevel(data: ByteArray?): String? {
        if (data == null) return null
        return try {
            val json = JSONObject(String(data, Charsets.UTF_8))
            json.optString(DownloadConstants.KEY_DRM_SECURITY_LEVEL).takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read DRM security level from download metadata", e)
            null
        }
    }



    
    @Synchronized
    fun releaseResources() {
        if (!isInitialized) return
        
        downloadManager.release()
        downloadCache.release()
        downloadExecutor?.shutdownNow()
        ManifestShieldDownloadRegistry.releaseInMemory()
        isInitialized = false
        Log.d(TAG, "Download resources released")
    }
} 
