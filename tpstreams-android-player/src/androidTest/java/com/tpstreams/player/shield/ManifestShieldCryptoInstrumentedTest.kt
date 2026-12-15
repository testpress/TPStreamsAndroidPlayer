package com.tpstreams.player.shield

import android.net.Uri
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tpstreams.player.data.network.api.TPStreamsApiService
import com.tpstreams.player.download.ShieldDownloadKeyStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@RunWith(AndroidJUnit4::class)
class ManifestShieldCryptoInstrumentedTest {

    @Test
    fun nativeSoEndToEndKeyUnsealManifestDecryptionAndSegmentHmac() {
        val assetId = "asset_12345"
        val segmentSeed = ByteArray(32) { (0xA0 + it).toByte() }
        val expectedMpd = "<MPD><Period><AdaptationSet><Representation/></AdaptationSet></Period></MPD>"

        ShieldedManifestSession.create().use { session ->
            val clientPubB64 = session.clientPublicKey
            assertFalse(clientPubB64.contains("="))
            assertEquals(87, clientPubB64.length)

            val clientPubBytes = Base64.decode(clientPubB64, Base64.URL_SAFE or Base64.NO_WRAP)
            assertEquals(65, clientPubBytes.size)
            assertEquals(0x04.toByte(), clientPubBytes[0])

            // Server generates ephemeral P-256 keypair and seals manifestKey for client
            val serverKeyPair = KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }.generateKeyPair()
            val serverPub = serverKeyPair.public as ECPublicKey

            val clientEcPub = KeyFactory.getInstance("EC").generatePublic(
                ECPublicKeySpec(
                    ECPoint(
                        BigInteger(1, clientPubBytes.copyOfRange(1, 33)),
                        BigInteger(1, clientPubBytes.copyOfRange(33, 65)),
                    ),
                    serverPub.params,
                )
            )

            val ka = KeyAgreement.getInstance("ECDH")
            ka.init(serverKeyPair.private)
            ka.doPhase(clientEcPub, true)
            val sharedSecret = ka.generateSecret()

            val wrappingKey = hkdfSha256(
                ikm = sharedSecret,
                info = "tpstreams-manifest-shield-v1".toByteArray(Charsets.UTF_8),
            )
            val manifestKey = ByteArray(32) { (it * 3).toByte() }
            val keyNonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val keyCipher = Cipher.getInstance("AES/GCM/NoPadding")
            keyCipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(wrappingKey, "AES"), GCMParameterSpec(128, keyNonce))
            val sealedKey = encodeUncompressedPoint(serverPub) + keyNonce + keyCipher.doFinal(manifestKey)

