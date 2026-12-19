package io.b0xp.kohako.relay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import org.json.JSONObject

/**
 * 家の受け取り口へつなぎ続ける常駐サービス（フォアグラウンドサービス specialUse）。
 * 常時表示の通知に「止める」。止めると受け取りをやめ、その後に受け取ってしまった依頼は device_stopped で断る。
 * 起動時の自動開始はしない（本人がアプリで「開始」を押した時だけ動く）。
 */
class RelayService : Service() {
    @Volatile private var running = false
    private var worker: Thread? = null
    private lateinit var settings: Settings

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "中継の常時表示", NotificationManager.IMPORTANCE_LOW),
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopLocally(this)
            return START_NOT_STICKY
        }
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(ONGOING, ongoing("つないでいます"), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(ONGOING, ongoing("つないでいます"))
        }
        if (settings.stopped || !settings.registered || !settings.ready()) {
            show("止めています")
            stopSelf()
            return START_NOT_STICKY
        }
        if (worker?.isAlive != true) {
            running = true
            active = true
            worker = Thread(::loop, "kohako-relay").also { it.start() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        active = false
        worker?.interrupt()
        super.onDestroy()
    }

    private fun loop() {
        val client = RelayClient(settings)
        val actions = Actions(this)
        var backoff = 2_000L
        runCatching { client.post("report", """{"stopped":false}""") }
        while (running && !settings.stopped) {
            try {
                val r = client.post("claim", "{}", readTimeoutMs = 40_000)
                when (r.status) {
                    200 -> {
                        backoff = 2_000L
                        handle(client, actions, JSONObject(r.body))
                    }
                    204 -> {
                        backoff = 2_000L
                        show("待っています")
                    }
                    else -> {
                        show(
                            when {
                                Registration.fromResponse(r.status, r.body).code == "access_denied" ->
                                    "Cloudflare Access で断られました（client id と secret を確かめてください）"
                                r.status == 401 -> "家に断られました（アプリで登録し直してください）"
                                else -> "家の応答 ${r.status}"
                            },
                        )
                        backoff = pause(if (r.status == 401) 30_000L else backoff)
                    }
                }
            } catch (_: InterruptedException) {
                break
            } catch (e: Exception) {
                show("つながりません")
                backoff = pause(backoff)
            }
        }
        active = false
        show("止めています")
        stopSelf()
    }

    /** 実行の直前に端末の停止と端末側の一覧を確かめる（仕様「中継アプリ」2・3）。 */
    private fun handle(client: RelayClient, actions: Actions, d: JSONObject) {
        val id = d.optString("id")
        if (!ID.matches(id)) return
        // 停止の確認から実行までを停止と同じ錠の中で行う（確認の後に押された「止める」はこの実行の後に効く）。
        val body = gate.checkAndRun({ settings.stopped }) { stopped ->
            when (val decision = RelayCore.decide(stopped, d)) {
                is Decision.Refuse -> RelayCore.refusedBody(decision.reason)
                // 実行に失敗したら何も返さない（家では結果不明になる。やり直さない）。
                is Decision.Execute -> runCatching { actions.run(decision.command) }.getOrNull()
            }
        } ?: return
        client.post("result/$id", body)
        show("最後の依頼: ${d.optString("verb")}")
    }

    private fun pause(ms: Long): Long {
        Thread.sleep(ms)
        return (ms * 2).coerceAtMost(60_000L)
    }

    private fun show(text: String) {
        state = text
        if (running) getSystemService(NotificationManager::class.java).notify(ONGOING, ongoing(text))
    }

    private fun ongoing(text: String): Notification {
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, RelayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("コハコ中継")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "止める", stop).build())
            .build()
    }

    companion object {
        const val ACTION_STOP = "io.b0xp.kohako.relay.STOP"
        private const val CHANNEL = "relay"
        private const val ONGOING = 1
        private val ID = Regex("^[A-Za-z0-9-]{8,64}$")

        /** 端末の停止と実行判定の錠（プロセスで 1 つ。停止はどの画面・通知から押しても同じ錠を通る）。 */
        private val gate = StopGate()

        @Volatile var state: String = "止めています"
            private set

        /** 受け取りの繰り返しが動いているか（画面の「次にすること」に使う）。 */
        @Volatile var active: Boolean = false
            private set

        /** 端末の停止。家が落ちていても圏外でも効く（端末の中だけで決まる）。家への知らせは届けばでよい。 */
        fun stopLocally(context: Context) {
            val settings = Settings(context)
            gate.stop { settings.stopped = true }
            state = "止めています"
            context.stopService(Intent(context, RelayService::class.java))
            if (settings.registered && settings.ready()) {
                Thread { runCatching { RelayClient(settings).post("report", """{"stopped":true}""") } }.start()
            }
        }
    }
}
