package ru.andreygeben.vsip.sip

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class SipTransport { UDP, TCP, TLS }

data class SipConfig(
    val host: String = "",
    val realm: String = "",
    val port: Int = 5060,
    val username: String = "",
    val password: String = "",
    val transport: SipTransport = SipTransport.UDP,
) {
    val normalizedHost: String get() = host.trim()
    val normalizedUsername: String get() = username.trim()
    val effectiveRealm: String
        get() = realm.trim().ifEmpty { normalizedHost }
    val accountId: String
        get() = "sip:$normalizedUsername@$effectiveRealm"

    val isValid: Boolean
        get() = normalizedHost.isNotEmpty() &&
            normalizedUsername.isNotEmpty() &&
            password.isNotEmpty() &&
            effectiveRealm.isNotEmpty() &&
            port in 1..65535

    override fun toString(): String =
        "SipConfig(host=$normalizedHost, realm=$effectiveRealm, port=$port, " +
            "username=$normalizedUsername, transport=$transport, password=***)"
}

/**
 * Хранит настройки FreePBX SIP. Пароль шифруется ключом AndroidKeyStore
 * (AES-256-GCM); остальные поля не являются секретами.
 */
class SipConfigStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(): SipConfig? {
        if (!prefs.contains(KEY_HOST) || !prefs.contains(KEY_USERNAME)) return null
        val host = prefs.getString(KEY_HOST, "").orEmpty()
        val username = prefs.getString(KEY_USERNAME, "").orEmpty()
        if (host.isBlank() || username.isBlank()) return null
        return SipConfig(
            host = host,
            realm = prefs.getString(KEY_REALM, "").orEmpty(),
            port = prefs.getInt(KEY_PORT, 5060),
            username = username,
            password = decrypt(prefs.getString(KEY_PASSWORD, "").orEmpty()),
            transport = runCatching {
                SipTransport.valueOf(
                    prefs.getString(KEY_TRANSPORT, SipTransport.UDP.name)
                        ?: SipTransport.UDP.name
                )
            }.getOrDefault(SipTransport.UDP),
        )
    }

    fun save(config: SipConfig) {
        prefs.edit()
            .putString(KEY_HOST, config.normalizedHost)
            .putString(KEY_REALM, config.realm.trim())
            .putInt(KEY_PORT, config.port)
            .putString(KEY_USERNAME, config.normalizedUsername)
            .putString(KEY_TRANSPORT, config.transport.name)
            .putString(KEY_PASSWORD, encrypt(config.password))
            .apply()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    private fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val data = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv + data, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): String {
        if (encoded.isEmpty()) return ""
        return try {
            val bytes = Base64.decode(encoded, Base64.NO_WRAP)
            if (bytes.size <= GCM_IV_LENGTH) return ""
            val iv = bytes.copyOfRange(0, GCM_IV_LENGTH)
            val payload = bytes.copyOfRange(GCM_IV_LENGTH, bytes.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                getOrCreateKey(),
                GCMParameterSpec(GCM_TAG_BITS, iv),
            )
            String(cipher.doFinal(payload), Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply {
            load(null)
        }
        val existing = keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
        if (existing != null) return existing.secretKey

        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE,
        )
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private companion object {
        const val PREFS = "vsip_sip_config"
        const val KEY_HOST = "host"
        const val KEY_REALM = "realm"
        const val KEY_PORT = "port"
        const val KEY_USERNAME = "username"
        const val KEY_PASSWORD = "password_enc"
        const val KEY_TRANSPORT = "transport"
        const val KEY_ALIAS = "vsip_sip_password_v1"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_IV_LENGTH = 12
        const val GCM_TAG_BITS = 128
    }
}
