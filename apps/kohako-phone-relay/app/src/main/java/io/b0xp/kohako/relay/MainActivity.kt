package io.b0xp.kohako.relay

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject

/** 本人が設定・登録・開始・停止をする画面。 */
class MainActivity : Activity() {
    private lateinit var settings: Settings
    private lateinit var info: TextView
    private lateinit var url: EditText
    private lateinit var clientId: EditText
    private lateinit var secret: EditText
    private lateinit var code: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        fun label(t: String) = TextView(this).apply { text = t }.also(box::addView)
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

        info = label("")
        label("家の URL")
        url = field("https://…", settings.baseUrl)
        label("端末用の Access client id")
        clientId = field("….access", settings.clientId)
        label("端末用の Access client secret（保存済みなら空のままで可）")
        secret = field("", "", secretInput = true)
        button("設定を保存") { save(); refresh("保存しました") }
        label("家の画面の「スマホを登録」で出た合い言葉")
        code = field("8 文字", "")
        button("この端末を登録") { register() }
        button("開始") { start() }
        button("止める") { RelayService.stopLocally(this); refresh("止めました") }
        button("止めるのをやめて開始") {
            settings.stopped = false
            start()
        }
        button("通知を許可する") { askNotifications() }
        button("電池の最適化の設定を開く") {
            startActivity(Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
        button("この端末の鍵を消す") {
            RelayService.stopLocally(this)
            Keys.delete()
            settings.registered = false
            refresh("鍵を消しました。家の画面でも登録を取り消してください")
        }
        setContentView(ScrollView(this).apply { addView(box) })
        refresh("")
    }

    override fun onResume() {
        super.onResume()
        refresh("")
    }

    private fun save() {
        settings.baseUrl = url.text.toString()
        settings.clientId = clientId.text.toString()
        if (secret.text.isNotBlank()) settings.clientSecret = secret.text.toString()
        secret.setText("")
    }

    private fun register() {
        save()
        val c = code.text.toString().trim()
        if (!settings.ready() || c.isEmpty()) return refresh("家の URL（https）・client id・secret・合い言葉を入れてください")
        refresh("登録しています…")
        Thread {
            val msg = runCatching {
                RelayService.stopLocally(this)
                val publicKey = Keys.create()
                val r = RelayClient(settings).post("register", JSONObject().put("code", c).put("publicKey", publicKey).toString())
                if (r.status == 200) {
                    settings.registered = true
                    "登録しました。「止めるのをやめて開始」で始めます"
                } else {
                    Keys.delete()
                    settings.registered = false
                    "登録できませんでした（${r.status}）。合い言葉の期限（5 分）と Access の資格を確かめてください"
                }
            }.getOrElse { "家につながりません: ${it.javaClass.simpleName}" }
            runOnUiThread { refresh(msg) }
        }.start()
    }

    private fun start() {
        save()
        if (!settings.registered) return refresh("先に登録してください")
        if (settings.stopped) return refresh("端末で止めています。「止めるのをやめて開始」で再開します")
        askNotifications()
        startForegroundService(Intent(this, RelayService::class.java))
        refresh("開始しました")
    }

    private fun askNotifications() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    private fun refresh(message: String) {
        info.text = buildString {
            append("登録: ").append(if (settings.registered) "済み" else "まだ").append('\n')
            append("端末の停止: ").append(if (settings.stopped) "止めています" else "止めていない").append('\n')
            append("中継: ").append(RelayService.state)
            if (message.isNotEmpty()) append("\n\n").append(message)
        }
        info.visibility = View.VISIBLE
    }
}
