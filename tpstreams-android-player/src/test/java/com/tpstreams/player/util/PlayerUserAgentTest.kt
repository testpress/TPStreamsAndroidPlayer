package com.tpstreams.player.util

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import okhttp3.OkHttp
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

@OptIn(UnstableApi::class)
class PlayerUserAgentTest {

    @Test
    fun `identifies the player and carries the mobile app token`() {
        val packageManager = mock(PackageManager::class.java)
        `when`(packageManager.getPackageInfo("com.example.app", 0))
            .thenReturn(PackageInfo().apply { versionName = "4.0.3" })
        val context = mock(Context::class.java)
        `when`(context.packageName).thenReturn("com.example.app")
        `when`(context.packageManager).thenReturn(packageManager)

        val userAgent = PlayerUserAgent.get(context)

        assertTrue(userAgent, userAgent.startsWith("TPStreams Player/4.0.3 "))
        assertTrue(userAgent, userAgent.endsWith(" okhttp/${OkHttp.VERSION}"))
    }
}
