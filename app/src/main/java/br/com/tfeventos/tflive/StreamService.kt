package br.com.tfeventos.tflive

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Serviço em primeiro plano enquanto há TRANSMISSÃO.
 * Quem toca o vídeo é o [Engine] (o player funciona com ou sem live); este serviço
 * só mantém o app vivo com a tela apagada, segura CPU/Wi-Fi e mostra a notificação.
 */
class StreamService : Service() {

    companion object {
        private const val ACTION_START = "br.com.tfeventos.tflive.START"
        private const val ACTION_STOP = "br.com.tfeventos.tflive.STOP"
        private const val ACTION_PLAY = "br.com.tfeventos.tflive.PLAY"
        private const val ACTION_PAUSE = "br.com.tfeventos.tflive.PAUSE"
        private const val EXTRA_URL = "url"
        private const val EXTRA_BITRATE = "bitrate"
        private const val EXTRA_PLATFORM = "platform"
        private const val EXTRA_AUTOPLAY = "autoplay"
        private const val CHANNEL_ID = "tflive_stream"
        private const val NOTIF_ID = 42

        fun start(context: Context, url: String, bitrateKbps: Int, platform: String, autoPlay: Boolean) {
            val i = Intent(context, StreamService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_URL, url)
                putExtra(EXTRA_BITRATE, bitrateKbps)
                putExtra(EXTRA_PLATFORM, platform)
                putExtra(EXTRA_AUTOPLAY, autoPlay)
            }
            ContextCompat.startForegroundService(context, i)
        }

        fun stop(context: Context) {
            try {
                context.startService(Intent(context, StreamService::class.java).setAction(ACTION_STOP))
            } catch (_: Exception) {
                Engine.stopTransmission(StreamState.Status.IDLE, "Transmissão encerrada por você.")
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var leaving = false

    private val ticker = object : Runnable {
        override fun run() {
            if (!StreamState.isActive) {
                leave()
                return
            }
            updateNotification()
            main.postDelayed(this, 1000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                goForeground()
                begin(intent)
            }
            ACTION_STOP -> Engine.stopTransmission(StreamState.Status.IDLE, "Transmissão encerrada por você.")
            ACTION_PLAY -> { Engine.play(); updateNotification() }
            ACTION_PAUSE -> { Engine.pause(); updateNotification() }
            else -> if (!StreamState.isActive) leave()
        }
        return START_NOT_STICKY
    }

    private fun begin(intent: Intent) {
        leaving = false
        val url = intent.getStringExtra(EXTRA_URL)
        if (url == null) {
            StreamState.status = StreamState.Status.ERROR
            StreamState.message = "URL não informada."
            leave()
            return
        }
        acquireLocks()
        Engine.onTransmissionEnded = { main.post { leave() } }
        val err = Engine.startTransmission(
            url,
            intent.getIntExtra(EXTRA_BITRATE, 4500),
            intent.getStringExtra(EXTRA_PLATFORM) ?: "",
            intent.getBooleanExtra(EXTRA_AUTOPLAY, false)
        )
        if (err != null) {
            StreamState.status = StreamState.Status.ERROR
            StreamState.message = err
            leave()
            return
        }
        main.removeCallbacks(ticker)
        main.post(ticker)
    }

    /** Sai do primeiro plano e encerra o serviço (a transmissão já parou). */
    private fun leave() {
        if (leaving) return
        leaving = true
        main.removeCallbacks(ticker)
        releaseLocks()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        main.removeCallbacks(ticker)
        Engine.onTransmissionEnded = null
        if (StreamState.isActive) {
            Engine.stopTransmission(StreamState.Status.IDLE, "Transmissão encerrada.")
        }
        releaseLocks()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Notificação / primeiro plano
    // ------------------------------------------------------------------
    private fun goForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(CHANNEL_ID, "Transmissão", NotificationManager.IMPORTANCE_LOW)
            ch.description = "Mostra a transmissão do TF INSTAT LIVE em andamento"
            nm.createNotificationChannel(ch)
        }
        ServiceCompat.startForeground(
            this, NOTIF_ID, buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        )
    }

    private fun buildNotification(): Notification {
        val s = StreamState
        val title = when (s.status) {
            StreamState.Status.LIVE ->
                if (s.isPlaying) "AO VIVO • ${s.platform}" else "NO AR (vídeo parado) • ${s.platform}"
            StreamState.Status.RECONNECTING -> "Reconectando… • ${s.platform}"
            else -> "Conectando… • ${s.platform}"
        }
        val name = Program.titles.getOrElse(s.curSlot) { "Vídeo" }
        val pass = if (s.curPass > 1) " (${s.curPass}ª vez)" else ""
        val pos = "${StreamState.format(s.curPosMs)} / ${StreamState.format(s.curDurMs)}"
        val prog = when {
            s.programRemainingMs < 0 -> " • looping infinito"
            s.programRemainingMs > 0 -> " • programa: faltam ${StreamState.format(s.programRemainingMs)}"
            else -> ""
        }
        val text = "$name$pass • $pos$prog"

        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, StreamService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val playPauseIntent = PendingIntent.getService(
            this, 2, Intent(this, StreamService::class.java)
                .setAction(if (s.isPlaying) ACTION_PAUSE else ACTION_PLAY),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_live)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, if (s.isPlaying) "Pausar" else "Dar play", playPauseIntent)
            .addAction(0, "Encerrar", stopIntent)
            .build()
    }

    private fun updateNotification() {
        if (leaving) return
        try {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIF_ID, buildNotification())
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------
    // Mantém CPU e Wi-Fi acordados durante a live
    // ------------------------------------------------------------------
    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TFLive::stream").apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L) // limite de segurança: 6 h
            }
        } catch (_: Throwable) {
        }
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "TFLive::wifi").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseLocks() {
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Throwable) {}
        try { wifiLock?.let { if (it.isHeld) it.release() } } catch (_: Throwable) {}
        wakeLock = null
        wifiLock = null
    }
}
