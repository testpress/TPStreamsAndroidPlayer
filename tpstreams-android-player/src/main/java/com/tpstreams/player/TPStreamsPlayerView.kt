package com.tpstreams.player

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.util.AttributeSet
import android.util.Log
import android.util.LruCache
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import com.tpstreams.player.constants.NetworkDiagnostics
import com.tpstreams.player.constants.PlaybackError
import com.tpstreams.player.ui.PlayerErrorViewController
import com.tpstreams.player.ui.PlayerSheetManager

import android.util.Xml
import org.xmlpull.v1.XmlPullParser

@UnstableApi
class TPStreamsPlayerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : PlayerView(context, attrs, defStyleAttr) {

    /**
     * True when this view is actively using [TextureView] as its video rendering surface.
     * Used to guard against Widevine L1 DRM playback on TextureView, which would result
     * in a silent black screen.
     */
    private val isTextureViewMode: Boolean
        get() = videoSurfaceView is TextureView

    // Controllers
    private val fullscreenMode = FullscreenMode(this)
    private val downloadActions = DownloadActions(this)
    private val settingsPanel = SettingsPanel(this)
    private val captions = Captions(this)
    private val contextAccess = ContextAccess(this)
    private val watermarkControllers = mutableListOf<BaseWatermarkController<*>>()
    private val imageWatermarkCache = object : LruCache<ImageWatermarkController.BitmapKey, Bitmap>(
        IMAGE_WATERMARK_CACHE_MAX_BYTES
    ) {
        override fun sizeOf(key: ImageWatermarkController.BitmapKey, value: Bitmap): Int =
            value.allocationByteCount
    }
    private val errorViewController = PlayerErrorViewController(this)
    private val sheetManager = PlayerSheetManager(settingsPanel, captions, downloadActions) { getPlayer() }
    private val zoomController = PlayerZoomController(this)
    private val doubleTapSeekController = DoubleTapSeekController(this)

    private var playerControlView: TPStreamsPlayerControlView? = null
    private var orientationEventListener: OrientationListener? = null
    private var autoFullscreenOnRotateEnabled = true
    /**
     * The lifecycle manager is owned by [TPStreamsPlayer] and accessed here as a computed
     * property. This ensures the manager survives [setPlayer] surface-swap round-trips
     * (e.g. fullscreen transitions) without being recreated and losing its state.
     */
    val lifecycleManager: PlayerLifecycleManager?
        get() = getPlayer()?.lifecycleManager

    private var bufferingView: View? = null

    private val liveBadge: View? by lazy { findViewById(R.id.live_badge) }
    private val durationView: View? by lazy { findViewById(androidx.media3.ui.R.id.exo_duration) }
    private val separatorView: View? by lazy { findViewById(R.id.exo_time_separator) }

