package com.tpstreams.player.data

import com.tpstreams.player.TPStreamsSDK
import com.tpstreams.player.constants.PlaybackError
import com.tpstreams.player.constants.getErrorMessage
import com.tpstreams.player.constants.toPlaybackError
import com.tpstreams.player.data.network.model.AssetInfo
import com.tpstreams.player.shield.ManifestShieldSession
import com.tpstreams.player.util.ServerDateHeaderInterceptor
import com.tpstreams.player.util.toPlaybackErrorFromHttpStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Repository for fetching and parsing asset metadata from configured backend providers.
 */
object AssetRepository {
    private val client = OkHttpClient.Builder()
        .addInterceptor(ServerDateHeaderInterceptor())
        .build()
    interface AssetCallback {
        fun onSuccess(assetInfo: AssetInfo)
        fun onError(failure: AssetFetchFailure)
    }

    data class AssetFetchFailure(
        val error: PlaybackError,
        val exception: Exception,
        val responseCode: Int?,
        val requestUrl: String,
    ) {
        fun getMessage(playerId: String): String = exception.getErrorMessage(playerId, responseCode)
    }

    private fun fetchAssetInfoInternal(
        orgId: String,
        assetId: String,
        accessToken: String,
        callback: AssetCallback,
    ) {
        TPStreamsSDK.requireOrgId()
        val apiService = TPStreamsSDK.apiService
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val assetApiUrl = apiService.assetInfoUrl(orgId, assetId, accessToken)
                val requestBuilder = Request.Builder().url(assetApiUrl)
                TPStreamsSDK.getAuthHeaders().forEach { (name, value) ->
                    requestBuilder.addHeader(name, value)
                }
                val request = requestBuilder.build()
                val response = client.newCall(request).execute()

                if (!response.isSuccessful) {
                    handleApiError(response.code, assetApiUrl, callback)
                    return@launch
                }

                val body = response.body?.string() ?: run {
                    CoroutineScope(Dispatchers.Main).launch {
                        callback.onError(
                            AssetFetchFailure(
                                error = PlaybackError.UNSPECIFIED,
                                exception = Exception("Empty response from server"),
                                responseCode = null,
                                requestUrl = assetApiUrl,
                            )
                        )
                    }
                    return@launch
                }

                val json = JSONObject(body)
                val assetInfo = apiService.parseAsset(json)

                CoroutineScope(Dispatchers.Main).launch {
                    callback.onSuccess(assetInfo)
                }
            } catch (e: Exception) {
                val url = runCatching { apiService.assetInfoUrl(orgId, assetId, accessToken) }.getOrNull() ?: ""
                handleException(e, url, callback)
            }
        }
    }

    internal sealed class ShieldedManifestResult {
        data class Success(val session: ManifestShieldSession, val mpdXml: String) : ShieldedManifestResult()
        data class Failure(val failure: AssetFetchFailure) : ShieldedManifestResult()
    }

    internal fun fetchShieldedManifest(
        orgId: String,
        assetId: String,
        accessToken: String,
        shieldedManifestUrl: String,
    ): ShieldedManifestResult {
        val session = try {
            ManifestShieldSession.create()
        } catch (e: LinkageError) {
            return ShieldedManifestResult.Failure(
                AssetFetchFailure(PlaybackError.UNSPECIFIED, Exception(e), responseCode = null, requestUrl = "")
            )
        } catch (e: Exception) {
            return ShieldedManifestResult.Failure(
                AssetFetchFailure(e.toPlaybackError(), e, responseCode = null, requestUrl = "")
            )
        }

        val keyUrl = TPStreamsSDK.apiService.manifestKeyUrl(
            orgId,
            assetId,
            session.clientPublicKey,
            accessToken,
        )
        val keyRequest = Request.Builder().url(keyUrl).apply {
            TPStreamsSDK.getAuthHeaders().forEach { (name, value) -> addHeader(name, value) }
        }.build()

        val sealedKeyBytes = fetchBytes(keyRequest, keyUrl) { failure ->
            session.close()
            return ShieldedManifestResult.Failure(failure)
        }

        val manifestRequest = Request.Builder().url(shieldedManifestUrl).build()
        val encryptedManifestBytes = fetchBytes(manifestRequest, shieldedManifestUrl) { failure ->
            session.close()
            return ShieldedManifestResult.Failure(failure)
        }

        return try {
            val mpdXml = session.decryptManifest(sealedKeyBytes, encryptedManifestBytes, assetId)
            ShieldedManifestResult.Success(session, mpdXml)
        } catch (e: Exception) {
            session.close()
            ShieldedManifestResult.Failure(
                AssetFetchFailure(
                    error = e.toPlaybackError(),
                    exception = e,
                    responseCode = null,
                    requestUrl = shieldedManifestUrl,
                )
            )
        }
    }

    private inline fun fetchBytes(
        request: Request,
        url: String,
        onFailure: (AssetFetchFailure) -> Nothing,
    ): ByteArray {
        val failure = try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    AssetFetchFailure(
                        error = response.code.toPlaybackErrorFromHttpStatus(),
                        exception = Exception("Request failed with HTTP status ${response.code}"),
                        responseCode = response.code,
                        requestUrl = url,
                    )
                } else {
                    val bytes = response.body?.bytes()
                    if (bytes != null) return bytes
                    AssetFetchFailure(
                        error = PlaybackError.UNSPECIFIED,
                        exception = Exception("Empty response from server"),
                        responseCode = null,
                        requestUrl = url,
                    )
                }
            }
        } catch (e: Exception) {
            AssetFetchFailure(
                error = e.toPlaybackError(),
                exception = e,
                responseCode = null,
                requestUrl = url,
            )
        }
        onFailure(failure)
    }

    internal fun fetchAssetInfo(
        assetId: String,
        accessToken: String,
        callback: AssetCallback,
    ) {
        fetchAssetInfoInternal(TPStreamsSDK.requireOrgId(), assetId, accessToken, callback)
    }

    private fun handleApiError(code: Int, url: String, callback: AssetCallback) {
        CoroutineScope(Dispatchers.Main).launch {
            callback.onError(
                AssetFetchFailure(
                    error = code.toPlaybackErrorFromHttpStatus(),
                    exception = Exception("Asset fetch API failed with HTTP status $code"),
                    responseCode = code,
                    requestUrl = url,
                )
            )
        }
    }

    private fun handleException(e: Exception, url: String, callback: AssetCallback) {
        CoroutineScope(Dispatchers.Main).launch {
            callback.onError(
                AssetFetchFailure(
                    error = e.toPlaybackError(),
                    exception = e,
                    responseCode = null,
                    requestUrl = url,
                )
            )
        }
    }
}
