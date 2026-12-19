package io.b0xp.kohako.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

/**
 * BOXP-1304 TD-01。期待値は仕様 Projects/kohako-android-relay/relay-spec.md「登録の結果と見え方」の
 * 中継アプリの表 A1〜A17 と「次にすること」「前の登録を消さない」から取る。実装からは写さない。
 */
class RegistrationTest {
    private fun msg(o: Registration.Outcome) = Registration.message(o.code)

    @Test
    fun `A1〜A4 入力が足りなければ送らずに理由を出す`() {
        val url = "https://kohako-studio.b0xp.io"
        assertEquals("家の URL は https:// で始めてください", msg(Registration.checkInput("http://x", "id.access", true, "ABCD2345")!!))
        assertEquals("端末用の Access client id を入れてください", msg(Registration.checkInput(url, "", true, "ABCD2345")!!))
        assertEquals("端末用の Access client secret を入れてください", msg(Registration.checkInput(url, "id.access", false, "ABCD2345")!!))
        for (bad in listOf("", "ABCD234", "ABCD23456", "ABCD234!")) {
            assertEquals("合い言葉は家の画面に出た英数字 8 文字です", msg(Registration.checkInput(url, "id.access", true, bad)!!))
        }
        assertNull(Registration.checkInput(url, "id.access", true, " abcd-2345 "))
        assertEquals("ABCD2345", Registration.normalizeCode(" abcd-2345 "))
    }

    @Test
    fun `A5〜A13 家・Access の応答を分ける`() {
        val ok = Registration.fromResponse(200, "{\"status\":\"ok\"}")
        assertTrue(ok.ok)
        assertEquals("登録しました。「開始」で中継を始めます", msg(ok))
        val access = "Cloudflare Access で断られました。client id と secret を確かめてください"
        assertEquals(access, msg(Registration.fromResponse(401, "<!DOCTYPE html><title>Error ・ Cloudflare Access</title>")))
        assertEquals(access, msg(Registration.fromResponse(403, "")))
        assertEquals(access, msg(Registration.fromResponse(302, "")))
        assertEquals(
            "家に有効な合い言葉がありません。家の画面で「スマホを登録」を押し直してください",
            msg(Registration.fromResponse(401, "{\"error\":\"pairing_none\"}")),
        )
        assertEquals(
            "合い言葉の期限（5 分）が切れました。家の画面で出し直してください",
            msg(Registration.fromResponse(401, "{\"error\":\"pairing_expired\"}")),
        )
        assertEquals(
            "合い言葉が違います。家の画面の 8 文字を確かめてください",
            msg(Registration.fromResponse(401, "{\"error\":\"pairing_mismatch\"}")),
        )
        assertEquals(
            "家が端末の資格か鍵を認めませんでした。端末の時計（自動設定）と client id を確かめて登録し直してください",
            msg(Registration.fromResponse(401, "{\"error\":\"unauthenticated\"}")),
        )
        assertEquals("家で中継がまだ有効になっていません", msg(Registration.fromResponse(404, "{\"error\":\"not_found\"}")))
        assertEquals("家の応答が想定外です（HTTP 502）。少し待ってもう一度", msg(Registration.fromResponse(502, "bad gateway")))
        assertEquals("家の応答が想定外です（HTTP 400）。少し待ってもう一度", msg(Registration.fromResponse(400, "{\"error\":\"invalid\"}")))
        for (s in listOf(302, 401, 403, 404, 502)) assertFalse(Registration.fromResponse(s, "").ok)
    }

    @Test
    fun `A14〜A17 通信の失敗を分ける`() {
        assertEquals("家の名前が引けません。回線と家の URL を確かめてください", msg(Registration.fromError(UnknownHostException("x"))))
        assertEquals("家から返事がありません（時間切れ）。回線を確かめてもう一度", msg(Registration.fromError(SocketTimeoutException())))
        assertEquals("安全な接続ができませんでした。家の URL を確かめてください", msg(Registration.fromError(SSLHandshakeException("x"))))
        assertEquals("家につながりません（IOException）。回線を確かめてもう一度", msg(Registration.fromError(IOException())))
    }

    @Test
    fun `次にすること`() {
        assertEquals("client id と secret を入れて「設定を保存」", Registration.nextStep(ready = false, registered = false, stopped = false, running = false))
        assertEquals(
            "家の画面で「スマホを登録」→出た 8 文字を入れて「この端末を登録」",
            Registration.nextStep(ready = true, registered = false, stopped = false, running = false),
        )
        assertEquals("「止めるのをやめて開始」", Registration.nextStep(ready = true, registered = true, stopped = true, running = false))
        assertEquals("「開始」", Registration.nextStep(ready = true, registered = true, stopped = false, running = false))
        assertEquals("家の画面から使えます", Registration.nextStep(ready = true, registered = true, stopped = false, running = true))
    }

    /** 鍵の入れ替えを記録する偽物。 */
    private class FakeKeys : Registration.KeyOps {
        val live = mutableSetOf<String>()
        override fun create(alias: String): String {
            live += alias
            return "pub-$alias"
        }
        override fun delete(alias: String) {
            live -= alias
        }
    }

    @Test
    fun `失敗しても前の登録の鍵は残し、成功した時だけ新しい鍵に替えて前の鍵を消す`() {
        val keys = FakeKeys()
        keys.live += "a"
        val sent = mutableListOf<String>()
        val failed = Registration.attempt("a", keys) { pub ->
            sent += pub
            Registration.fromResponse(401, "{\"error\":\"pairing_expired\"}")
        }
        assertEquals("a", failed.active)
        assertEquals(setOf("a"), keys.live)
        assertEquals(1, sent.size)
        assertFalse(sent[0] == "pub-a")

        val crashed = Registration.attempt("a", keys) { throw IOException() }
        assertEquals("a", crashed.active)
        assertEquals(setOf("a"), keys.live)
        assertEquals("家につながりません（IOException）。回線を確かめてもう一度", msg(crashed.outcome))

        val done = Registration.attempt("a", keys) { Registration.fromResponse(200, "{}") }
        assertTrue(done.outcome.ok)
        assertFalse(done.active == "a")
        assertEquals(setOf(done.active!!), keys.live)

        // 初めての登録（前の鍵なし）も同じ。
        val k2 = FakeKeys()
        val first = Registration.attempt(null, k2) { Registration.fromResponse(200, "{}") }
        assertEquals(setOf(first.active!!), k2.live)
        val firstFail = Registration.attempt(null, FakeKeys().also { }) { Registration.fromResponse(403, "") }
        assertNull(firstFail.active)
    }

    @Test
    fun `最後の試みの結果は保存した code から同じ文に戻せる`() {
        val o = Registration.fromError(IOException())
        assertEquals(msg(o), Registration.message(o.code))
        assertEquals("登録しました。「開始」で中継を始めます", Registration.message("ok"))
    }
}
