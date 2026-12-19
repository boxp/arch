package io.b0xp.kohako.relay

import java.net.HttpURLConnection
import java.net.URL

/**
 * 家の端末の口（`/kohako/api/v1/phone-relay/device/…`）。
 * Cloudflare Access の service token（CF-Access-Client-Id/Secret）と、端末の鍵の署名を毎回付ける。
 */
class RelayClient(private val settings: Settings, private val alias: String? = settings.keyAlias) {
    data class Response(val status: Int, val body: String)

    fun post(route: String, body: String, readTimeoutMs: Int = 15_000): Response {
        val path = PATH + route
        val bytes = body.toByteArray()
        val time = System.currentTimeMillis()
        val nonce = RelayCore.nonce()
        val signature = Keys.sign(alias ?: error("no device key"), RelayCore.signedText("POST", path, time, nonce, bytes))
        val c = URL(settings.baseUrl + path).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.instanceFollowRedirects = false
            c.connectTimeout = 10_000
            c.readTimeout = readTimeoutMs
            c.doOutput = true
            c.setRequestProperty("content-type", "application/json")
            c.setRequestProperty("CF-Access-Client-Id", settings.clientId)
            c.setRequestProperty("CF-Access-Client-Secret", settings.clientSecret)
            c.setRequestProperty("x-kohako-relay-time", time.toString())
            c.setRequestProperty("x-kohako-relay-nonce", nonce)
            c.setRequestProperty("x-kohako-relay-signature", signature)
            c.setFixedLengthStreamingMode(bytes.size)
            c.outputStream.use { it.write(bytes) }
            val status = c.responseCode
            val stream = if (status >= 400) c.errorStream else c.inputStream
            val text = stream?.use { s -> s.readBytes().take(MAX_BODY).toByteArray().decodeToString() } ?: ""
            return Response(status, text)
        } finally {
            c.disconnect()
        }
    }

    companion object {
        const val PATH = "/kohako/api/v1/phone-relay/device/"
        private const val MAX_BODY = 8192
    }
}
