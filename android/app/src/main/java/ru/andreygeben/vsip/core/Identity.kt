package ru.andreygeben.vsip.core

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Долговременная идентичность устройства.
 *
 * Закрытый ключ в Android-клиенте хранится в AndroidKeyStore и не
 * покидает устройство. Публичный ключ передаётся в invite/offer/answer
 * и используется для проверки подписей и кода безопасности.
 */
interface DeviceIdentity {
    val displayName: String
    val publicKeyEncoded: ByteArray
    val deviceId: String
    fun sign(data: ByteArray): ByteArray
}

internal object CryptoUtil {
    private val secureRandom = SecureRandom()

    fun randomBytes(size: Int): ByteArray {
        val bytes = ByteArray(size)
        secureRandom.nextBytes(bytes)
        return bytes
    }

    fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    fun base64Url(data: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(data)

    fun base64UrlDecode(value: String): ByteArray {
        val padding = (4 - value.length % 4) % 4
        return Base64.getUrlDecoder().decode(value + "=".repeat(padding))
    }

    fun deviceId(publicKeyEncoded: ByteArray): String =
        sha256(publicKeyEncoded).take(8)
            .joinToString("") { "%02X".format(it.toInt() and 0xFF) }

    fun publicKeyFromEncoded(encoded: ByteArray): PublicKey =
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(encoded))

    fun verify(
        publicKeyEncoded: ByteArray,
        data: ByteArray,
        signature: ByteArray,
    ): Boolean = try {
        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(publicKeyFromEncoded(publicKeyEncoded))
        verifier.update(data)
        verifier.verify(signature)
    } catch (_: Exception) {
        false
    }

    fun safetyCode(publicKeyA: ByteArray, publicKeyB: ByteArray): String {
        val parts = listOf(
            base64Url(publicKeyA),
            base64Url(publicKeyB),
        ).sorted()
        val digest = sha256(
            (parts[0] + "|" + parts[1]).toByteArray(Charsets.UTF_8)
        )
        var value = 0L
        for (i in 0 until 4) {
            value = (value shl 8) or (digest[i].toLong() and 0xFF)
        }
        return "%06d".format(value % 1_000_000L)
    }
}

/**
 * Идентичность, привязанная к AndroidKeyStore (EC P-256).
 * Ключ не экспортируется; подпись выполняется через Keystore.
 */
class AndroidDeviceIdentity(context: Context) : DeviceIdentity {
    private val prefs = context.getSharedPreferences(
        "vsip_identity", Context.MODE_PRIVATE
    )
    private val privateKey: PrivateKey

    override val publicKeyEncoded: ByteArray
    override val displayName: String
    override val deviceId: String

    init {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!keyStore.containsAlias(KEY_ALIAS)) {
            generateKey()
        }
        val entry = keyStore.getEntry(KEY_ALIAS, null) as KeyStore.PrivateKeyEntry
        privateKey = entry.privateKey
        publicKeyEncoded = entry.certificate.publicKey.encoded
        deviceId = CryptoUtil.deviceId(publicKeyEncoded)
        displayName = prefs.getString("displayName", null)
            ?.takeIf { it.isNotBlank() }
            ?: Build.MODEL.takeIf { it.isNotBlank() }
            ?: "Android"
        prefs.edit().putString("displayName", displayName).apply()
    }

    private fun generateKey() {
        val generator = KeyPairGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore"
        )
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
        )
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setUserAuthenticationRequired(false)
            .build()
        generator.initialize(spec)
        generator.generateKeyPair()
    }

    override fun sign(data: ByteArray): ByteArray =
        Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(data)
            sign()
        }

    fun rename(newName: String) {
        val clean = newName.trim().take(64)
        if (clean.isNotEmpty()) {
            prefs.edit().putString("displayName", clean).apply()
        }
    }

    private companion object {
        const val KEY_ALIAS = "vsip.identity.v1"
    }
}
