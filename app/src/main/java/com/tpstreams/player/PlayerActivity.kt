package com.tpstreams.player

import android.graphics.Color
import android.os.Bundle
import android.widget.Toast
import androidx.activity.viewModels
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.util.UnstableApi
import com.tpstreams.player.constants.PlaybackError
import com.tpstreams.player.app.databinding.ActivityPlayerBinding

@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlayerBinding
    private val viewModel: PlayerUIViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val assetId = intent.getStringExtra(MainActivity.EXTRA_ASSET_ID) ?: return
        val accessToken = intent.getStringExtra(MainActivity.EXTRA_ACCESS_TOKEN) ?: return
        val isTestpress = intent.getBooleanExtra(MainActivity.EXTRA_IS_TESTPRESS, false)

        viewModel.initPlayer(assetId, accessToken, isTestpress)
        viewModel.player?.setMaxResolution(1080)
        binding.playerView.setVideoResolution(720)
        viewModel.player?.listener = object : TPStreamsPlayer.Listener {
            override fun onAccessTokenExpired(videoId: String, callback: (String) -> Unit) {}
            override fun onError(error: PlaybackError, message: String) {}

            override fun onSubtitleStateChanged(enabled: Boolean, language: String?) {
                val state = if (enabled) "ON: $language" else "OFF"
                Toast.makeText(this@PlayerActivity, "Subtitles $state and Language: $language", Toast.LENGTH_SHORT).show()
            }
        }

        binding.playerView.player = viewModel.player

        binding.playerView.setWatermarks(
            listOf(
                WatermarkConfig(
                    text = "This is a watermark",
                    x = 0,
                    y = 50,
                    color = Color.YELLOW,
                    textSize = 18f,
                    opacity = 0.5f,
                    animation = WatermarkAnimation(
                        type = WatermarkAnimationType.PING_PONG,
                        duration = 5_000L,
                    ),
                ),
                TextWatermarkConfig(
                    text = "Random Watermark",
                    x = 0,
                    y = 0,
                    textSize = 18f,
                    opacity = 0.8f,
                    animation = WatermarkAnimation(
                        type = WatermarkAnimationType.RANDOM,
                        duration = 3_000L
                    )
                ),
                ImageWatermarkConfig(
                    source = ImageWatermarkSource.Asset("sample-watermark.png"),
                    width = 50,
                    height = 50,
                    y = 80,
                    opacity = 0.9f,
                    showWhenControlsVisible = true,
                    cornerRadius = 8f,
                    animation = WatermarkAnimation(type = WatermarkAnimationType.PING_PONG),
                ),
            )
        )
    }
}
