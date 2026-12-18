package io.b0xp.kohako.relay

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.view.KeyEvent
import kotlin.math.roundToInt

/** 依頼の実行（端末の状態を読む・メディアキーを送る・曲名検索の通知を出す）。返り値は家へ返す本文。 */
class Actions(private val context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)

    fun run(c: Command): String = when (c) {
        is Command.Status -> RelayCore.statusBody(status())
        is Command.Media -> media(c.keyCode)
        is Command.Search -> search(c.query)
    }

    private fun status(): DeviceStatus {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val plugged = battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val power = context.getSystemService(PowerManager::class.java)
        val nm = context.getSystemService(NotificationManager::class.java)
        val filter = nm.currentInterruptionFilter
        val stat = StatFs(Environment.getDataDirectory().path)
        return DeviceStatus(
            battery = if (level >= 0 && scale > 0) (level * 100.0 / scale).roundToInt().coerceIn(0, 100) else 0,
            charging = plugged != 0,
            powerSave = power.isPowerSaveMode,
            music = audio.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, 100),
            max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceIn(1, 100),
            ringer = when (audio.ringerMode) {
                AudioManager.RINGER_MODE_SILENT -> "silent"
                AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
                else -> "normal"
            },
            dnd = filter != NotificationManager.INTERRUPTION_FILTER_ALL &&
                filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN,
            screenOn = power.isInteractive,
            locked = context.getSystemService(KeyguardManager::class.java).isKeyguardLocked,
            network = network(),
            freeGb = (stat.availableBytes / 1e8).roundToInt() / 10.0,
        )
    }

    private fun network(): String {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) } ?: return "none"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            else -> "other"
        }
    }

    /** イヤホンのボタンと同じメディアキー（押す・離す）を送る。届くのは最後に音を出したアプリ。 */
    private fun media(keyCode: Int): String {
        val t = SystemClock.uptimeMillis()
        audio.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, keyCode, 0))
        audio.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, keyCode, 0))
        // 再生状態が変わるまで少し待ってから読む（結果の期限 10 秒の内）。
        Thread.sleep(800)
        return RelayCore.mediaBody(audio.isMusicActive)
    }

    /** YouTube Music の検索結果を開く通知。通知が許可されていなければ出せないので断る。 */
    private fun search(query: String): String {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (!nm.areNotificationsEnabled()) return RelayCore.refusedBody("unsupported")
        nm.createNotificationChannel(
            NotificationChannel(SEARCH_CHANNEL, "曲名検索", NotificationManager.IMPORTANCE_HIGH),
        )
        if (nm.getNotificationChannel(SEARCH_CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) {
            return RelayCore.refusedBody("unsupported")
        }
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(Intent.ACTION_VIEW, Uri.parse(RelayCore.searchUrl(query))),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = Notification.Builder(context, SEARCH_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("YouTube Music で探す")
            .setContentText("「$query」")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        nm.notify(SEARCH_NOTIFICATION, n)
        return RelayCore.searchBody()
    }

    companion object {
        const val SEARCH_CHANNEL = "search"
        private const val SEARCH_NOTIFICATION = 2
    }
}
