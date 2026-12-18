package com.tpstreams.player.shield

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException
import java.net.URI

/**
 * Per-playback [DataSource.Factory] for Manifest Shield.
 *
 * Serves the decrypted DASH MPD XML in-memory when [shieldedManifestUrl] is requested, and
 * rewrites `.mp4` segment filenames via [session] while preserving the rendition directory
 * and query parameters.
 */
@UnstableApi
internal class ManifestShieldDashDataSourceFactory(
    private val upstreamFactory: DataSource.Factory,
    private val shieldedManifestUrl: String,
    mpdXml: String,
    private val session: ShieldedManifestSession,
) : DataSource.Factory {

    private val mpdBytes = mpdXml.toByteArray(Charsets.UTF_8)
    private val shieldedManifestUri = Uri.parse(shieldedManifestUrl)

    override fun createDataSource(): DataSource {
        return ManifestShieldDashDataSource(
            upstream = upstreamFactory.createDataSource(),
            shieldedManifestUri = shieldedManifestUri,
            mpdBytes = mpdBytes,
            session = session,
        )
    }

    internal companion object {
        fun rewriteSegmentUrl(
            url: String,
            hashFilename: (String) -> String,
        ): String {
            val parsed = try {
                URI(url)
            } catch (_: Exception) {
                return url
            }
            val rawPath = parsed.rawPath ?: return url
            val lastSlash = rawPath.lastIndexOf('/')
            val filename = if (lastSlash >= 0) rawPath.substring(lastSlash + 1) else rawPath
            if (!filename.endsWith(".mp4", ignoreCase = true)) {
                return url
            }

            val secretFilename = hashFilename(filename)
            val directory = if (lastSlash >= 0) rawPath.substring(0, lastSlash + 1) else ""
            val newRawPath = directory + secretFilename

            return buildString {
                if (parsed.scheme != null) {
                    append(parsed.scheme).append("://")
                }
                if (parsed.rawAuthority != null) {
                    append(parsed.rawAuthority)
                }
                append(newRawPath)
                if (parsed.rawQuery != null) {
                    append('?').append(parsed.rawQuery)
                }
                if (parsed.rawFragment != null) {
                    append('#').append(parsed.rawFragment)
                }
            }
        }
    }
}

@UnstableApi
private class ManifestShieldDashDataSource(
    private val upstream: DataSource,
    private val shieldedManifestUri: Uri,
    private val mpdBytes: ByteArray,
    private val session: ShieldedManifestSession,
) : DataSource {

    private val manifestDataSource = ByteArrayDataSource(mpdBytes)
    private var activeDataSource: DataSource? = null

    override fun addTransferListener(transferListener: TransferListener) {
        manifestDataSource.addTransferListener(transferListener)
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        if (dataSpec.uri == shieldedManifestUri) {
            activeDataSource = manifestDataSource
            return manifestDataSource.open(dataSpec)
        }

        val originalUrl = dataSpec.uri.toString()
        val rewrittenUrl = try {
            ManifestShieldDashDataSourceFactory.rewriteSegmentUrl(originalUrl) { filename ->
                session.hashSegmentFilename(filename)
            }
        } catch (e: ManifestShieldException) {
            throw IOException("Failed to hash Manifest Shield segment filename", e)
        }
        val resolvedSpec = if (rewrittenUrl != originalUrl) {
            dataSpec.buildUpon().setUri(Uri.parse(rewrittenUrl)).build()
        } else {
            dataSpec
        }

        activeDataSource = upstream
        return upstream.open(resolvedSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val current = activeDataSource ?: return -1
        return current.read(buffer, offset, length)
    }

    override fun getUri(): Uri? = activeDataSource?.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        activeDataSource?.responseHeaders ?: emptyMap()

    override fun close() {
        try {
            activeDataSource?.close()
        } finally {
            activeDataSource = null
        }
    }
}
