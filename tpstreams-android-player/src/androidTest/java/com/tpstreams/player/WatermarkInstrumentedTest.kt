package com.tpstreams.player

import android.graphics.Bitmap
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.drawable.Animatable
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

@UnstableApi
@RunWith(AndroidJUnit4::class)
class WatermarkInstrumentedTest {

    @Test
    fun textAndImageWatermarks_areAppliedTogetherAndCanBeCleared() {
        ActivityScenario.launch(FullscreenTestActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val playerView = TPStreamsPlayerView(activity)
                activity.setContentView(playerView)

                val contentFrame = playerView.findViewById<android.view.ViewGroup>(
                    androidx.media3.ui.R.id.exo_content_frame
                )
                val baseChildCount = contentFrame.childCount

                playerView.setWatermarks(
                    listOf(
                        TextWatermarkConfig("user-123", x = 20, y = 30),
                        ImageWatermarkConfig("https://example.com/watermark.png"),
                    )
                )

                assertEquals("Text and image watermarks should each add one overlay", baseChildCount + 2, contentFrame.childCount)
                assertTrue("Text watermark should be present in the content frame", findText(contentFrame, "user-123"))

                playerView.clearWatermarks()
                assertEquals("Clearing watermarks should remove every overlay", baseChildCount, contentFrame.childCount)
            }
        }
    }

    @Test
    fun imageBitmapIsReusedAcrossCallsAndDisplayOptionsApplyWithControlsShown() {
        val bitmap = Bitmap.createBitmap(8, 4, Bitmap.Config.ARGB_8888)
        val bytes = ByteArrayOutputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            it.toByteArray()
        }
        bitmap.recycle()

        ActivityScenario.launch(FullscreenTestActivity::class.java).use { scenario ->
            lateinit var playerView: TPStreamsPlayerView
            scenario.onActivity { activity ->
                playerView = TPStreamsPlayerView(activity)
                activity.setContentView(playerView)
                playerView.controllerShowTimeoutMs = 0
                playerView.showController()
                playerView.setWatermarks(listOf(ImageWatermarkConfig(ImageWatermarkSource.Bytes(bytes))))
            }

            val first = awaitImage(scenario, playerView) { frame, image ->
                (image.drawable as? BitmapDrawable)?.bitmap?.takeIf { frame.visibility == View.INVISIBLE }
            }

            scenario.onActivity {
                playerView.setWatermarks(
                    listOf(
                        ImageWatermarkConfig(
                            source = ImageWatermarkSource.Bytes(bytes),
                            showWhenControlsVisible = true,
                            cornerRadius = 500f,
                        )
                    )
                )
            }

            val second = awaitImage(scenario, playerView) { frame, image ->
                (image.drawable as? BitmapDrawable)?.bitmap?.takeIf {
                    if (frame.visibility != View.VISIBLE) return@takeIf false
                    assertTrue(image.clipToOutline)
                    assertEquals(ImageView.ScaleType.FIT_CENTER, image.scaleType)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        val width = frame.layoutParams.width
                        val height = frame.layoutParams.height
                        frame.measure(
                            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
                        )
                        frame.layout(0, 0, width, height)
                        val outline = Outline()
                        image.outlineProvider.getOutline(image, outline)
                        val bounds = Rect()
                        assertTrue(outline.getRect(bounds))
                        assertTrue(bounds.height() < bounds.width())
                        assertEquals(bounds.height() / 2f, outline.radius, 0f)
                    }
                    true
                }
            }
            assertSame(first, second)
        }
    }

    @Test
    fun bundledGifStartsAnimatingWhenVisibleOnSupportedAndroidVersions() {
        ActivityScenario.launch(FullscreenTestActivity::class.java).use { scenario ->
            lateinit var playerView: TPStreamsPlayerView
            scenario.onActivity { activity ->
                playerView = TPStreamsPlayerView(activity)
                activity.setContentView(playerView)
                playerView.setWatermarks(
                    listOf(
                        ImageWatermarkConfig(
                            source = ImageWatermarkSource.Asset("watermark.gif"),
                            showWhenControlsVisible = true,
                        )
                    )
                )
            }

            awaitImage(scenario, playerView) { frame, image ->
                image.drawable?.takeIf {
                    frame.visibility == View.VISIBLE && if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        it is Animatable && it.isRunning
                    } else {
                        it is BitmapDrawable
                    }
                }
            }
        }
    }

    private fun <T : Any> awaitImage(
        scenario: ActivityScenario<FullscreenTestActivity>,
        playerView: TPStreamsPlayerView,
        read: (ViewGroup, ImageView) -> T?,
    ): T {
        val deadline = SystemClock.uptimeMillis() + 5_000L
        while (SystemClock.uptimeMillis() < deadline) {
            var result: T? = null
            scenario.onActivity {
                val contentFrame = playerView.findViewById<ViewGroup>(androidx.media3.ui.R.id.exo_content_frame)
                val frame = contentFrame.getChildAt(contentFrame.childCount - 1) as ViewGroup
                val image = frame.getChildAt(0) as ImageView
                result = read(frame, image)
            }
            result?.let { return it }
            SystemClock.sleep(25)
        }
        throw AssertionError("The image watermark did not load with the expected display options")
    }

    private fun findText(view: android.view.View, text: CharSequence): Boolean {
        if (view is TextView && view.text == text) return true
        if (view !is android.view.ViewGroup) return false
        return (0 until view.childCount).any { findText(view.getChildAt(it), text) }
    }

    @Test
    fun invalidWatermarkConfiguration_isRejectedOnDevice() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            TextWatermarkConfig(text = "", opacity = 0.5f)
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            ImageWatermarkConfig(imageUrl = "", width = 10, height = 10)
        }
    }
}
