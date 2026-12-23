package com.tpstreams.player

import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi

@UnstableApi
internal class TextWatermarkController(parent: TPStreamsPlayerView) : BaseWatermarkController<WatermarkConfig>(parent) {

    private val motion = WatermarkMotion(::reposition)
    private var applyCounter: Int = 0

    override fun getTargetX(): Int = config?.x ?: 0
    override fun getTargetY(): Int = config?.y ?: 0
    override fun getTargetOpacity(): Float = config?.opacity ?: 0.3f

    override fun apply(config: WatermarkConfig?) {
        super.apply(config)
        if (config == null) return

        container?.visibility = View.INVISIBLE

        val applyGeneration = ++applyCounter
        container?.post {
            if (!parent.isAttachedToWindow) return@post
            if (applyGeneration != applyCounter) return@post

            config.animation?.let(motion::start)

            reposition()
            updateVisibilityForState(currentIsPlaying)
        }
    }

    override fun remove() {
        motion.cancel()
        super.remove()
    }

    override fun onPlayerStateChanged(isPlaying: Boolean, playbackState: Int) {
        super.onPlayerStateChanged(isPlaying, playbackState)
        val hasEnded = playbackState == Player.STATE_ENDED
        updateVisibilityForState(isPlaying, hasEnded)
    }

    override fun onViewDetached() {
        super.onViewDetached()
        motion.setPlaying(false)
    }

    override fun onViewAttached() {
        updateVisibilityForState(currentIsPlaying)
        super.onViewAttached()
    }

    override fun createViews(config: WatermarkConfig) {
        val c = FrameLayout(parent.context).apply {
            isClickable = false
            isFocusable = false
        }
        container = c

        val tv = TextView(parent.context).apply {
            text = config.text
            setTextColor(config.color)
            textSize = config.textSize
            isClickable = false
            isFocusable = false
        }

        c.addView(tv)
        c.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        )
        c.alpha = config.opacity
    }

    override fun getAnimationCurrentPosition(): Pair<Float, Float>? =
        motion.position(config?.animation, getTargetY())

    // Watermark is always visible. The animation pauses when not playing.
    private fun updateVisibilityForState(isPlaying: Boolean, hasEnded: Boolean = false) {
        container?.visibility = View.VISIBLE
        motion.setPlaying(isPlaying && !hasEnded)
    }
}
