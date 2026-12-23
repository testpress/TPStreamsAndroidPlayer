package com.tpstreams.player

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import kotlin.random.Random

internal class WatermarkMotion(private val reposition: () -> Unit) {
    private var animator: ValueAnimator? = null
    private var randomPosition = 0f to 0f

    fun start(animation: WatermarkAnimation) {
        cancel()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = animation.duration.coerceAtLeast(WatermarkAnimation.MIN_DURATION_MS)
            repeatCount = ValueAnimator.INFINITE
            when (animation.type) {
                WatermarkAnimationType.PING_PONG -> {
                    repeatMode = ValueAnimator.REVERSE
                    addUpdateListener { reposition() }
                }
                WatermarkAnimationType.RANDOM -> {
                    repeatMode = ValueAnimator.RESTART
                    chooseRandomPosition()
                    addListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationRepeat(animation: Animator) {
                            chooseRandomPosition()
                            reposition()
                        }
                    })
                }
            }
        }
        animator?.start()
    }

    fun position(animation: WatermarkAnimation?, y: Int): Pair<Float, Float>? {
        val activeAnimator = animator ?: return null
        if (!activeAnimator.isRunning && !activeAnimator.isPaused) return null

        return when (animation?.type) {
            WatermarkAnimationType.PING_PONG -> {
                val fraction = activeAnimator.animatedValue as? Float ?: return null
                fraction to (y / 100f)
            }
            WatermarkAnimationType.RANDOM -> randomPosition
            null -> null
        }
    }

    fun setPlaying(isPlaying: Boolean) {
        val activeAnimator = animator ?: return
        if (isPlaying && activeAnimator.isPaused) {
            activeAnimator.resume()
        } else if (!isPlaying && activeAnimator.isRunning) {
            activeAnimator.pause()
        }
    }

    fun cancel() {
        animator?.cancel()
        animator = null
    }

    private fun chooseRandomPosition() {
        randomPosition = Random.nextFloat() to Random.nextFloat()
    }
}
