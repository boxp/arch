package io.b0xp.kohako.relay

import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * 端末の登録の結果の分け方と、次にすること（BOXP-1304 TD-01）。
 * 仕様 relay-spec.md「登録の結果と見え方」の中継アプリの表 A1〜A17。Android に依存しない（単体テストの対象）。
 */
object Registration {
    /** 結果。code は端末に保存し、後から [message] で同じ文に戻す。 */
    data class Outcome(val code: String, val ok: Boolean)

    /** 登録の 1 回。active はこの後に使う鍵の名前（失敗なら前のまま）。 */
    data class Attempt(val active: String?, val outcome: Outcome)

    /** 端末の鍵の作成・削除（本物は Android Keystore）。 */
    interface KeyOps {
        /** 新しく作って、公開鍵（SPKI DER の base64url）を返す。 */
        fun create(alias: String): String
        fun delete(alias: String)
    }

    const val ALIAS_A = "kohako-relay-device"
    const val ALIAS_B = "kohako-relay-device-2"

    private val CODE = Regex("^[A-Z0-9]{8}$")
    private val ERROR = Regex("""^\s*\{\s*"error"\s*:\s*"([a-z_]+)"\s*\}\s*$""")
    private val NETWORK = Regex("^network:([A-Za-z0-9_$]+)$")
    private val HTTP = Regex("^http_([0-9]{3})$")

    private fun fail(code: String) = Outcome(code, false)

    /** 合い言葉を家の形（英数字 8 文字の大文字）にする。前後の空白・途中の空白とハイフンは除く。 */
    fun normalizeCode(code: String): String? =
        code.replace(Regex("[\\s-]"), "").uppercase().takeIf { CODE.matches(it) }

    /** A1〜A4: 送る前の確かめ。足りなければその結果、足りていれば null。 */
    fun checkInput(baseUrl: String, clientId: String, hasSecret: Boolean, code: String): Outcome? = when {
        !baseUrl.startsWith("https://") -> fail("input_url")
        clientId.isBlank() -> fail("input_client_id")
        !hasSecret -> fail("input_secret")
        normalizeCode(code) == null -> fail("input_code")
        else -> null
    }

    /** A5〜A13: 応答を分ける。家の JSON（`{"error":…}`）かどうかで、家の判断か Access の入口の判断かを見分ける。 */
    fun fromResponse(status: Int, body: String): Outcome {
        if (status == 200) return Outcome("ok", true)
        val error = ERROR.find(body)?.groupValues?.get(1)
        return when {
            status in 300..399 -> fail("access_denied")
            (status == 401 || status == 403) && error == null -> fail("access_denied")
            status == 401 && error in setOf("pairing_none", "pairing_expired", "pairing_mismatch", "unauthenticated") ->
                fail(error!!)
            status == 404 && error == "not_found" -> fail("not_enabled")
            else -> fail("http_$status")
        }
    }

    /** A14〜A17: 通信の失敗を分ける。 */
    fun fromError(e: Throwable): Outcome = when (e) {
        is UnknownHostException -> fail("dns")
        is SocketTimeoutException -> fail("timeout")
        is SSLException -> fail("tls")
        else -> fail("network:${e.javaClass.simpleName.ifEmpty { "Exception" }}")
    }

    /** 結果の文（次の操作込み）。 */
    fun message(code: String): String {
        NETWORK.find(code)?.let { return "家につながりません（${it.groupValues[1]}）。回線を確かめてもう一度" }
        HTTP.find(code)?.let { return "家の応答が想定外です（HTTP ${it.groupValues[1]}）。少し待ってもう一度" }
        return when (code) {
            "ok" -> "登録しました。「開始」で中継を始めます"
            "input_url" -> "家の URL は https:// で始めてください"
            "input_client_id" -> "端末用の Access client id を入れてください"
            "input_secret" -> "端末用の Access client secret を入れてください"
            "input_code" -> "合い言葉は家の画面に出た英数字 8 文字です"
            "access_denied" -> "Cloudflare Access で断られました。client id と secret を確かめてください"
            "pairing_none" -> "家に有効な合い言葉がありません。家の画面で「スマホを登録」を押し直してください"
            "pairing_expired" -> "合い言葉の期限（5 分）が切れました。家の画面で出し直してください"
            "pairing_mismatch" -> "合い言葉が違います。家の画面の 8 文字を確かめてください"
            "unauthenticated" ->
                "家が端末の資格か鍵を認めませんでした。端末の時計（自動設定）と client id を確かめて登録し直してください"
            "not_enabled" -> "家で中継がまだ有効になっていません"
            "dns" -> "家の名前が引けません。回線と家の URL を確かめてください"
            "timeout" -> "家から返事がありません（時間切れ）。回線を確かめてもう一度"
            "tls" -> "安全な接続ができませんでした。家の URL を確かめてください"
            else -> "登録の結果を読めませんでした。もう一度試してください"
        }
    }

    /** 画面の「次にすること」。 */
    fun nextStep(ready: Boolean, registered: Boolean, stopped: Boolean, running: Boolean): String = when {
        !ready -> "client id と secret を入れて「設定を保存」"
        !registered -> "家の画面で「スマホを登録」→出た 8 文字を入れて「この端末を登録」"
        stopped -> "「止めるのをやめて開始」"
        !running -> "「開始」"
        else -> "家の画面から使えます"
    }

    /** 登録し直しで新しい鍵に使う名前（使っている鍵と別の名前）。 */
    fun nextAlias(active: String?): String = if (active == ALIAS_A) ALIAS_B else ALIAS_A

    /**
     * 登録の 1 回。新しい鍵は前の鍵と別の名前で作り、家が 200 を返した時だけ使い始めて前の鍵を消す。
     * 失敗（家の拒否・通信の失敗）では新しい鍵だけ消し、前の登録はそのまま残す。
     */
    fun attempt(active: String?, keys: KeyOps, send: (String) -> Outcome): Attempt {
        val next = nextAlias(active)
        val outcome = try {
            send(keys.create(next))
        } catch (e: Exception) {
            fromError(e)
        }
        if (!outcome.ok) {
            runCatching { keys.delete(next) }
            return Attempt(active, outcome)
        }
        if (active != null && active != next) runCatching { keys.delete(active) }
        return Attempt(next, outcome)
    }
}
