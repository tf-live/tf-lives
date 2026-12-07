package br.com.tfeventos.tflive

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.pedro.common.ConnectChecker
import com.pedro.encoder.input.decoder.AudioDecoderInterface
import com.pedro.encoder.input.decoder.VideoDecoderInterface
import com.pedro.library.rtmp.RtmpFromFile

/**
 * Serviço em primeiro plano que lê o vídeo e envia via RTMP/RTMPS.
 * Continua rodando com a tela apagada ou com o app em segundo plano.
 */
class StreamService : Service(), ConnectChecker, VideoDecoderInterface, AudioDecoderInterface {

    companion object {
        private const val ACTION_START = "br.com.tfeventos.tflive.START"
        private const val ACTION_STOP = "br.com.tfeventos.tflive.STOP"
        private const val EXTRA_URI = "uri"
        private const val EXTRA_URL = "url"
        private const val EXTRA_BITRATE = "bitrate"
        private const val EXTRA_LOOP = "loop"
        private const val EXTRA_DURATION = "duration"
        private const val EXTRA_PLATFORM = "platform"
        private const val CHANNEL_ID = "tflive_stream"
        private const val NOTIF_ID = 42
        private const val MAX_RETRIES = 30          // ~2,5 min tentando reconectar
        private const val RETRY_DELAY_MS = 5000L

        fun start(
            context: Context, uri: Uri, url: String, bitrateKbps: Int,
            loop: Boolean, durationMs: Long, platform: String
        ) {
            val i = Intent(context, StreamService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_URI, uri.toString())
                putExtra(EXTRA_URL, url)
                putExtra(EXTRA_BITRATE, bitrateKbps)
                putExtra(EXTRA_LOOP, loop)
                putExtra(EXTRA_DURATION, durationMs)
                putExtra(EXTRA_PLATFORM, platform)
            }
            ContextCompat.startForegroundService(context, i)
        }

