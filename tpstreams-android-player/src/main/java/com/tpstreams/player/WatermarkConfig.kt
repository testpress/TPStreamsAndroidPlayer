package com.tpstreams.player

import android.graphics.Color

/**
 * Base interface for watermark overlay configurations.
 */
sealed interface BaseWatermarkConfig {
    val x: Int
    val y: Int
    val opacity: Float
}

/**
 * Configuration for displaying a text watermark overlay on the video player.
 *
 * @property text The text to display in the watermark.
 * @property x The horizontal position percentage (0-100). Ignored when [WatermarkAnimationType.RANDOM] is used.
 * @property y The vertical position percentage (0-100). Ignored when [WatermarkAnimationType.RANDOM] is used.
 * @property color The text color (default: [Color.WHITE]).
 * @property textSize The font size in sp (default: 14f).
 * @property opacity The opacity from 0.0 (transparent) to 1.0 (opaque) (default: 0.3f).
 * @property animation Optional animation to apply to the watermark.
 */
data class TextWatermarkConfig @JvmOverloads constructor(
    val text: String,
    override val x: Int = 0,
    override val y: Int = 0,
    val color: Int = Color.WHITE,
    val textSize: Float = 14f,
    override val opacity: Float = 0.3f,
    val animation: WatermarkAnimation? = null,
) : BaseWatermarkConfig {
    init {
        require(text.isNotBlank()) { "text must not be blank" }
        require(x in 0..100) { "x must be 0-100, was $x" }
        require(y in 0..100) { "y must be 0-100, was $y" }
        require(opacity in 0f..1f) { "opacity must be 0.0-1.0, was $opacity" }
    }
}

/**
 * Typealias for backward compatibility with existing code using [WatermarkConfig].
 */
typealias WatermarkConfig = TextWatermarkConfig

/** A local image source for an image watermark. */
sealed interface ImageWatermarkSource {
    /** Path relative to the app's assets directory. */
    data class Asset(val path: String) : ImageWatermarkSource {
        init {
            require(path.isNotBlank()) { "asset path must not be blank" }
        }
    }

    /** Encoded image data. The source keeps a copy of the supplied bytes. */
    class Bytes(bytes: ByteArray) : ImageWatermarkSource {
        internal val data = bytes.copyOf()

        init {
            require(data.isNotEmpty()) { "image bytes must not be empty" }
        }
    }
}

/**
 * Configuration for displaying an image watermark overlay on the video player.
 * GIFs animate on Android 9 and later and display a static frame on older versions.
 *
 * @property imageUrl The HTTPS URL of the image to display (PNG recommended for transparency).
 * Leave empty when using [source].
 * @property width The width in dp (default: 48).
 * @property height The height in dp (default: 48).
 * @property x The horizontal position percentage (0-100, default: 92).
 * @property y The vertical position percentage (0-100, default: 88).
 * @property opacity The opacity from 0.0 (transparent) to 1.0 (opaque) (default: 1.0f).
 * @property showWhenControlsVisible Keeps the watermark visible while the player controls are shown (default: false).
 * @property cornerRadius The radius in dp (default: 0). Clamped to half the displayed image's
 * shorter side. Negative and non-finite values are treated as zero.
 * @property source An app asset or encoded image bytes. Supply either this or [imageUrl].
 * @property animation Optional movement of the watermark during playback.
 */
data class ImageWatermarkConfig @JvmOverloads constructor(
    val imageUrl: String,
    val width: Int = 48,
    val height: Int = 48,
    override val x: Int = 92,
    override val y: Int = 88,
    override val opacity: Float = 1.0f,
    val showWhenControlsVisible: Boolean = false,
    val cornerRadius: Float = 0f,
    val source: ImageWatermarkSource? = null,
    val animation: WatermarkAnimation? = null,
) : BaseWatermarkConfig {
    @JvmOverloads
    constructor(
        source: ImageWatermarkSource,
        width: Int = 48,
        height: Int = 48,
        x: Int = 92,
        y: Int = 88,
        opacity: Float = 1.0f,
        showWhenControlsVisible: Boolean = false,
        cornerRadius: Float = 0f,
        animation: WatermarkAnimation? = null,
    ) : this("", width, height, x, y, opacity, showWhenControlsVisible, cornerRadius, source, animation)

    init {
        require(if (source == null) imageUrl.isNotBlank() else imageUrl.isEmpty()) {
            "Provide either a non-blank imageUrl or a local image source"
        }
        require(width > 0) { "width must be positive, was $width" }
        require(height > 0) { "height must be positive, was $height" }
        require(x in 0..100) { "x must be 0-100, was $x" }
        require(y in 0..100) { "y must be 0-100, was $y" }
        require(opacity in 0f..1f) { "opacity must be 0.0-1.0, was $opacity" }
    }
}

/**
 * Movement configuration for a text or image watermark.
 *
 * @property type The animation type to apply.
 * @property duration The duration of the animation cycle in milliseconds (default: 10,000ms).
 */
data class WatermarkAnimation(
    val type: WatermarkAnimationType,
    val duration: Long = 10_000L,
) {
    companion object {
        internal const val MIN_DURATION_MS = 100L
    }
}

enum class WatermarkAnimationType {
    /**
     * Moves horizontally back and forth at the configured vertical position.
     */
    PING_PONG,

    /**
     * Periodically relocates the watermark to random (X, Y) positions within the active video area.
     * The configured horizontal and vertical positions are ignored.
     */
    RANDOM,
}
