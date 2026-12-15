package com.tpstreams.player.download

import android.content.Context
import android.net.Uri
import android.util.Log
import com.tpstreams.player.shield.ShieldedManifestSession
import java.util.concurrent.ConcurrentHashMap

internal data class ShieldDownloadEntry(
    val assetId: String,
    val shieldedManifestUri: Uri,
    val baseUrl: String,
    val mpdXml: String,
    val session: ShieldedManifestSession,
)

/**
 * Tracks active Manifest Shield download sessions in memory and lazily restores them from
 * [ShieldDownloadKeyStore] if the app process restarts before a download completes.
 */
internal object DownloadShieldRegistry {
    private const val TAG = "DownloadShieldRegistry"
    private val entries = ConcurrentHashMap<String, ShieldDownloadEntry>()

    fun register(
        context: Context,
        assetId: String,
        shieldedManifestUrl: String,
        mpdXml: String,
        session: ShieldedManifestSession,
    ) {
        val previous = entries.put(
            assetId,
            ShieldDownloadEntry(
                assetId = assetId,
                shieldedManifestUri = Uri.parse(shieldedManifestUrl),
                baseUrl = extractBaseUrl(shieldedManifestUrl),
                mpdXml = mpdXml,
                session = session,
            )
        )
        if (previous != null && previous.session !== session) {
            previous.session.close()
        }

        val seed = session.exportSegmentSeed()
        try {
            ShieldDownloadKeyStore.save(context, assetId, shieldedManifestUrl, mpdXml, seed)
        } finally {
            seed.fill(0)
        }
    }

    fun findForUri(context: Context, uri: Uri): ShieldDownloadEntry? {
        val urlString = uri.toString()
        entries.values.firstOrNull { entry ->
            uri == entry.shieldedManifestUri ||
                (entry.baseUrl.isNotEmpty() && urlString.startsWith(entry.baseUrl))
        }?.let { return it }

        val restored = ShieldDownloadKeyStore.findByUri(context, uri) ?: return null
        return try {
            val session = ShieldedManifestSession.fromSeed(restored.segmentSeed)
            val entry = ShieldDownloadEntry(
                assetId = restored.assetId,
                shieldedManifestUri = Uri.parse(restored.shieldedManifestUrl),
                baseUrl = extractBaseUrl(restored.shieldedManifestUrl),
                mpdXml = restored.mpdXml,
                session = session,
            )
            val existing = entries.putIfAbsent(restored.assetId, entry)
            if (existing != null) {
                session.close()
                existing
            } else {
                entry
            }
        } catch (e: LinkageError) {
            Log.e(TAG, "Failed to load native library when restoring shield session", e)
            null
        } catch (e: Exception) {
            Log.e(TAG, "Failed to restore shield session for ${restored.assetId}", e)
            null
        } finally {
            restored.segmentSeed.fill(0)
        }
    }

    fun remove(context: Context, assetId: String) {
        entries.remove(assetId)?.session?.close()
        ShieldDownloadKeyStore.delete(context, assetId)
    }

    fun releaseInMemory() {
        entries.values.forEach { it.session.close() }
        entries.clear()
    }

    internal fun extractBaseUrl(manifestUrl: String): String {
        val parsed = try {
            java.net.URI(manifestUrl)
        } catch (_: Exception) {
            return ""
        }
        val path = parsed.rawPath ?: return ""
        val lastSlash = path.lastIndexOf('/')
        if (lastSlash < 0) return ""
        val basePath = path.substring(0, lastSlash + 1)
        return buildString {
            if (parsed.scheme != null) append(parsed.scheme).append("://")
            if (parsed.rawAuthority != null) append(parsed.rawAuthority)
            append(basePath)
        }
    }
}