            // Server encrypts manifest.bin
            val payloadJson = JSONObject().apply {
                put("v", 1)
                put("mpd", expectedMpd)
            }.toString().toByteArray(Charsets.UTF_8)
            val plaintext = segmentSeed + payloadJson
            val manifestNonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val manifestCipher = Cipher.getInstance("AES/GCM/NoPadding")
            manifestCipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(manifestKey, "AES"), GCMParameterSpec(128, manifestNonce))
            manifestCipher.updateAAD(assetId.toByteArray(Charsets.UTF_8))
            val encryptedManifest = byteArrayOf(0x01) + manifestNonce + manifestCipher.doFinal(plaintext)

            // Wrong assetId AAD must fail authentication
            try {
                session.decryptManifest(sealedKey, encryptedManifest, "wrong_asset_id")
                fail("Expected ManifestShieldException for mismatched assetId AAD")
            } catch (_: ManifestShieldException) {
                // Expected
            }

            // Correct assetId succeeds and returns MPD XML
            val decryptedMpd = session.decryptManifest(sealedKey, encryptedManifest, assetId)
            assertEquals(expectedMpd, decryptedMpd)

            // Verify native segment filename HMAC matches Java HmacSHA256
            val filename = "video_720p_h264_1.mp4"
            val nativeHash = session.hashSegmentFilename(filename)
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(segmentSeed, "HmacSHA256"))
            val expectedHex = mac.doFinal(filename.toByteArray(Charsets.UTF_8))
                .take(16)
                .joinToString("") { "%02x".format(it) }
            assertEquals("$expectedHex.mp4", nativeHash)
            assertTrue(nativeHash.endsWith(".mp4"))
            assertEquals(36, nativeHash.length)

            val exportedSeed = session.exportSegmentSeed()
            ShieldedManifestSession.fromSeed(exportedSeed).use { restoredSession ->
                assertEquals(nativeHash, restoredSession.hashSegmentFilename(filename))
            }
        }
    }

    @Test
    fun tpStreamsApiParsesShieldedManifestFields() {
        val api = TPStreamsApiService()
        val json = JSONObject().apply {
            put("title", "Protected Video")
            put("type", "video")
            put("video", JSONObject().apply {
                put("enable_drm", true)
                put("dash_url", "https://cdn.example/plain.mpd")
                put("playback_url", "https://cdn.example/plain.m3u8")
                put("manifest_shield_status", "manifest_only")
                put("shielded_manifest_url", "https://cdn.example/transcoded/asset/manifest.bin")
            })
        }

        val info = api.parseAsset(json)
        assertEquals("https://cdn.example/plain.mpd", info.mediaUrl)
        assertEquals("https://cdn.example/transcoded/asset/manifest.bin", info.shieldedManifestUrl)
        assertEquals("manifest_only", info.manifestShieldStatus)
        assertEquals(true, info.enableDrm)

        val dualModeJson = JSONObject().apply {
            put("title", "Dual Mode Video")
            put("type", "video")
            put("video", JSONObject().apply {
                put("enable_drm", true)
                put("dash_url", "https://cdn.example/plain.mpd")
                put("manifest_shield_status", "shielded_with_plain_mpd")
                put("shielded_manifest_url", "https://cdn.example/transcoded/asset/manifest.bin")
            })
        }
        val dualInfo = api.parseAsset(dualModeJson)
        assertEquals("https://cdn.example/transcoded/asset/manifest.bin", dualInfo.shieldedManifestUrl)
        assertEquals("https://cdn.example/plain.mpd", dualInfo.mediaUrl)

        val plainJson = JSONObject().apply {
            put("title", "Plain Video")
            put("type", "video")
            put("video", JSONObject().apply {
                put("enable_drm", true)
                put("dash_url", "https://cdn.example/plain.mpd")
                put("shielded_manifest_url", JSONObject.NULL)
            })
        }
        val plainInfo = api.parseAsset(plainJson)
        assertEquals("https://cdn.example/plain.mpd", plainInfo.mediaUrl)
        assertNull(plainInfo.shieldedManifestUrl)
    }

    @Test
    fun shieldDownloadKeyStoreSavesFindsAndDeletesEncryptedEntry() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val assetId = "test_shield_dl_asset"
        val manifestUrl = "https://cdn.example/transcoded/$assetId/manifest.bin"
        val mpdXml = "<MPD/>"
        val seed = ByteArray(32) { it.toByte() }

        ShieldDownloadKeyStore.delete(context, assetId)
        ShieldDownloadKeyStore.save(context, assetId, manifestUrl, mpdXml, seed)

        val byManifest = ShieldDownloadKeyStore.findByUri(context, Uri.parse(manifestUrl))
        assertEquals(assetId, byManifest?.assetId)
        assertEquals(mpdXml, byManifest?.mpdXml)

        val bySegment = ShieldDownloadKeyStore.findByUri(
            context,
            Uri.parse("https://cdn.example/transcoded/$assetId/720p/seg_1.mp4"),
        )
        assertEquals(assetId, bySegment?.assetId)

        ShieldDownloadKeyStore.delete(context, assetId)
        assertNull(ShieldDownloadKeyStore.findByUri(context, Uri.parse(manifestUrl)))
    }

    private fun hkdfSha256(ikm: ByteArray, info: ByteArray): ByteArray {
        val prk = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
            doFinal(ikm)
        }
        return Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(prk, "HmacSHA256"))
            doFinal(info + byteArrayOf(0x01))
        }
    }

    private fun encodeUncompressedPoint(pub: ECPublicKey): ByteArray {
        fun fixed32(v: BigInteger): ByteArray {
            val raw = v.toByteArray()
            return when {
                raw.size == 32 -> raw
                raw.size > 32 -> raw.copyOfRange(raw.size - 32, raw.size)
                else -> ByteArray(32 - raw.size) + raw
            }
        }
        return byteArrayOf(0x04) + fixed32(pub.w.affineX) + fixed32(pub.w.affineY)
    }
}
