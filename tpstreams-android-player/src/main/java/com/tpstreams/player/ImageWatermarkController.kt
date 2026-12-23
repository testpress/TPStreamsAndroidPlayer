package com.tpstreams.player

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Animatable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.Base64
import android.util.Log
import android.util.LruCache
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.annotation.RequiresApi
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.security.MessageDigest

@UnstableApi
internal class ImageWatermarkController(
    parent: TPStreamsPlayerView,
    private val bitmapCache: LruCache<BitmapKey, Bitmap>,
) : BaseWatermarkController<ImageWatermarkConfig>(parent) {

    data class BitmapKey(val sourceId: String, val width: Int, val height: Int)

    private var imageView: ImageView? = null
    private var isControlsVisible = false
    private val shouldHideForControls: Boolean
        get() = isControlsVisible && config?.showWhenControlsVisible != true

    private val motion = WatermarkMotion(::reposition)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var fetchJob: Job? = null

    override fun getTargetX(): Int = config?.x ?: 92
    override fun getTargetY(): Int = config?.y ?: 88
    override fun getTargetOpacity(): Float = config?.opacity ?: 1.0f

    override fun getAnimationCurrentPosition(): Pair<Float, Float>? =
        motion.position(config?.animation, getTargetY())

    override fun createViews(config: ImageWatermarkConfig) {
        val density = parent.context.resources.displayMetrics.density
        val widthPx = (config.width * density).toInt().coerceAtLeast(1)
        val heightPx = (config.height * density).toInt().coerceAtLeast(1)

        val frame = FrameLayout(parent.context).apply {
            isClickable = false
            isFocusable = false
            visibility = View.INVISIBLE
            alpha = config.opacity
            layoutParams = FrameLayout.LayoutParams(widthPx, heightPx)
        }
        container = frame

        val image = ImageView(parent.context).apply {
            isClickable = false
            isFocusable = false
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            if (config.cornerRadius.isFinite() && config.cornerRadius > 0f) {
                val radius = config.cornerRadius * density
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        val image = view as ImageView
                        val drawable = image.drawable ?: return
                        if (view.width == 0 || view.height == 0) return
                        val displayedImage = RectF(drawable.bounds)
                        image.imageMatrix.mapRect(displayedImage)
                        val bounds = Rect().also(displayedImage::round)
                        if (bounds.isEmpty) return
                        val clampedRadius = radius.coerceAtMost(minOf(bounds.width(), bounds.height()) / 2f)
                        outline.setRoundRect(bounds, clampedRadius)
                    }
                }
                clipToOutline = true
            }
        }
        imageView = image
        frame.addView(image)

        fetchJob = scope.launch {
            val drawable = withContext(Dispatchers.IO) {
                loadImage(config, widthPx, heightPx)
            } ?: return@launch

            image.setImageDrawable(drawable)
            image.invalidateOutline()
            frame.alpha = if (shouldHideForControls) 0f else config.opacity
            frame.visibility = if (shouldHideForControls) View.INVISIBLE else View.VISIBLE
            config.animation?.let(motion::start)
            updateAnimations()
            reposition()
        }
    }

    private fun loadImage(config: ImageWatermarkConfig, width: Int, height: Int): Drawable? {
        return try {
            val source = config.source
            val sourceId = when (source) {
                is ImageWatermarkSource.Asset -> "asset:${source.path}"
                is ImageWatermarkSource.Bytes -> {
                    val digest = MessageDigest.getInstance("SHA-256").digest(source.data)
                    "bytes:${Base64.encodeToString(digest, Base64.NO_WRAP)}"
                }
                null -> "url:${config.imageUrl}"
            }
            val key = BitmapKey(sourceId, width, height)
            val resources = parent.context.resources
            bitmapCache.get(key)?.let { return BitmapDrawable(resources, it) }

            val bytes = when (source) {
                is ImageWatermarkSource.Asset -> parent.context.assets.open(source.path).use { it.readBytes() }
                is ImageWatermarkSource.Bytes -> source.data
                null -> downloadImage(config.imageUrl)
            } ?: return null

            val header = if (bytes.size >= 6) String(bytes, 0, 6, Charsets.US_ASCII) else ""
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && (header == "GIF87a" || header == "GIF89a")) {
                return decodeGif(bytes, width, height)
            }

            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            options.inSampleSize = calculateSampleSize(options.outWidth, options.outHeight, width, height)
            options.inJustDecodeBounds = false

            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.let {
                bitmapCache.put(key, it)
                BitmapDrawable(resources, it)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Could not load watermark image", e)
            null
        }
    }

    private fun downloadImage(imageUrl: String): ByteArray? {
        val connection = URL(imageUrl).openConnection() as HttpURLConnection
        return try {
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS

            if (connection.responseCode == HttpURLConnection.HTTP_OK) {
                connection.inputStream.use { it.readBytes() }
            } else {
                Log.w(TAG, "Failed to download watermark image. HTTP response code: ${connection.responseCode}")
                null
            }
        } finally {
            connection.disconnect()
        }
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun decodeGif(bytes: ByteArray, width: Int, height: Int): Drawable =
        ImageDecoder.decodeDrawable(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
            val sampleSize = calculateSampleSize(info.size.width, info.size.height, width, height)
            decoder.setTargetSampleSize(sampleSize)
        }

    private fun calculateSampleSize(imageWidth: Int, imageHeight: Int, targetWidth: Int, targetHeight: Int): Int {
        val preferredWidth = targetWidth.toLong() * 2
        val preferredHeight = targetHeight.toLong() * 2
        var sampleSize = 1
        while (imageWidth / 2 / sampleSize >= preferredWidth && imageHeight / 2 / sampleSize >= preferredHeight) {
            sampleSize *= 2
        }
        return sampleSize
    }

    override fun onControlsVisibilityChanged(visible: Boolean) {
        isControlsVisible = visible
        val cfg = config ?: return
        val frame = container ?: return
        if (cfg.showWhenControlsVisible || imageView?.drawable == null) return

        if (shouldHideForControls) {
            frame.animate()
                .alpha(0f)
                .setDuration(FADE_DURATION_MS)
                .withEndAction {
                    if (shouldHideForControls) frame.visibility = View.INVISIBLE
                }
                .start()
        } else {
            frame.visibility = View.VISIBLE
            frame.animate()
                .alpha(cfg.opacity)
                .setDuration(FADE_DURATION_MS)
                .start()
        }
        updateAnimations()
    }

    override fun onPlayerStateChanged(isPlaying: Boolean, playbackState: Int) {
        super.onPlayerStateChanged(isPlaying, playbackState)
        updateAnimations()
    }

    override fun onViewAttached() {
        updateAnimations()
        super.onViewAttached()
    }

    override fun onViewDetached() {
        motion.setPlaying(false)
        (imageView?.drawable as? Animatable)?.stop()
    }

    private fun updateAnimations() {
        val image = imageView?.drawable ?: return
        val isVisible = parent.isAttachedToWindow && !shouldHideForControls
        motion.setPlaying(isVisible && currentIsPlaying)

        if (image is Animatable) {
            if (isVisible) image.start() else image.stop()
        }
    }

    override fun remove() {
        fetchJob?.cancel()
        fetchJob = null
        motion.cancel()
        container?.animate()?.cancel()
        (imageView?.drawable as? Animatable)?.stop()
        imageView?.setImageDrawable(null)
        imageView = null
        super.remove()
    }

    override fun destroy() {
        scope.cancel()
        super.destroy()
    }

    companion object {
        private const val TAG = "ImageWatermarkCtrl"
        private const val CONNECT_TIMEOUT_MS = 5000
        private const val READ_TIMEOUT_MS = 5000
        private const val FADE_DURATION_MS = 150L
    }
}
