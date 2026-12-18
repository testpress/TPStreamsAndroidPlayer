package com.tpstreams.player.data.network.api

import com.tpstreams.player.data.network.model.AssetInfo
import org.json.JSONObject

abstract class BaseApiService {
    abstract fun assetInfoUrl(orgId: String, assetId: String, accessToken: String): String

    abstract fun drmLicenseUrl(
        orgId: String,
        assetId: String,
        accessToken: String,
        download: Boolean = false,
        licenseDurationSeconds: Long? = null
    ): String

    open fun tokenValidationUrl(orgId: String, assetId: String, accessToken: String): String {
        return assetInfoUrl(orgId, assetId, accessToken)
    }

    open fun manifestKeyUrl(
        orgId: String,
        assetId: String,
        clientPublicKey: String,
        accessToken: String
    ): String {
        throw UnsupportedOperationException("Manifest Shield is not supported by this backend")
    }

    abstract fun parseAsset(json: JSONObject): AssetInfo
}

