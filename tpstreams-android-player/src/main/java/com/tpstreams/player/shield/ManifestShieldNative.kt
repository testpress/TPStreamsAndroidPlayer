package com.tpstreams.player.shield

import org.json.JSONObject
import java.io.Closeable
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

internal class ManifestShieldException(message: String, cause: Throwable? = null) :
    Exception(message, cause)

internal object ManifestShieldNative {
    init {
        System.loadLibrary("manifest_shield")
    }

    external fun nativeCreateSession(): Long
    external fun nativeGetClientPublicKey(handle: Long): String
    external fun nativeDecryptManifest(
        handle: Long,
        sealedKey: ByteArray,
        encryptedManifest: ByteArray,
        assetId: String,
    ): String

    external fun nativeHashSegmentFilename(handle: Long, filename: String): String
    external fun nativeExportSegmentSeed(handle: Long): ByteArray
    external fun nativeCreateSessionWithSeed(seed: ByteArray): Long
    external fun nativeDestroySession(handle: Long)
}

/**
 * Owns an opaque native Manifest Shield session inside `libmanifest_shield.so`.
 * Private keys and the per-asset segment seed remain in native memory only.
 * A read-write lock guarantees [close] never destroys the native handle while another
 * thread is executing a native call.
 */
internal class ShieldedManifestSession private constructor(
    private val handle: Long,
) : Closeable {

    private val lock = ReentrantReadWriteLock()
    private var closed = false

    val clientPublicKey: String by lazy {
        lock.read {
            checkNotClosed()
            ManifestShieldNative.nativeGetClientPublicKey(handle)
        }
    }

    fun decryptManifest(
        sealedKey: ByteArray,
        encryptedManifest: ByteArray,
        assetId: String,
    ): String = lock.read {
        checkNotClosed()
        val payloadJson = ManifestShieldNative.nativeDecryptManifest(
            handle,
            sealedKey,
            encryptedManifest,
            assetId,
        )
        val json = try {
            JSONObject(payloadJson)
        } catch (e: Exception) {
            throw ManifestShieldException("Invalid manifest JSON payload", e)
        }
        if (json.optInt("v", -1) != 1) {
            throw ManifestShieldException("Unsupported payload version: ${json.optInt("v", -1)}")
        }
        val mpd = json.optString("mpd")
        if (mpd.isBlank()) {
            throw ManifestShieldException("Manifest JSON is missing 'mpd'")
        }
        mpd
    }

    fun hashSegmentFilename(originalFilename: String): String = lock.read {
        checkNotClosed()
        ManifestShieldNative.nativeHashSegmentFilename(handle, originalFilename)
    }

    fun exportSegmentSeed(): ByteArray = lock.read {
        checkNotClosed()
        ManifestShieldNative.nativeExportSegmentSeed(handle)
    }

    override fun close() {
        lock.write {
            if (!closed) {
                closed = true
                ManifestShieldNative.nativeDestroySession(handle)
            }
        }
    }

    protected fun finalize() {
        close()
    }

    private fun checkNotClosed() {
        if (closed) {
            throw ManifestShieldException("ShieldedManifestSession has been closed")
        }
    }

    companion object {
        fun create(): ShieldedManifestSession {
            val handle = ManifestShieldNative.nativeCreateSession()
            if (handle == 0L) {
                throw ManifestShieldException("Failed to create native shield session")
            }
            return ShieldedManifestSession(handle)
        }

        fun fromSeed(seed: ByteArray): ShieldedManifestSession {
            val handle = ManifestShieldNative.nativeCreateSessionWithSeed(seed)
            if (handle == 0L) {
                throw ManifestShieldException("Failed to restore native shield session from seed")
            }
            return ShieldedManifestSession(handle)
        }
    }
}