    private val playbackStateListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            this@TPStreamsPlayerView.keepScreenOn = isPlaying
            if (isPlaying) hideErrorMessage()
            notifyWatermarkPlayerState()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_IDLE -> showLoading()
                Player.STATE_BUFFERING -> showLoading()
                Player.STATE_READY -> {
                    hideLoading()
                    hideErrorMessage()
                }
                Player.STATE_ENDED -> hideLoading()
            }
            notifyWatermarkPlayerState()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {}
    }

    private val tracksStateListener = object : Player.Listener {
        override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
            if (checkAndHandleTextureViewL1Drm()) return
            settingsPanel.updateAvailableResolutions()
            captions.updateAvailableCaptions()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_READY) {
                captions.updateAvailableCaptions()
            }
        }
    }

    private val viewPlayerListener = object : TPStreamsPlayer.ViewListener {
        override fun onError(error: PlaybackError, message: String) {
            hideLoading()
            post { showErrorMessage(message) }
        }

        override fun onNetworkError(error: PlaybackError, message: String, diagnostics: NetworkDiagnostics) {
            post {
                hideLoading()
                showNetworkDiagnostics(error, diagnostics)
            }
        }

        override fun onNetworkDiagnosticsStarted() {
            post { showDiagnosingState() }
        }
    }

    // Bottom sheets (delegated to sheetManager for backward compatibility)
    val settingsBottomSheet: PlayerSettingsBottomSheet get() = sheetManager.settingsBottomSheet
    val qualityOptionsBottomSheet: QualityOptionsBottomSheet get() = sheetManager.qualityOptionsBottomSheet
    val advancedResolutionBottomSheet: AdvancedResolutionBottomSheet get() = sheetManager.advancedResolutionBottomSheet
    val playbackSpeedBottomSheet: PlaybackSpeedBottomSheet get() = sheetManager.playbackSpeedBottomSheet
    val captionsBottomSheet: CaptionsBottomSheet get() = sheetManager.captionsBottomSheet
    val downloadOptionsBottomSheet: DownloadOptionsBottomSheet get() = sheetManager.downloadOptionsBottomSheet
    val downloadActionBottomSheet: DownloadActionBottomSheet get() = sheetManager.downloadActionBottomSheet

    init {
        attrs?.let {
            val typedArray = context.obtainStyledAttributes(it, R.styleable.TPStreamsPlayerView, defStyleAttr, 0)
            try {
                zoomController.isEnabled = typedArray.getBoolean(
                    R.styleable.TPStreamsPlayerView_enable_pinch_to_zoom,
                    zoomController.isEnabled
                )
                zoomController.maxScale = typedArray.getFloat(
                    R.styleable.TPStreamsPlayerView_max_zoom_scale,
                    zoomController.maxScale
                ).coerceAtLeast(1.0f)
                zoomController.showZoomIndicator = typedArray.getBoolean(
                    R.styleable.TPStreamsPlayerView_show_zoom_indicator,
                    zoomController.showZoomIndicator
                )
                zoomController.zoomOnlyInFullscreen = typedArray.getBoolean(
                    R.styleable.TPStreamsPlayerView_zoom_only_in_fullscreen,
                    zoomController.zoomOnlyInFullscreen
                )
                doubleTapSeekController.isEnabled = typedArray.getBoolean(
                    R.styleable.TPStreamsPlayerView_enable_double_tap_to_seek,
                    doubleTapSeekController.isEnabled
                )
                val seekInc = typedArray.getInt(
                    R.styleable.TPStreamsPlayerView_double_tap_seek_increment_ms,
                    -1
                )
                if (seekInc > 0) {
                    doubleTapSeekController.seekIncrementMs = seekInc.toLong()
                }
            } finally {
                typedArray.recycle()
            }
        }
        onFinishInflate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        getPlayer()?.addListener(playbackStateListener)
        errorViewController.ensureErrorOverlaySetup()
        zoomController.setup()

        // Re-apply FLAG_SECURE on re-attach — handles fullscreen transitions where the view is
        // temporarily detached from its parent and re-parented to the decor view.
        if (getPlayer() != null) {
            applySecureFlag()
        }

        post {
            if (autoFullscreenOnRotateEnabled) {
                enableAutoFullscreenOnRotate()
            }
            watermarkControllers.forEach { it.onViewAttached() }
            restoreRequestedFullscreenIfNeeded()
        }
    }

    private fun restoreRequestedFullscreenIfNeeded() {
        val player = getPlayer() ?: return

        if (
            player.isFullscreenRequested &&
            !fullscreenMode.isInFullscreenMode() &&
            !fullscreenMode.isInTransition() &&
            isAttachedToWindow
        ) {
            fullscreenMode.enterFullscreen()
        }
    }

    /**
     * Checks if TextureView mode is active on an L1-capable device with a DRM-protected stream.
     * When detected, halts playback permanently and displays an error message to prevent
     * a silent black screen and UI shuddering.
     *
     * @return true if incompatible DRM+TextureView combination is detected and handled.
     */
    private fun checkAndHandleTextureViewL1Drm(): Boolean {
        if (!isTextureViewMode) return false
        val player = getPlayer() ?: return false
        val isL1Device = com.tpstreams.player.util.WidevinePlaybackLevelResolver
            .getNativeWidevineLevel() == "L1"
        if (isL1Device && player.isDrmContent) {
            Log.w(
                TAG,
                "TPStreamsPlayerView is in TextureView mode on a Widevine L1 device " +
                "with DRM-protected content. Playback halted to prevent black screen and UI shuddering."
            )
            player.stop()
            player.notifyError(
                PlaybackError.UNSPECIFIED,
                "This video requires a secure display mode that the player could not use."
            )
            return true
        }
        return false
    }

    fun setAutoFullscreenOnRotateEnabled(enabled: Boolean) {
        if (autoFullscreenOnRotateEnabled == enabled) return
        autoFullscreenOnRotateEnabled = enabled
        if (enabled) {
            enableAutoFullscreenOnRotate()
        } else {
            disableAutoFullscreenOnRotate()
        }
    }

    override fun onFinishInflate() {
        super.onFinishInflate()
        playerControlView = findViewById(androidx.media3.ui.R.id.exo_controller) as? TPStreamsPlayerControlView

        errorViewController.ensureErrorOverlaySetup()
        cacheBufferingView()
        setupSettingsButton()
        setupFullscreenButton()
        showFullscreenButton()
        setupControllerVisibilityListener()
        zoomController.setup()
        doubleTapSeekController.setup()
    }

    private fun cacheBufferingView() {
        if (bufferingView == null) {
            bufferingView = findViewById(androidx.media3.ui.R.id.exo_buffering)
        }
    }

    private fun setupSettingsButton() {
        playerControlView?.setOnSettingsClickListener {
            settingsPanel.showSettings()
        }
    }

    private fun setupFullscreenButton() {
        playerControlView?.setOnFullscreenClickListener {
            toggleFullscreen()
        }
    }

    override fun setFullscreenButtonState(isFullscreen: Boolean) {
        playerControlView?.setFullscreenState(isFullscreen)
        zoomController.resetZoom(animated = false)
    }

    fun showFullscreenButton() {
        playerControlView?.findViewById<View>(androidx.media3.ui.R.id.exo_fullscreen)?.visibility = View.VISIBLE
    }

    fun toggleFullscreen() {
        if (!fullscreenMode.isInFullscreenMode()) {
            fullscreenMode.enterFullscreen()
        } else {
            val isPhysicallyLandscape = orientationEventListener?.isCurrentlyLandscape == true ||
                resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            fullscreenMode.exitFullscreen(suppressAutoReentry = isPhysicallyLandscape)
        }

        post {
            val tpPlayer = getPlayer()
            if (tpPlayer != null) {
                updateLiveStreamUI(tpPlayer.isLiveStream)
            }
        }
    }

    fun enableAutoFullscreenOnRotate() {
        disableAutoFullscreenOnRotate()

        orientationEventListener = OrientationListener(context).apply {
            onPortraitDetected = {
                getPlayer()?.suppressAutoFullscreenUntilPortrait = false
            }
            setOnChangeListener { isLandscape ->
                post { applyAutoFullscreenForOrientation(isLandscape) }
            }
            start()
        }
    }

    /**
     * Stops the physical orientation sensor listener without changing [autoFullscreenOnRotateEnabled].
     * Called during [onDetachedFromWindow] as well as [setAutoFullscreenOnRotateEnabled]; callers
     * wanting to disable both sensor- and configuration-driven fullscreen should call
     * `setAutoFullscreenOnRotateEnabled(false)`.
     */
    fun disableAutoFullscreenOnRotate() {
        orientationEventListener?.stop()
        orientationEventListener = null
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!autoFullscreenOnRotateEnabled) return

        val isLandscape = when (newConfig.orientation) {
            Configuration.ORIENTATION_LANDSCAPE -> true
            Configuration.ORIENTATION_PORTRAIT -> false
            else -> return
        }
        post { applyAutoFullscreenForOrientation(isLandscape) }
    }

    private fun applyAutoFullscreenForOrientation(isLandscape: Boolean) {
        val decorView = (getActivity() as? ComponentActivity)?.window?.decorView
        val isInDecorView = decorView != null && parent === decorView
        var transitioned = false

        if (isLandscape) {
            val isSuppressed = getPlayer()?.suppressAutoFullscreenUntilPortrait == true
            if (!isInDecorView && !fullscreenMode.isInFullscreenMode() && !fullscreenMode.isInTransition() && !isSuppressed) {
                fullscreenMode.enterFullscreen()
                transitioned = true
            }
        } else {
            getPlayer()?.suppressAutoFullscreenUntilPortrait = false
            if (isInDecorView && fullscreenMode.isInFullscreenMode() && !fullscreenMode.isInTransition()) {
                fullscreenMode.exitFullscreen(suppressAutoReentry = false)
                transitioned = true
            }
        }

        if (transitioned) {
            post { getPlayer()?.let { updateLiveStreamUI(it.isLiveStream) } }
        }
    }

    override fun setPlayer(player: Player?) {
        // If the player is being removed while in fullscreen (e.g. host app calls setPlayer(null)
        // in onDestroy), restore the view hierarchy, orientation and system UI first — otherwise
        // the view stays stranded in the DecorView after the player is released.
        // Guard against isInTransition: exitFullscreen() calls setPlayer(null) internally as part
        // of its own transition — without this guard, restoreUI() would be called twice, with the
        // second call trying to remove a view that is no longer in the DecorView.
        if (player == null && fullscreenMode.isInFullscreenMode() && !fullscreenMode.isInTransition()) {
            val activity = getActivity() as? ComponentActivity
            if (activity != null && !activity.isChangingConfigurations && !activity.isFinishing && !activity.isDestroyed) {
                fullscreenMode.restoreUI(activity)
            }
        }

        // Use super.getPlayer() for the identity check so non-TPStreams players are compared
        // correctly, and so this also runs after fullscreen cleanup for an already-empty view.
        if (player == super.getPlayer()) return

        errorViewController.ensureErrorOverlaySetup()

        // Clean up previous player
        val previousPlayer = getPlayer()
        if (previousPlayer is TPStreamsPlayer) {
            val message = "[${previousPlayer.playbackSessionId}] Surface DETACH"
            Log.d(TPStreamsPlayer.DEBUG_TAG, message)
            previousPlayer.recordPlaybackLog(message)
            previousPlayer.removeListener(viewPlayerListener)
            previousPlayer.onLiveStreamStatusChanged = null
            previousPlayer.removeListener(tracksStateListener)
        }
        previousPlayer?.removeListener(playbackStateListener)

        super.setPlayer(player)

        // Apply any resolution preference that was set before the player was attached
        settingsPanel.applyResolutionPreference()

        if (player is TPStreamsPlayer) {
            val message = "[${player.playbackSessionId}] Surface ATTACH"
            Log.d(TPStreamsPlayer.DEBUG_TAG, message)
            player.recordPlaybackLog(message)
        }



        if (player == null) {
            // Explicitly clear FLAG_SECURE when the player is released.
            removeSecureFlag()
        }
        if (player != null) {
            // Apply FLAG_SECURE for all playback to block screen recording and screenshots.
            applySecureFlag()
            when (player.playbackState) {
                Player.STATE_IDLE -> showLoading()
                Player.STATE_BUFFERING -> {
                    showLoading()
                    hideErrorMessage()
                }
                Player.STATE_READY -> {
                    hideLoading()
                    hideErrorMessage()
                }
                Player.STATE_ENDED -> hideLoading()
            }
            player.addListener(playbackStateListener)

            if (player is TPStreamsPlayer) {
                player.addListener(tracksStateListener)
                player.addListener(viewPlayerListener)
                captions.updateAvailableCaptions()

                player.onLiveStreamStatusChanged = { isLiveStream ->
                    updateLiveStreamUI(isLiveStream)
                }
                updateLiveStreamUI(player.isLiveStream)

                restoreRequestedFullscreenIfNeeded()
            }
        } else {
            hideErrorMessage()
            hideLoading()
            updateLiveStreamUI(false)
        }
    }

    /**
     * Updates the UI elements for live stream playback
     * Shows LIVE badge and hides duration for active live streams
     */
    private fun updateLiveStreamUI(isLiveStream: Boolean) {
        liveBadge?.visibility = if (isLiveStream) View.VISIBLE else View.INVISIBLE

        if (isLiveStream) {
            durationView?.visibility = View.INVISIBLE
            separatorView?.visibility = View.INVISIBLE
        } else {
            durationView?.visibility = View.VISIBLE
            separatorView?.visibility = View.VISIBLE
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)

        // Reposition watermark on layout changes (fullscreen, rotation, resize)
        watermarkControllers.forEach { it.onParentLayout() }

        // Ensure error overlay is properly laid out when view is measured
        errorViewController.onParentLayout(left, top, right, bottom)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        getPlayer()?.removeListener(playbackStateListener)
        disableAutoFullscreenOnRotate()
        watermarkControllers.forEach { it.onViewDetached() }
        zoomController.resetZoom(animated = false)
        zoomController.destroy()
        doubleTapSeekController.onDetachedFromWindow()

        // Always remove FLAG_SECURE on detach. In a Single-Activity architecture the Activity
        // is rarely finishing during normal navigation, so guarding on isFinishing would leak
        // the flag to unrelated screens. onAttachedToWindow() re-applies it when the view is
        // re-attached for fullscreen transitions.
        removeSecureFlag()
    }

    /**
     * Sets the desired video resolution for playback and updates the settings UI.
     * This is a user preference — the actual resolution may be capped by [TPStreamsPlayer.setMaxResolution].
     */
    fun setVideoResolution(height: Int) {
        require(height > 0) { "Resolution height must be positive: $height" }
        settingsPanel.setPreferredResolutionHeight(height)
    }

    override fun getPlayer(): TPStreamsPlayer? {
        return super.getPlayer() as? TPStreamsPlayer
    }

    fun getActivity() = contextAccess.getActivity()

    private fun showErrorMessage(message: String) {
        errorViewController.showErrorMessage(message)
    }

    private fun showDiagnosingState() {
        errorViewController.showDiagnosingState()
    }

    private fun showNetworkDiagnostics(error: PlaybackError, diagnostics: NetworkDiagnostics) {
        errorViewController.showNetworkDiagnostics(error, diagnostics)
    }

    private fun hideErrorMessage() {
        errorViewController.hideErrorMessage()
    }

    private fun showLoading() {
        bufferingView?.visibility = View.VISIBLE
    }

    private fun hideLoading() {
        bufferingView?.visibility = View.GONE
    }

    // ── Watermark ────────────────────────────────────────────────────────

    /**
     * Replaces the displayed watermarks. This view automatically reuses cached image bitmaps
     * for matching sources and display sizes.
     */
    fun setWatermarks(configs: List<BaseWatermarkConfig>) {
        clearWatermarks()

        configs.forEach { config ->
            val controller: BaseWatermarkController<*> = when (config) {
                is TextWatermarkConfig -> TextWatermarkController(this).also { it.apply(config) }
                is ImageWatermarkConfig -> ImageWatermarkController(this, imageWatermarkCache)
                    .also {
                        it.onControlsVisibilityChanged(playerControlView?.visibility == View.VISIBLE)
                        it.apply(config)
                    }
            }
            watermarkControllers.add(controller)
        }
    }

    fun clearWatermarks() {
        watermarkControllers.forEach { it.destroy() }
        watermarkControllers.clear()
    }

    private var externalControllerVisibilityListener: PlayerView.ControllerVisibilityListener? = null

    override fun setControllerVisibilityListener(listener: PlayerView.ControllerVisibilityListener?) {
        this.externalControllerVisibilityListener = listener
    }

    private fun setupControllerVisibilityListener() {
        super.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
            val isVisible = visibility == View.VISIBLE
            playerControlView?.postInvalidate()
            postInvalidate()
            watermarkControllers.forEach { it.onControlsVisibilityChanged(isVisible) }
            externalControllerVisibilityListener?.onVisibilityChanged(visibility)
        })
    }

    private fun notifyWatermarkPlayerState() {
        val player = getPlayer() ?: return
        watermarkControllers.forEach {
            it.onPlayerStateChanged(
                isPlaying = player.isPlaying,
                playbackState = player.playbackState
            )
        }
    }

    companion object {
        private const val TAG = "TPStreamsPlayerView"
        private const val IMAGE_WATERMARK_CACHE_MAX_BYTES = 4 * 1024 * 1024

        /**
         * Returns an [AttributeSet] that configures [PlayerView] to render video using [TextureView].
         * Pass this as the [attrs] parameter when instantiating [TPStreamsPlayerView] in Flutter
         * Texture Layer Hybrid Composition mode ([PlatformViewsService.initSurfaceAndroidView]).
         *
         * **WARNING:** [TextureView] is only safe for non-DRM or Widevine L3 (software) content.
         * Widevine L1 (hardware-secure) DRM requires a protected native surface, which only
         * [android.view.SurfaceView] provides. Playing L1 DRM content in TextureView mode will
         * result in a **silent black screen** (audio plays, video does not render).
         *
         * For L1 DRM playback, use the default constructor with `attrs = null` (SurfaceView).
         */
        fun attributeSetForTextureView(context: Context): AttributeSet? {
            return try {
                val parser = context.resources.getLayout(R.layout.tpstreams_player_view_attrs)
                var state = 0
                while (state != XmlPullParser.START_TAG && state != XmlPullParser.END_DOCUMENT) {
                    state = parser.next()
                }
                Xml.asAttributeSet(parser)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to parse TextureView AttributeSet; falling back to SurfaceView", e)
                null
            }
        }

        /**
         * Tracks how many player views are active per Activity.
         *
         * FLAG_SECURE is a window-level flag shared by all views in an Activity. Using a simple
         * per-view boolean to track it causes two bugs in multi-view or Single-Activity scenarios:
         *   1. One view's removeSecureFlag() clears the flag while another view still needs it
         *      (regression — video content becomes screenshot/recording-capable).
         *   2. When a view is detached during navigation without the Activity finishing, the
         *      flag stays on unrelated screens (regression — screenshots blocked everywhere).
         *
         * Solution: ref-count acquisitions per Activity. FLAG_SECURE is set when count rises to 1
         * and cleared only when it drops back to 0. WeakHashMap ensures finished Activities
         * are not leaked.
         *
         * FLAG_SECURE is applied for all playback (DRM and non-DRM) to uniformly prevent
         * screen recording and screenshots while a player is on screen.
         */
        private val activePlayerViewCountByActivity = java.util.WeakHashMap<androidx.fragment.app.FragmentActivity, Int>()

        private fun acquireSecureFlag(activity: androidx.fragment.app.FragmentActivity) {
            val count = (activePlayerViewCountByActivity[activity] ?: 0) + 1
            activePlayerViewCountByActivity[activity] = count
            if (count == 1) {
                activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                Log.d(TAG, "FLAG_SECURE set (active player views: 1)")
            } else {
                Log.d(TAG, "FLAG_SECURE already set (active player views: $count)")
            }
        }

        private fun releaseSecureFlag(activity: androidx.fragment.app.FragmentActivity) {
            val count = ((activePlayerViewCountByActivity[activity] ?: 0) - 1).coerceAtLeast(0)
            if (count == 0) {
                activePlayerViewCountByActivity.remove(activity)
                activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                Log.d(TAG, "FLAG_SECURE cleared (no active player views)")
            } else {
                activePlayerViewCountByActivity[activity] = count
                Log.d(TAG, "FLAG_SECURE kept (active player views: $count)")
            }
        }
    }

    private var secureFlagActivity: androidx.fragment.app.FragmentActivity? = null

    private fun applySecureFlag() {
        if (secureFlagActivity != null) return
        val activity = getActivity() ?: return
        secureFlagActivity = activity
        acquireSecureFlag(activity)
    }

    private fun removeSecureFlag() {
        val activity = secureFlagActivity ?: return
        secureFlagActivity = null
        releaseSecureFlag(activity)
    }

    interface OnZoomChangeListener {
        fun onZoomChanged(scale: Float, translationX: Float, translationY: Float)
        fun onZoomReset()
    }

    private var isZoomInterceptionActive = false

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            isZoomInterceptionActive = false
        }

        if (isPinchToZoomEnabled) {
            val handledByZoom = zoomController.handleTouchEvent(ev)
            val isInteracting = zoomController.isInteracting
            val isMultiTouchZoom = zoomController.isZoomed && ev.pointerCount > 1

            if (!isZoomInterceptionActive && (isInteracting || isMultiTouchZoom || handledByZoom)) {
                // Synthesize ACTION_CANCEL so child views do not remain in a pressed state
                val cancelEvent = MotionEvent.obtain(ev.downTime, ev.eventTime, MotionEvent.ACTION_CANCEL, ev.x, ev.y, 0)
                super.dispatchTouchEvent(cancelEvent)
                cancelEvent.recycle()
                isZoomInterceptionActive = true
            }

            if (isZoomInterceptionActive || handledByZoom) {
                parent?.requestDisallowInterceptTouchEvent(true)
                if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                    isZoomInterceptionActive = false
                }
                return true
            }
        }

        if (isDoubleTapToSeekEnabled && doubleTapSeekController.isSeeking) {
            if (doubleTapSeekController.handleTouchEvent(ev)) {
                return true
            }
        }

        return super.dispatchTouchEvent(ev)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (isDoubleTapToSeekEnabled) {
            val handled = doubleTapSeekController.handleTouchEvent(ev)
            if (handled) return true
        }
        return super.onTouchEvent(ev)
    }

    /**
     * Enables or disables pinch-to-zoom (up to 8x) gestures.
     * Enabled by default.
     */
    var isPinchToZoomEnabled: Boolean
        get() = zoomController.isEnabled
        set(value) { zoomController.isEnabled = value }

    /**
     * The maximum scale factor allowed when zooming. Defaults to 8.0f.
     */
    var maxZoomScale: Float
        get() = zoomController.maxScale
        set(value) { zoomController.maxScale = value }

    /**
     * Whether to show the floating zoom indicator badge (e.g. "2.4x") while zooming.
     * Defaults to true.
     */
    var showZoomIndicator: Boolean
        get() = zoomController.showZoomIndicator
        set(value) { zoomController.showZoomIndicator = value }

    /**
     * The current zoom scale factor (1.0f means unzoomed).
     */
    val currentZoomScale: Float
        get() = zoomController.currentScale

    /**
     * True if the player view is currently zoomed in.
     */
    val isZoomed: Boolean
        get() = zoomController.isZoomed

    /**
     * Resets zoom back to 1.0x (Fit) and centers the content.
     */
    fun resetZoom(animated: Boolean = true) {
        zoomController.resetZoom(animated)
    }

    /**
     * Returns true if the player is currently in fullscreen mode.
     */
    internal fun isInFullscreenMode(): Boolean = fullscreenMode.isInFullscreenMode()

    /**
     * When true, pinch-to-zoom is only active while in fullscreen mode.
     * When false (default), pinch-to-zoom works in both inline and fullscreen modes.
     */
    var zoomOnlyInFullscreen: Boolean
        get() = zoomController.zoomOnlyInFullscreen
        set(value) { zoomController.zoomOnlyInFullscreen = value }

    /**
     * Sets a listener to receive zoom scale and reset events.
     */
    fun setOnZoomChangeListener(listener: OnZoomChangeListener?) {
        zoomController.onZoomChangeListener = listener
    }

    /**
     * Enables or disables double-tap to seek (10s back on left, 10s forward on right).
     * Enabled by default.
     */
    var isDoubleTapToSeekEnabled: Boolean
        get() = doubleTapSeekController.isEnabled
        set(value) { doubleTapSeekController.isEnabled = value }

    /**
     * The seek increment in milliseconds for double-tap seek. Defaults to 10,000ms (10 seconds).
     */
    var doubleTapSeekIncrementMs: Long
        get() = doubleTapSeekController.seekIncrementMs
        set(value) { doubleTapSeekController.seekIncrementMs = value }

    /**
     * Whether to show the visual ripple & chevron overlay during double-tap seeking.
     * Defaults to true.
     */
    var showDoubleTapSeekOverlay: Boolean
        get() = doubleTapSeekController.showSeekOverlay
        set(value) { doubleTapSeekController.showSeekOverlay = value }
}

