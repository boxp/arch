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

    /**
     * 使っている端末の鍵の名前（TD-01: 登録し直しは別の名前で作り、成功した時だけ替える）。
     * 前の版は鍵を [Registration.ALIAS_A] に置いていたので、記録が無ければそれを使う。
     */
    var keyAlias: String?
        get() = prefs.getString("keyAlias", null) ?: Registration.ALIAS_A.takeIf { Keys.exists(it) }
        set(v) {
            prefs.edit().putString("keyAlias", v).commit()
        }

    var registered: Boolean
        get() = prefs.getBoolean("registered", false) && keyAlias?.let { Keys.exists(it) } == true
        set(v) {
            prefs.edit().putBoolean("registered", v).commit()
        }

    /** 登録した時刻（ms）。 */
    var registeredAt: Long
        get() = prefs.getLong("registeredAt", 0L)
        set(v) = prefs.edit().putLong("registeredAt", v).apply()

    /** 最後の登録の試み（時刻 ms と [Registration.Outcome.code]）。再起動をまたいで残す。 */
    var lastRegister: Pair<Long, String>?
        get() = prefs.getString("lastRegisterCode", null)?.let { prefs.getLong("lastRegisterAt", 0L) to it }
        set(v) {
            val e = prefs.edit()
            if (v == null) e.remove("lastRegisterCode").remove("lastRegisterAt") else e.putLong("lastRegisterAt", v.first).putString("lastRegisterCode", v.second)
            e.commit()
        }

    fun hasSecret() = clientSecret.isNotEmpty()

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

/**
 * 端末の鍵（P-256、Android Keystore の中で作り、取り出せない）。仕様「端末の登録」2。
 * 名前は [Registration.ALIAS_A]・[Registration.ALIAS_B] の 2 つを入れ替えて使う（TD-01）。
 */
object Keys : Registration.KeyOps {
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun exists(alias: String) = store().containsAlias(alias)

    /** 新しく作り直して、公開鍵（SPKI DER の base64url）を返す。 */
    override fun create(alias: String): String {
        delete(alias)
        val g = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        g.initialize(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(java.security.spec.ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build(),
        )
        return Base64.getUrlEncoder().withoutPadding().encodeToString(g.generateKeyPair().public.encoded)
    }

    override fun delete(alias: String) {
        val ks = store()
        if (ks.containsAlias(alias)) ks.deleteEntry(alias)
    }

    fun deleteAll() {
        delete(Registration.ALIAS_A)
        delete(Registration.ALIAS_B)
    }

    /** DER の ECDSA P-256／SHA-256 署名を base64 で返す。 */
    fun sign(alias: String, text: String): String {
        val key = store().getKey(alias, null) as PrivateKey
        val s = Signature.getInstance("SHA256withECDSA")
        s.initSign(key)
        s.update(text.toByteArray())
        return Base64.getEncoder().encodeToString(s.sign())
    }
}
