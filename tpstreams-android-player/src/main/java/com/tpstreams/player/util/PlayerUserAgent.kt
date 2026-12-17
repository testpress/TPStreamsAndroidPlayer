package com.tpstreams.player.util

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import okhttp3.OkHttp

/**
 * User agent for Media3 requests: media, DRM licenses and encryption keys.
 *
 * Testpress identifies the mobile app by the `okhttp/<version>` product token and applies
 * course device restrictions to license requests. Without the token, licenses for courses
 * that don't allow web access are rejected with HTTP 403, even though the asset request,
 * which is sent by OkHttp, is accepted.
 */
@UnstableApi
internal object PlayerUserAgent {
    private const val APPLICATION_NAME = "TPStreams Player"

    fun get(context: Context): String =
        "${Util.getUserAgent(context, APPLICATION_NAME)} okhttp/${OkHttp.VERSION}"
}
