package com.tpstreams.player.download

import android.content.Context
import android.net.Uri
import android.util.Log
import com.tpstreams.player.shield.ShieldedManifestSession
import java.util.concurrent.ConcurrentHashMap

internal data class ManifestShieldDownloadEntry(
    val assetId: String,
    val shieldedManifestUri: Uri,
    val baseUrl: String,
    val mpdXml: String,
    val session: ShieldedManifestSession,
)

/**
 * Tracks active Manifest Shield download sessions in memory and lazily restores them from
 * [ManifestShieldDownloadKeyStore] if the app process restarts before a download completes.
 */
internal object ManifestShieldDownloadRegistry {
    private const val TAG = "ManifestShieldDownloadRegistry"
    private val entries = ConcurrentHashMap<String, ManifestShieldDownloadEntry>()

    fun register(
        assetId: String,
        shieldedManifestUrl: String,
        mpdXml: String,
        session: ShieldedManifestSession,
    ) {
        val previous = entries.put(
            assetId,
            ManifestShieldDownloadEntry(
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
    }

    fun persist(context: Context, assetId: String) {
        val entry = entries[assetId] ?: return
        val seed = entry.session.exportSegmentSeed()
        try {
            ManifestShieldDownloadKeyStore.save(
                context,
                entry.assetId,
                entry.shieldedManifestUri.toString(),
                entry.mpdXml,
                seed,
            )
            if (!entries.containsKey(assetId)) {
                ManifestShieldDownloadKeyStore.delete(context, assetId)
            }
        } finally {
            seed.fill(0)
        }
    }

    fun removeInMemory(assetId: String) {
        entries.remove(assetId)?.session?.close()
    }

    fun restorePersistedSessions(
        context: Context,
        shouldRestore: (assetId: String) -> Boolean = { true },
    ) {
        val appContext = context.applicationContext
        for (restored in ManifestShieldDownloadKeyStore.loadSavedEntries(appContext)) {
            try {
                if (!shouldRestore(restored.assetId)) {
                    ManifestShieldDownloadKeyStore.delete(appContext, restored.assetId)
                    continue
                }
                if (entries.containsKey(restored.assetId)) continue
                val session = ShieldedManifestSession.fromSeed(restored.segmentSeed)
                val entry = ManifestShieldDownloadEntry(
                    assetId = restored.assetId,
                    shieldedManifestUri = Uri.parse(restored.shieldedManifestUrl),
                    baseUrl = extractBaseUrl(restored.shieldedManifestUrl),
                    mpdXml = restored.mpdXml,
                    session = session,
                )
                if (entries.putIfAbsent(restored.assetId, entry) != null) {
                    session.close()
                }
            } catch (e: LinkageError) {
                Log.e(TAG, "Failed to load native library when restoring shield session", e)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to restore shield session for ${restored.assetId}", e)
            } finally {
                restored.segmentSeed.fill(0)
            }
        }
    }

    fun findForUri(uri: Uri): ManifestShieldDownloadEntry? {
        val urlString = uri.toString()
        return entries.values.firstOrNull { entry ->
            uri == entry.shieldedManifestUri ||
                (entry.baseUrl.isNotEmpty() && urlString.startsWith(entry.baseUrl))
        }
    }

    fun remove(context: Context, assetId: String) {
        entries.remove(assetId)?.session?.close()
        ManifestShieldDownloadKeyStore.delete(context, assetId)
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
        if (lastSlash <= 0) return ""
        val basePath = path.substring(0, lastSlash + 1)
        return buildString {
            if (parsed.scheme != null) append(parsed.scheme).append("://")
            if (parsed.rawAuthority != null) append(parsed.rawAuthority)
            append(basePath)
        }
    }
}
