package io.b0xp.kohako.relay

import android.view.ViewGroup
import android.widget.TextView
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.Security
import java.security.cert.Certificate
import java.util.Collections
import java.util.Date
import java.util.Enumeration

/**
 * TD-02: 期待値は仕様 relay-spec.md「中継アプリ」の画面（いまの状態・次にすること）から取る。
 * 入れたばかりの端末で画面が開き、「いまの状態」と「次にすること」が出て、
 * 作り直し（アプリの再起動に当たる）でも落ちないこと。最小（29）と目標（35）の両方で確かめる。
 * JVM 上の Android なので、実機の ART・Keystore・ランチャーの動きはここでは確かめられない。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35])
class MainActivityLaunchTest {
    companion object {
        /** JVM には Android Keystore が無いので、鍵が 1 つも無い端末に当たる空の Keystore を置く。 */
        @BeforeClass
        @JvmStatic
        fun emptyAndroidKeyStore() {
            if (Security.getProvider("AndroidKeyStore") != null) return
            Security.addProvider(
                object : Provider("AndroidKeyStore", 1.0, "test: empty Android Keystore") {
                    init {
                        put("KeyStore.AndroidKeyStore", EmptyKeyStore::class.java.name)
                    }
                },
            )
        }
    }

    private fun texts(activity: MainActivity): String {
        val out = mutableListOf<String>()
        fun walk(v: android.view.View) {
            if (v is TextView) out += v.text.toString()
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(activity.window.decorView)
        return out.joinToString("\n")
    }

    @Test
    fun `入れたばかりで画面が開き、いまの状態と次にすることが出る`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val all = texts(controller.get())
        assertTrue(all, all.contains("いまの状態"))
        assertTrue(all, all.contains("登録: まだ"))
        assertTrue(all, all.contains("次にすること: client id と secret を入れて「設定を保存」"))
        assertTrue(all, all.contains("この端末を登録"))
    }

    @Test
    fun `作り直しても開き直しても落ちず、同じ状態が出る`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        controller.recreate()
        controller.pause().stop().destroy()
        val again = Robolectric.buildActivity(MainActivity::class.java).setup()
        val all = texts(again.get())
        assertTrue(all, all.contains("次にすること: client id と secret を入れて「設定を保存」"))
    }
}

/** 鍵が無い Android Keystore の代わり（読むだけ）。 */
class EmptyKeyStore : KeyStoreSpi() {
    override fun engineGetKey(alias: String?, password: CharArray?): Key? = null
    override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = null
    override fun engineGetCertificate(alias: String?): Certificate? = null
    override fun engineGetCreationDate(alias: String?): Date? = null
    override fun engineSetKeyEntry(alias: String?, key: Key?, password: CharArray?, chain: Array<out Certificate>?) =
        throw UnsupportedOperationException()
    override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<out Certificate>?) =
        throw UnsupportedOperationException()
    override fun engineSetCertificateEntry(alias: String?, cert: Certificate?) = throw UnsupportedOperationException()
    override fun engineDeleteEntry(alias: String?) = Unit
    override fun engineAliases(): Enumeration<String> = Collections.emptyEnumeration()
    override fun engineContainsAlias(alias: String?) = false
    override fun engineSize() = 0
    override fun engineIsKeyEntry(alias: String?) = false
    override fun engineIsCertificateEntry(alias: String?) = false
    override fun engineGetCertificateAlias(cert: Certificate?): String? = null
    override fun engineStore(stream: OutputStream?, password: CharArray?) = Unit
    override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit
}
