package io.b0xp.kohako.relay

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 端末に残す設定。端末の停止は再起動をまたいで残す（仕様「中継アプリ」2）。
 * Access の client secret は Android Keystore の AES 鍵で包んでから保存する。
 */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("relay", Context.MODE_PRIVATE)

    var baseUrl: String
        get() = prefs.getString("baseUrl", DEFAULT_BASE_URL) ?: DEFAULT_BASE_URL
        set(v) = prefs.edit().putString("baseUrl", v.trim().trimEnd('/')).apply()

    var clientId: String
        get() = prefs.getString("clientId", "") ?: ""
        set(v) = prefs.edit().putString("clientId", v.trim()).apply()

    var clientSecret: String
        get() = prefs.getString("clientSecret", null)?.let { runCatching { unwrap(it) }.getOrNull() } ?: ""
        set(v) = prefs.edit().putString("clientSecret", wrap(v.trim())).apply()

    /** 端末の停止。commit で書き切ってから受け取りをやめる。 */
    var stopped: Boolean
        get() = prefs.getBoolean("stopped", false)
        set(v) {
            prefs.edit().putBoolean("stopped", v).commit()
        }

    var registered: Boolean
        get() = prefs.getBoolean("registered", false) && Keys.exists()
        set(v) = prefs.edit().putBoolean("registered", v).apply()

    fun ready() = baseUrl.startsWith("https://") && clientId.isNotEmpty() && clientSecret.isNotEmpty()

    private fun wrap(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, secretKey())
        val enc = Base64.getEncoder()
        return enc.encodeToString(c.iv) + ":" + enc.encodeToString(c.doFinal(plain.toByteArray()))
    }

    private fun unwrap(stored: String): String {
        val (iv, data) = stored.split(":", limit = 2).map { Base64.getDecoder().decode(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
        return String(c.doFinal(data))
    }

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(SECRET_ALIAS, null) as? SecretKey)?.let { return it }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(
            KeyGenParameterSpec.Builder(SECRET_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return g.generateKey()
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://kohako-studio.b0xp.io"
        private const val SECRET_ALIAS = "kohako-relay-secret"
    }
}

/** 端末の鍵（P-256、Android Keystore の中で作り、取り出せない）。仕様「端末の登録」2。 */
object Keys {
    private const val ALIAS = "kohako-relay-device"

    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun exists() = store().containsAlias(ALIAS)

    /** 新しく作り直して、公開鍵（SPKI DER の base64url）を返す。 */
    fun create(): String {
        delete()
        val g = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        g.initialize(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(java.security.spec.ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build(),
        )
        return Base64.getUrlEncoder().withoutPadding().encodeToString(g.generateKeyPair().public.encoded)
    }

    fun delete() {
        val ks = store()
        if (ks.containsAlias(ALIAS)) ks.deleteEntry(ALIAS)
    }

    /** DER の ECDSA P-256／SHA-256 署名を base64 で返す。 */
    fun sign(text: String): String {
        val key = store().getKey(ALIAS, null) as PrivateKey
        val s = Signature.getInstance("SHA256withECDSA")
        s.initSign(key)
        s.update(text.toByteArray())
        return Base64.getEncoder().encodeToString(s.sign())
    }
}
