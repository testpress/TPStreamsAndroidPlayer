package com.tpstreams.player.download

import android.content.Context
import android.net.Uri
import android.os.Build
import android.security.KeyPairGeneratorSpec
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Calendar
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.security.auth.x500.X500Principal

/**
 * Temporarily stores Manifest Shield download state (`shieldedManifestUrl`, `mpdXml`,
 * `segmentSeed`) encrypted with Android Keystore so incomplete downloads can resume
 * if the app process is killed or restarted. Entries are deleted once completed or removed.
 */
internal object ShieldDownloadKeyStore {
    private const val TAG = "ShieldDownloadKeyStore"
    private const val PREFS_NAME = "tpstreams_shield_downloads"
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS_AES = "tpstreams_manifest_shield_download_aes"
    private const val KEY_ALIAS_RSA = "tpstreams_manifest_shield_download_rsa"
    private const val PREF_WRAPPED_AES_KEY = "__wrapped_aes_key__"
    private const val GCM_NONCE_BYTES = 12
    private const val GCM_TAG_BITS = 128

    data class RestoredEntry(
        val assetId: String,
        val shieldedManifestUrl: String,
        val mpdXml: String,
        val segmentSeed: ByteArray,
    )

    @Synchronized
    fun save(
        context: Context,
        assetId: String,
        shieldedManifestUrl: String,
        mpdXml: String,
        segmentSeed: ByteArray,
    ) {
        try {
            val payload = JSONObject().apply {
                put("shieldedManifestUrl", shieldedManifestUrl)
                put("mpdXml", mpdXml)
                put("segmentSeed", Base64.encodeToString(segmentSeed, Base64.NO_WRAP))
            }.toString().toByteArray(Charsets.UTF_8)

            val encrypted = encrypt(context.applicationContext, payload)
            payload.fill(0)

            prefs(context).edit()
                .putString(assetId, Base64.encodeToString(encrypted, Base64.NO_WRAP))
                .apply()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to persist shielded download state for $assetId", e)
        }
    }

    @Synchronized
    fun findByUri(context: Context, uri: Uri): RestoredEntry? {
        val urlString = uri.toString()
        val allEntries = prefs(context).all
        for ((assetId, value) in allEntries) {
            if (assetId == PREF_WRAPPED_AES_KEY || value !is String) continue
            val entry = decryptEntry(context.applicationContext, assetId, value) ?: continue
            val baseUrl = DownloadShieldRegistry.extractBaseUrl(entry.shieldedManifestUrl)
            if (uri == Uri.parse(entry.shieldedManifestUrl) ||
                (baseUrl.isNotEmpty() && urlString.startsWith(baseUrl))
            ) {
                return entry
            }
            entry.segmentSeed.fill(0)
        }
        return null
    }

    @Synchronized
    fun delete(context: Context, assetId: String) {
        prefs(context).edit().remove(assetId).apply()
    }

    private fun decryptEntry(context: Context, assetId: String, encoded: String): RestoredEntry? {
        return try {
            val encrypted = Base64.decode(encoded, Base64.NO_WRAP)
            val plaintext = decrypt(context, encrypted)
            val json = JSONObject(String(plaintext, Charsets.UTF_8))
            plaintext.fill(0)

            val shieldedManifestUrl = json.getString("shieldedManifestUrl")
            val mpdXml = json.getString("mpdXml")
            val seed = Base64.decode(json.getString("segmentSeed"), Base64.NO_WRAP)
            RestoredEntry(assetId, shieldedManifestUrl, mpdXml, seed)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to restore shielded download entry for $assetId", e)
            null
        }
    }

    private fun encrypt(context: Context, plaintext: ByteArray): ByteArray {
        val secretKey = getOrCreateAesKey(context)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext)
        return iv + ciphertext
    }

    private fun decrypt(context: Context, encrypted: ByteArray): ByteArray {
        require(encrypted.size > GCM_NONCE_BYTES) { "Encrypted payload too short" }
        val iv = encrypted.copyOfRange(0, GCM_NONCE_BYTES)
        val ciphertext = encrypted.copyOfRange(GCM_NONCE_BYTES, encrypted.size)
        val secretKey = getOrCreateAesKey(context)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(ciphertext)
    }

    private fun getOrCreateAesKey(context: Context): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val existing = keyStore.getKey(KEY_ALIAS_AES, null) as? SecretKey
            if (existing != null) return existing

            val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            keyGenerator.init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS_AES,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            return keyGenerator.generateKey()
        }

        return getOrCreateLegacyWrappedAesKey(context, keyStore)
    }

    @Suppress("DEPRECATION")
    private fun getOrCreateLegacyWrappedAesKey(context: Context, keyStore: KeyStore): SecretKey {
        if (!keyStore.containsAlias(KEY_ALIAS_RSA)) {
            val start = Calendar.getInstance()
            val end = Calendar.getInstance().apply { add(Calendar.YEAR, 25) }
            val spec = KeyPairGeneratorSpec.Builder(context)
                .setAlias(KEY_ALIAS_RSA)
                .setSubject(X500Principal("CN=$KEY_ALIAS_RSA"))
                .setSerialNumber(BigInteger.ONE)
                .setStartDate(start.time)
                .setEndDate(end.time)
                .build()
            KeyPairGenerator.getInstance("RSA", KEYSTORE_PROVIDER).apply {
                initialize(spec)
                generateKeyPair()
            }
        }

        val entry = keyStore.getEntry(KEY_ALIAS_RSA, null) as KeyStore.PrivateKeyEntry
        val sharedPrefs = prefs(context)
        val wrappedBase64 = sharedPrefs.getString(PREF_WRAPPED_AES_KEY, null)
        if (wrappedBase64 != null) {
            val rsaCipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
            rsaCipher.init(Cipher.DECRYPT_MODE, entry.privateKey)
            val rawKey = rsaCipher.doFinal(Base64.decode(wrappedBase64, Base64.NO_WRAP))
            return SecretKeySpec(rawKey, "AES")
        }

        val rawKey = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val rsaCipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        rsaCipher.init(Cipher.ENCRYPT_MODE, entry.certificate.publicKey)
        val wrapped = rsaCipher.doFinal(rawKey)
        sharedPrefs.edit().putString(PREF_WRAPPED_AES_KEY, Base64.encodeToString(wrapped, Base64.NO_WRAP)).apply()
        return SecretKeySpec(rawKey, "AES")
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
