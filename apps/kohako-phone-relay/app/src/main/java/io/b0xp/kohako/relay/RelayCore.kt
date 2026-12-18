package io.b0xp.kohako.relay

import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** 端末で実行してよい依頼（端末側の動詞の一覧）。仕様 relay-spec.md「中継アプリ」3。 */
sealed class Command {
    data object Status : Command()
    data class Media(val action: String, val keyCode: Int) : Command()
    data class Search(val query: String) : Command()
}

sealed class Decision {
    data class Execute(val command: Command) : Decision()
    data class Refuse(val reason: String) : Decision()
}

/** 端末の状態として返す項目だけ（Wi-Fi 名・端末 ID・位置は持たない）。 */
data class DeviceStatus(
    val battery: Int,
    val charging: Boolean,
    val powerSave: Boolean,
    val music: Int,
    val max: Int,
    val ringer: String,
    val dnd: Boolean,
    val screenOn: Boolean,
    val locked: Boolean,
    val network: String,
    val freeGb: Double,
)

/** Android に依存しない判定（単体テストの対象）。 */
object RelayCore {
    /** android.view.KeyEvent の KEYCODE_MEDIA_* と同じ値。 */
    private val MEDIA_KEYS = mapOf("play" to 126, "pause" to 127, "next" to 87, "previous" to 88)
    private val CONTROL = Regex("[\\u0000-\\u001f\\u007f-\\u009f\\u2028\\u2029]")
    private val random = SecureRandom()

    /** 家から渡された依頼を、端末側の一覧と照らして読む。一覧にない動詞・引数は null。 */
    fun parse(d: JSONObject): Command? {
        val args = d.optJSONObject("args") ?: return null
        val keys = args.keys().asSequence().toSet()
        return when (d.optString("verb")) {
            "status" -> if (keys.isEmpty()) Command.Status else null
            "media" -> {
                val a = args.opt("action")
                val key = (a as? String)?.let { MEDIA_KEYS[it] }
                if (keys == setOf("action") && key != null) Command.Media(a, key) else null
            }
            "search" -> {
                val q = args.opt("query") as? String
                if (keys == setOf("query") && q != null && validQuery(q)) Command.Search(q) else null
            }
            else -> null
        }
    }

    fun validQuery(q: String): Boolean =
        q.isNotBlank() && q.codePointCount(0, q.length) <= 100 && !CONTROL.containsMatchIn(q)

    /** 実行の直前の 1 か所の判定。端末で止めていれば、一覧にあっても無くても実行しない。 */
    fun decide(stopped: Boolean, d: JSONObject): Decision {
        if (stopped) return Decision.Refuse("device_stopped")
        val c = parse(d) ?: return Decision.Refuse("unsupported")
        return Decision.Execute(c)
    }

    fun signedText(method: String, path: String, timeMs: Long, nonce: String, body: ByteArray): String {
        val hash = MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
        return "$method\n$path\n$timeMs\n$nonce\n$hash"
    }

    fun nonce(): String {
        val b = ByteArray(24)
        random.nextBytes(b)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    }

    fun searchUrl(query: String): String =
        "https://music.youtube.com/search?q=" + URLEncoder.encode(query, "UTF-8").replace("+", "%20")

    fun refusedBody(reason: String): String = JSONObject().put("outcome", "refused").put("reason", reason).toString()

    private fun done(result: JSONObject) = JSONObject().put("outcome", "done").put("result", result).toString()

    fun mediaBody(musicActive: Boolean): String = done(JSONObject().put("sent", true).put("musicActive", musicActive))

    fun searchBody(): String = done(JSONObject().put("notified", true))

    fun statusBody(s: DeviceStatus): String = done(
        JSONObject()
            .put("battery", s.battery)
            .put("charging", s.charging)
            .put("powerSave", s.powerSave)
            .put("volume", JSONObject().put("music", s.music).put("max", s.max))
            .put("ringer", s.ringer)
            .put("dnd", s.dnd)
            .put("screenOn", s.screenOn)
            .put("locked", s.locked)
            .put("network", s.network)
            .put("freeGb", s.freeGb),
    )
}

/**
 * 端末の停止と「停止の確認＋実行」を重ねないための錠（仕様「中継アプリ」2）。
 * 停止は判定と実行の最中には書き込まれず、その実行が終わってから効く。止めた後に始まる判定は必ず停止を見る。
 */
class StopGate {
    private val lock = Any()

    fun stop(set: () -> Unit) = synchronized(lock) { set() }

    fun <T> checkAndRun(isStopped: () -> Boolean, body: (stopped: Boolean) -> T): T =
        synchronized(lock) { body(isStopped()) }
}
