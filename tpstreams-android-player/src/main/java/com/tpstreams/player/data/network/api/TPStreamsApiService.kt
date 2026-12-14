package com.tpstreams.player.data.network.api

import com.tpstreams.player.constants.LiveStreamEndedException
import com.tpstreams.player.constants.LiveStreamNotStartedException
import com.tpstreams.player.data.network.model.AssetInfo
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale

class TPStreamsApiService : BaseApiService() {

    private companion object {
        const val BASE_URL = "https://app.tpstreams.com"
    }

    override fun assetInfoUrl(orgId: String, assetId: String, accessToken: String): String {
        val baseUrl = "$BASE_URL/api/v1/$orgId/assets/$assetId/"
        return if (accessToken.isNotBlank()) "$baseUrl?access_token=$accessToken" else baseUrl
    }

    override fun drmLicenseUrl(
        orgId: String,
        assetId: String,
        accessToken: String,
        download: Boolean,
        licenseDurationSeconds: Long?
    ): String {
        var url = "$BASE_URL/api/v1/$orgId/assets/$assetId/drm_license/?access_token=$accessToken"
        if (download) {
            url += "&download=true"
            if (licenseDurationSeconds != null && licenseDurationSeconds > 0) {
                url += "&license_duration_seconds=$licenseDurationSeconds&rental_duration_seconds=$licenseDurationSeconds"
            }
        }
        return url
    }

    override fun manifestKeyUrl(
        orgId: String,
        assetId: String,
        clientPublicKey: String,
        accessToken: String
    ): String {
        val encodedKey = URLEncoder.encode(clientPublicKey, "UTF-8")
        val baseUrl = "$BASE_URL/api/v1/$orgId/assets/$assetId/manifest_key/?client_public_key=$encodedKey"
        return if (accessToken.isNotBlank()) {
            "$baseUrl&access_token=${URLEncoder.encode(accessToken, "UTF-8")}"
        } else {
            baseUrl
        }
    }

    override fun parseAsset(json: JSONObject): AssetInfo {
        val title = json.optString("title", "Undefined")
        val assetType = json.optString("type", "video")
        val isLiveStream = assetType == "livestream"
        return if (isLiveStream && json.has("live_stream") && !json.isNull("live_stream")) {
            parseLiveStreamAssetInfo(json, title)
        } else {
            parseVideoAssetInfo(json, title)
        }
    }

    private fun parseLiveStreamAssetInfo(json: JSONObject, title: String): AssetInfo {
        val liveStreamObj = json.getJSONObject("live_stream")
        val liveStreamStatus = liveStreamObj.optString("status", "")
        val transcodeRecordedVideo = liveStreamObj.optBoolean("transcodeRecordedVideo", true)

        return when (liveStreamStatus.uppercase(Locale.ROOT)) {
            "NOT STARTED" -> throw LiveStreamNotStartedException("Live stream will begin soon")
            "COMPLETED" -> {
                val recordedInfo = createRecordedAssetInfoIfReady(json, title)
                if (!transcodeRecordedVideo && recordedInfo == null) {
                    createLiveStreamAssetInfo(liveStreamObj, title)
                } else if (recordedInfo != null) {
                    recordedInfo
                } else {
                    createLiveStreamAssetInfo(liveStreamObj, title)
                }
            }

            else -> {
                createLiveStreamAssetInfo(liveStreamObj, title)
            }
        }
    }

    private fun createRecordedAssetInfoIfReady(json: JSONObject, title: String): AssetInfo? {
        if (!json.has("video") || json.isNull("video")) return null

        val videoObj = json.getJSONObject("video")
        if (!videoObj.optString("status").equals("Completed", ignoreCase = true)) return null

        val shieldedManifestUrl = videoObj.optNullableString("shielded_manifest_url")
        val enableDrm = videoObj.optBoolean("enable_drm", false)
        val mediaUrl = getVideoPlaybackUrl(videoObj, enableDrm).ifEmpty { shieldedManifestUrl.orEmpty() }
        if (mediaUrl.isEmpty()) return null

        return createVideoAssetInfo(videoObj, title, mediaUrl, enableDrm, shieldedManifestUrl)
    }

    private fun createLiveStreamAssetInfo(liveStreamObj: JSONObject, title: String): AssetInfo {
        val enableDrm = liveStreamObj.optBoolean("enable_drm", false)
        val mediaUrl = if (enableDrm) {
            liveStreamObj.optString("dash_url")
        } else {
            liveStreamObj.optString("hls_url")
        }
        if (mediaUrl.isEmpty()) {
            throw LiveStreamEndedException("Live stream has ended")
        }
        return AssetInfo(
            mediaUrl = mediaUrl,
            enableDrm = enableDrm,
            thumbnailUrl = "",
            videoObj = null,
            isLiveStream = true,
            durationSeconds = liveStreamObj.optDouble("duration", 0.0),
            title = title
        )
    }

    private fun parseVideoAssetInfo(json: JSONObject, title: String): AssetInfo {
        val videoObj = json.getJSONObject("video")
        val shieldedManifestUrl = videoObj.optNullableString("shielded_manifest_url")
        val enableDrm = videoObj.optBoolean("enable_drm", false)
        val mediaUrl = getVideoPlaybackUrl(videoObj, enableDrm).ifEmpty { shieldedManifestUrl.orEmpty() }
        return createVideoAssetInfo(videoObj, title, mediaUrl, enableDrm, shieldedManifestUrl)
    }

    private fun createVideoAssetInfo(
        videoObj: JSONObject,
        title: String,
        mediaUrl: String,
        enableDrm: Boolean,
        shieldedManifestUrl: String?
    ): AssetInfo {
        val isAes = videoObj.optString("content_protection_type").equals("aes", ignoreCase = true)
        return AssetInfo(
            mediaUrl = mediaUrl,
            enableDrm = enableDrm,
            thumbnailUrl = getThumbnail(videoObj),
            videoObj = videoObj,
            isLiveStream = false,
            durationSeconds = videoObj.optDouble("duration", 0.0),
            title = title,
            isAes = isAes,
            shieldedManifestUrl = shieldedManifestUrl,
            manifestShieldStatus = videoObj.optNullableString("manifest_shield_status")
        )
    }

    private fun getVideoPlaybackUrl(videoObj: JSONObject, enableDrm: Boolean): String {
        val h265OutputUrl = videoObj
            .optJSONObject("output_urls")
            ?.optJSONObject("h265")

        if (h265OutputUrl != null) {
            val h265Url = if (enableDrm) {
                h265OutputUrl.optString("dash_url")
            } else {
                h265OutputUrl.optString("hls_url")
            }
            if (h265Url.isNotEmpty()) return h265Url
        }

        return if (enableDrm) {
            videoObj.optString("dash_url")
        } else {
            videoObj.optString("playback_url")
        }
    }

    private fun JSONObject.optNullableString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).takeIf { it.isNotBlank() }
    }

    private fun getThumbnail(videoObj: JSONObject): String {
        return videoObj.optString("preview_thumbnail_url")
            .ifEmpty { videoObj.optJSONArray("thumbnails")?.optString(0) ?: "" }
    }

    fun analyticsPresignedUrlsUrl(
        orgId: String,
        assetId: String,
        visitorId: String,
        sessionId: String,
        accessToken: String? = null
    ): String {
        val baseUrl = "$BASE_URL/api/v1/$orgId/assets/$assetId/presigned_urls/?visitorId=$visitorId&sessionId=$sessionId"
        return if (!accessToken.isNullOrBlank()) "$baseUrl&access_token=$accessToken" else baseUrl
    }

}
