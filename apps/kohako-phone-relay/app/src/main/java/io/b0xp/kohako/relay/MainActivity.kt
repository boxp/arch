package io.b0xp.kohako.relay

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import android.text.InputType
import android.text.format.DateFormat
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.util.Date

/**
 * 本人が設定・登録・開始・停止をする画面。
 * TD-01: 一番上に「いまの状態」と「次にすること」、各操作の結果はそのボタンのすぐ下にも出す
 * （仕様 relay-spec.md「登録の結果と見え方」）。
 */
class MainActivity : Activity() {
    private lateinit var settings: Settings
    private lateinit var status: TextView
    private lateinit var url: EditText
    private lateinit var clientId: EditText
    private lateinit var secret: EditText
    private lateinit var secretHint: TextView
    private lateinit var settingsResult: TextView
    private lateinit var code: EditText
    private lateinit var registerButton: Button
    private lateinit var registerResult: TextView
    private lateinit var relayResult: TextView
    private var registering = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        fun label(t: String) = TextView(this).apply { text = t }.also(box::addView)
        fun heading(t: String) = TextView(this).apply {
            text = t
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 40, 0, 8)
        }.also(box::addView)
        fun result() = TextView(this).apply { setPadding(0, 8, 0, 8) }.also(box::addView)
        fun field(hint: String, value: String, secretInput: Boolean = false) = EditText(this).apply {
            this.hint = hint
            setText(value)
            isSingleLine = true
            if (secretInput) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }.also(box::addView)
        fun button(t: String, f: () -> Unit) = Button(this).apply {
            text = t
            setOnClickListener { f() }
        }.also(box::addView)

        heading("いまの状態")
        status = label("")

        heading("1. 家とつなぐ設定")
        label("家の URL")
        url = field("https://…", settings.baseUrl)
        label("端末用の Access client id")
        clientId = field("….access", settings.clientId)
        label("端末用の Access client secret")
        secretHint = label("")
        secret = field("", "", secretInput = true)
        button("設定を保存") {
            save()
            say(settingsResult, "保存しました")
        }
        settingsResult = result()

        heading("2. この端末を登録")
        label("家の画面の「スマホを登録」で出た合い言葉（英数字 8 文字、5 分以内）")
        code = field("ABCD2345", "")
        registerButton = button("この端末を登録") { register() }
        registerResult = result()

        heading("3. 中継")
        button("開始") { start() }
        button("止める") {
            RelayService.stopLocally(this)
            say(relayResult, "止めました。戻すのは「止めるのをやめて開始」です")
        }
        button("止めるのをやめて開始") {
            settings.stopped = false
            start()
        }
        relayResult = result()

        heading("そのほか")
        button("通知を許可する") { askNotifications() }
        button("電池の最適化の設定を開く") {
            startActivity(Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
        button("この端末の鍵を消す") {
            RelayService.stopLocally(this)
            Keys.deleteAll()
            settings.keyAlias = null
            settings.registered = false
            say(relayResult, "鍵を消しました。家の画面でも登録を取り消してください")
        }
        setContentView(ScrollView(this).apply { addView(box) })
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun save() {
        settings.baseUrl = url.text.toString()
        settings.clientId = clientId.text.toString()
        if (secret.text.isNotBlank()) settings.clientSecret = secret.text.toString()
        secret.setText("")
    }

    /** 結果をボタンのすぐ下と短い通知に出し、上の「いまの状態」も取り直す。 */
    private fun say(where: TextView, text: String) {
        where.text = text
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
        refresh()
    }

    private fun register() {
        if (registering) return
        save()
        val now = System.currentTimeMillis()
        Registration.checkInput(settings.baseUrl, settings.clientId, settings.hasSecret(), code.text.toString())?.let {
            settings.lastRegister = now to it.code
            return say(registerResult, Registration.message(it.code))
        }
        val c = Registration.normalizeCode(code.text.toString()) ?: return
        registering = true
        registerButton.isEnabled = false
        registerResult.text = "登録しています…（家に送っています）"
        refresh()
        Thread {
            val active = settings.keyAlias
            val next = Registration.nextAlias(active)
            val attempt = Registration.attempt(active, Keys) { publicKey ->
                val r = RelayClient(settings, next).post(
                    "register",
                    JSONObject().put("code", c).put("publicKey", publicKey).toString(),
                )
                Registration.fromResponse(r.status, r.body)
            }
            if (attempt.outcome.ok) {
                // 前の鍵で動いている中継を止める（端末の停止の設定は変えない）。
                stopService(Intent(this, RelayService::class.java))
                settings.keyAlias = attempt.active
                settings.registered = true
                settings.registeredAt = System.currentTimeMillis()
            }
            settings.lastRegister = System.currentTimeMillis() to attempt.outcome.code
            runOnUiThread {
                registering = false
                registerButton.isEnabled = true
                if (attempt.outcome.ok) code.setText("")
                say(registerResult, Registration.message(attempt.outcome.code))
            }
        }.start()
    }

    private fun start() {
        save()
        if (!settings.registered) return say(relayResult, "先に「2. この端末を登録」をしてください")
        if (settings.stopped) return say(relayResult, "端末で止めています。「止めるのをやめて開始」で再開します")
        askNotifications()
        startForegroundService(Intent(this, RelayService::class.java))
        say(relayResult, "開始しました。家の画面で「スマホとつながっています」と出れば使えます")
    }

    private fun askNotifications() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    private fun time(ms: Long): String = DateFormat.format("M/d HH:mm:ss", Date(ms)).toString()

    private fun refresh() {
        val ready = settings.ready()
        val registered = settings.registered
        secretHint.text = if (settings.hasSecret()) "保存済み（変える時だけ入れる）" else "まだ入っていません"
        status.text = buildString {
            append("設定: ")
            append(
                listOfNotNull(
                    "家の URL".takeIf { !settings.baseUrl.startsWith("https://") },
                    "client id".takeIf { settings.clientId.isEmpty() },
                    "secret".takeIf { !settings.hasSecret() },
                ).let { if (it.isEmpty()) "済み" else "足りません（${it.joinToString("・")}）" },
            ).append('\n')
            append("登録: ")
            when {
                registering -> append("登録しています…")
                registered -> append("済み").append(
                    settings.registeredAt.takeIf { it > 0 }?.let { "（${time(it)}）" } ?: "",
                )
                else -> append("まだ")
            }
            append('\n')
            append("端末の停止: ").append(if (settings.stopped) "止めています" else "止めていない").append('\n')
            append("中継: ").append(RelayService.state).append('\n')
            settings.lastRegister?.let { (at, c) ->
                append("最後の登録: ").append(time(at)).append(' ').append(Registration.message(c)).append('\n')
            }
            append("\n次にすること: ")
            append(Registration.nextStep(ready, registered, settings.stopped, RelayService.active))
        }
    }
}