        fun stop(context: Context) {
            val i = Intent(context, StreamService::class.java).apply { action = ACTION_STOP }
            context.startService(i)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var stream: RtmpFromFile? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var finishing = false

    private val ticker = object : Runnable {
        override fun run() {
            val s = StreamState
            if (!s.isActive) return
            updateNotification()
            // Segurança: se o vídeo acabou e o decoder não avisou, encerra sozinho
            if (!s.loop && s.durationMs > 0 && s.elapsedMs() > s.durationMs + 15_000) {
                finish(StreamState.Status.FINISHED, "Vídeo terminou — transmissão finalizada.")
                return
            }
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
            ACTION_STOP -> finish(StreamState.Status.IDLE, "Transmissão encerrada por você.")
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    // ------------------------------------------------------------------
    // Início
    // ------------------------------------------------------------------
    private fun begin(intent: Intent) {
        if (stream?.isStreaming() == true) return
        finishing = false

        val uri = Uri.parse(intent.getStringExtra(EXTRA_URI) ?: return fail("Vídeo não informado."))
        val url = intent.getStringExtra(EXTRA_URL) ?: return fail("URL não informada.")
        val bitrate = intent.getIntExtra(EXTRA_BITRATE, 4500) * 1000
        val loop = intent.getBooleanExtra(EXTRA_LOOP, false)

        StreamState.reset()
        StreamState.loop = loop
        StreamState.durationMs = intent.getLongExtra(EXTRA_DURATION, 0L)
        StreamState.platform = intent.getStringExtra(EXTRA_PLATFORM) ?: ""
        StreamState.status = StreamState.Status.CONNECTING
        StreamState.message = "Preparando o vídeo…"

        acquireLocks()

        val s = try {
            RtmpFromFile(applicationContext, this, this, this)
        } catch (e: Throwable) {
            return fail("Erro ao iniciar o motor de vídeo: ${e.message}")
        }
        stream = s
        s.setLoopMode(loop)
        s.getStreamClient().setReTries(MAX_RETRIES)

        val videoOk = try {
            s.prepareVideo(applicationContext, uri, bitrate, 0)
        } catch (e: Throwable) {
            false
        }
        if (!videoOk) {
            return fail("Não consegui abrir esse vídeo. O codec pode não ser suportado pelo aparelho — tente um MP4 H.264.")
        }

        val audioOk = try {
            s.prepareAudio(applicationContext, uri, 160 * 1000)
        } catch (e: Throwable) {
            false
        }
        if (!audioOk) {
            s.getStreamClient().setOnlyVideo(true)
            StreamState.message = "Atenção: áudio do vídeo não suportado — enviando só imagem."
        } else {
            StreamState.message = "Conectando ao servidor…"
        }

        try {
            s.startStream(url)
        } catch (e: Throwable) {
            return fail("Erro ao iniciar a transmissão: ${e.message}")
        }
        StreamState.startedAtMs = System.currentTimeMillis()
        main.removeCallbacks(ticker)
        main.post(ticker)
    }

    // ------------------------------------------------------------------
    // Encerramento
    // ------------------------------------------------------------------
    private fun fail(msg: String) {
        finish(StreamState.Status.ERROR, msg)
    }

    private fun finish(status: StreamState.Status, msg: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { finish(status, msg) }
            return
        }
        if (finishing) return
        finishing = true
        main.removeCallbacks(ticker)
        try {
            stream?.let { if (it.isStreaming()) it.stopStream() }
        } catch (_: Throwable) {
        }
        stream = null
        releaseLocks()
        StreamState.status = status
        StreamState.message = msg
        StreamState.bitrateBps = 0L
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (!finishing) finish(StreamState.Status.IDLE, "Transmissão encerrada.")
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Callbacks da conexão RTMP
    // ------------------------------------------------------------------
    override fun onConnectionStarted(url: String) {
        if (StreamState.status != StreamState.Status.RECONNECTING) {
            StreamState.status = StreamState.Status.CONNECTING
            StreamState.message = "Conectando ao servidor…"
        }
    }

    override fun onConnectionSuccess() {
        StreamState.status = StreamState.Status.LIVE
        StreamState.message = if (StreamState.reconnects > 0)
            "Reconectado (${StreamState.reconnects}x). Transmitindo."
        else "Transmitindo."
        main.post { updateNotification() }
    }

    override fun onConnectionFailed(reason: String) {
        if (finishing) return
        val client = stream?.getStreamClient()
        if (client != null && client.reTry(RETRY_DELAY_MS, reason)) {
            StreamState.reconnects++
            StreamState.status = StreamState.Status.RECONNECTING
            StreamState.message = "Conexão caiu ($reason). Tentando reconectar…"
            main.post { updateNotification() }
        } else {
            fail("Falha na conexão: $reason. Confira a URL, a key e se a live está aberta na plataforma.")
        }
    }

    override fun onNewBitrate(bitrate: Long) {
        StreamState.bitrateBps = bitrate
    }

    override fun onDisconnect() {
        if (!finishing && StreamState.status == StreamState.Status.LIVE) {
            StreamState.message = "Desconectado do servidor."
        }
    }

    override fun onAuthError() {
        fail("Erro de autenticação: a stream key foi recusada.")
    }

    override fun onAuthSuccess() {}

    // ------------------------------------------------------------------
    // Callbacks do arquivo
    // ------------------------------------------------------------------
    override fun onVideoDecoderFinished() {
        if (!StreamState.loop) {
            finish(StreamState.Status.FINISHED, "Vídeo terminou — transmissão finalizada.")
        }
    }

    override fun onAudioDecoderFinished() {}

    // ------------------------------------------------------------------
    // Notificação / primeiro plano
    // ------------------------------------------------------------------
    private fun goForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(CHANNEL_ID, "Transmissão", NotificationManager.IMPORTANCE_LOW)
            ch.description = "Mostra a transmissão em andamento"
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
            StreamState.Status.LIVE -> "AO VIVO • ${s.platform}"
            StreamState.Status.RECONNECTING -> "Reconectando… • ${s.platform}"
            else -> "Conectando… • ${s.platform}"
        }
        val time = if (s.durationMs > 0 && !s.loop)
            "${StreamState.format(s.positionMs())} / ${StreamState.format(s.durationMs)}"
        else StreamState.format(s.positionMs())

        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, StreamService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_live)
            .setContentTitle(title)
            .setContentText(time)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, "Parar", stopIntent)
            .build()
    }

    private fun updateNotification() {
        if (finishing) return
        try {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_ID, buildNotification())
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
