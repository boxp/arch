package io.b0xp.kohako.relay

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 期待値は仕様 Projects/kohako-android-relay/relay-spec.md（「端末に渡すもの・返ってくるもの」「中継アプリ」
 * 「HTTP の口」）から取る。実装からは写さない。
 */
class RelayCoreTest {
    private fun delivery(verb: String, args: String) =
        JSONObject("""{"id":"req-0000-0001","verb":"$verb","args":$args,"expiresAt":"2026-12-18T00:00:30.000Z"}""")

    @Test
    fun `仕様の動詞と引数だけを受け付ける`() {
        assertEquals(Command.Status, RelayCore.parse(delivery("status", "{}")))
        for ((a, key) in listOf("play" to 126, "pause" to 127, "next" to 87, "previous" to 88)) {
            val c = RelayCore.parse(delivery("media", """{"action":"$a"}"""))
            assertEquals(Command.Media(a, key), c)
        }
        assertEquals(Command.Search("夜に駆ける"), RelayCore.parse(delivery("search", """{"query":"夜に駆ける"}""")))
    }

    @Test
    fun `一覧にない動詞・引数は unsupported（任意の URL やパッケージ名を受け付けない）`() {
        val bad = listOf(
            "open" to """{"url":"https://example.com"}""",
            "media" to """{"action":"stop"}""",
            "media" to """{"action":"play","package":"com.google.android.apps.youtube.music"}""",
            "status" to """{"extra":1}""",
            "search" to """{"query":""}""",
            "search" to """{"query":"${"あ".repeat(101)}"}""",
            "search" to """{"query":"a\nb"}""",
            "search" to """{"query":"a\u0007b"}""",
            "search" to """{"query":"x","url":"https://evil"}""",
        )
        for ((v, a) in bad) {
            assertNull("$v $a", RelayCore.parse(delivery(v, a)))
            assertEquals(Decision.Refuse("unsupported"), RelayCore.decide(false, delivery(v, a)))
        }
        assertEquals(Command.Search("あ".repeat(100)), RelayCore.parse(delivery("search", """{"query":"${"あ".repeat(100)}"}""")))
    }

    @Test
    fun `端末で止めている間に受け取った依頼は device_stopped で断る（一覧にないものも含め実行しない）`() {
        assertEquals(Decision.Refuse("device_stopped"), RelayCore.decide(true, delivery("media", """{"action":"play"}""")))
        assertEquals(Decision.Refuse("device_stopped"), RelayCore.decide(true, delivery("status", "{}")))
        assertEquals(Decision.Execute(Command.Status), RelayCore.decide(false, delivery("status", "{}")))
    }

    @Test
    fun `署名の対象は 方法・パス・時刻・番号・本文の SHA-256(hex) を改行でつないだもの`() {
        val text = RelayCore.signedText("POST", "/kohako/api/v1/phone-relay/device/claim", 1766016000000, "abcdefghijklmnop", "{}".toByteArray())
        // sha256("{}") = 44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a
        assertEquals(
            "POST\n/kohako/api/v1/phone-relay/device/claim\n1766016000000\nabcdefghijklmnop\n44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a",
            text,
        )
    }

    @Test
    fun `1 回限りの番号は家が受け付ける形（英数字と - _ で 16〜64 文字）で毎回違う`() {
        val a = RelayCore.nonce()
        val b = RelayCore.nonce()
        assertTrue(a, Regex("^[A-Za-z0-9_-]{16,64}$").matches(a))
        assertTrue(a != b)
    }

    @Test
    fun `曲名検索は YouTube Music の検索結果の URL だけを作る`() {
        assertEquals("https://music.youtube.com/search?q=%E5%A4%9C%E3%81%AB%E9%A7%86%E3%81%91%E3%82%8B", RelayCore.searchUrl("夜に駆ける"))
        assertEquals("https://music.youtube.com/search?q=a%20b%26c%3Dd%2F", RelayCore.searchUrl("a b&c=d/"))
    }

    // AGP 8.13 から単体テストのコンパイルで android.jar の JSONObject（similar なし）が先に見えるので、値を Kotlin の Map に直して比べる。
    private fun plain(x: Any?): Any? = when (x) {
        is JSONObject -> x.keys().asSequence().associateWith { plain(x.get(it)) }
        else -> x
    }

    private fun same(expected: String, actual: String) =
        assertEquals(actual, plain(JSONObject(expected)), plain(JSONObject(actual)))

    @Test
    fun `結果の本文は家が受け取る形だけ`() {
        same("""{"outcome":"refused","reason":"device_stopped"}""", RelayCore.refusedBody("device_stopped"))
        same("""{"outcome":"done","result":{"sent":true,"musicActive":false}}""", RelayCore.mediaBody(false))
        same("""{"outcome":"done","result":{"notified":true}}""", RelayCore.searchBody())
        val s = JSONObject(
            RelayCore.statusBody(
                DeviceStatus(battery = 81, charging = true, powerSave = false, music = 7, max = 15, ringer = "vibrate",
                    dnd = false, screenOn = true, locked = false, network = "wifi", freeGb = 12.3),
            ),
        )
        assertEquals("done", s.getString("outcome"))
        val r = s.getJSONObject("result")
        assertEquals(
            setOf("battery", "charging", "powerSave", "volume", "ringer", "dnd", "screenOn", "locked", "network", "freeGb"),
            r.keys().asSequence().toSet(),
        )
        assertEquals(7, r.getJSONObject("volume").getInt("music"))
        assertEquals(15, r.getJSONObject("volume").getInt("max"))
        assertEquals(12.3, r.getDouble("freeGb"), 1e-9)
    }

    @Test
    fun `アプリは画面補助・通知の読み取り・位置・重ねて表示の権限を宣言しない。起動時の自動開始もしない`() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val declared = Regex("""uses-permission\s+android:name="([^"]+)"""").findAll(manifest).map { it.groupValues[1] }.toSet()
        assertEquals(
            setOf(
                "android.permission.INTERNET",
                "android.permission.ACCESS_NETWORK_STATE",
                "android.permission.FOREGROUND_SERVICE",
                "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
                "android.permission.POST_NOTIFICATIONS",
            ),
            declared,
        )
        for (no in listOf("BIND_ACCESSIBILITY_SERVICE", "BIND_NOTIFICATION_LISTENER_SERVICE", "LOCATION", "SYSTEM_ALERT_WINDOW", "BOOT_COMPLETED")) {
            assertTrue(no, !manifest.contains(no))
        }
    }
}
