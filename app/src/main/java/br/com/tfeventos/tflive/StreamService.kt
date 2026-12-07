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
import com.pedro.library.generic.GenericStream

/**
 * Serviço em primeiro plano que transmite o vídeo via RTMP/RTMPS.
 * Fluxo: conecta (mostrando o 1º quadro + silêncio) → play → pausa/continua → encerra.
 * Continua rodando com a tela apagada ou com o app em segundo plano.
 */
class StreamService : Service(), ConnectChecker {

    companion object {
        private const val ACTION_START = "br.com.tfeventos.tflive.START"
        private const val ACTION_STOP = "br.com.tfeventos.tflive.STOP"
        private const val ACTION_PLAY = "br.com.tfeventos.tflive.PLAY"
        private const val ACTION_PAUSE = "br.com.tfeventos.tflive.PAUSE"
        private const val ACTION_RESTART = "br.com.tfeventos.tflive.RESTART"
        private const val EXTRA_PLAY_AFTER = "play_after"
        private const val EXTRA_URI = "uri"
        private const val EXTRA_URL = "url"
        private const val EXTRA_BITRATE = "bitrate"
        private const val EXTRA_LOOP = "loop"
        private const val EXTRA_DURATION = "duration"
        private const val EXTRA_PLATFORM = "platform"
        private const val EXTRA_AUTOPLAY = "autoplay"
        private const val EXTRA_WIDTH = "width"
        private const val EXTRA_HEIGHT = "height"
        private const val CHANNEL_ID = "tflive_stream"
        private const val NOTIF_ID = 42
        private const val MAX_RETRIES = 30          // ~2,5 min tentando reconectar
        private const val RETRY_DELAY_MS = 5000L
        private const val AUDIO_RATE = 48000
        private const val AUDIO_BITRATE = 160 * 1000
        private const val FPS = 30

        fun start(
            context: Context, uri: Uri, url: String, bitrateKbps: Int, loop: Boolean,
            durationMs: Long, platform: String, autoPlay: Boolean, width: Int, height: Int
        ) {
            val i = Intent(context, StreamService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_URI, uri.toString())
                putExtra(EXTRA_URL, url)
                putExtra(EXTRA_BITRATE, bitrateKbps)
                putExtra(EXTRA_LOOP, loop)
                putExtra(EXTRA_DURATION, durationMs)
                putExtra(EXTRA_PLATFORM, platform)
                putExtra(EXTRA_AUTOPLAY, autoPlay)
                putExtra(EXTRA_WIDTH, width)
                putExtra(EXTRA_HEIGHT, height)
            }
            ContextCompat.startForegroundService(context, i)
        }

        fun stop(context: Context) = send(context, ACTION_STOP)
        fun play(context: Context) = send(context, ACTION_PLAY)
        fun pause(context: Context) = send(context, ACTION_PAUSE)

        /** Volta o vídeo para o começo com a live no ar (com ou sem play logo em seguida). */
        fun restart(context: Context, playAfter: Boolean) {
            try {
                context.startService(
                    Intent(context, StreamService::class.java)
                        .setAction(ACTION_RESTART)
                        .putExtra(EXTRA_PLAY_AFTER, playAfter)
                )
            } catch (_: Exception) {
            }
        }

        private fun send(context: Context, action: String) {
            try {
                context.startService(Intent(context, StreamService::class.java).setAction(action))
            } catch (_: Exception) {
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var stream: GenericStream? = null
    private var clock: PlaybackClock? = null
    private var videoSource: FileVideoSource? = null
    private var audioSource: FileAudioSource? = null
    private var autoPlay = false
    private var autoPlayDone = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var finishing = false

    private val ticker = object : Runnable {
        override fun run() {
            val s = StreamState
            if (!s.isActive) return
            updateNotification()
            // Segurança: se o vídeo acabou e o leitor não avisou, encerra sozinho
            val c = clock
            if (!s.loop && s.durationMs > 0 && c != null && c.positionUs() / 1000 > s.durationMs + 15_000) {
                finish(StreamState.Status.FINISHED, "Vídeo terminou. Transmissão finalizada.")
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
            ACTION_PLAY -> doPlay()
            ACTION_PAUSE -> doPause()
            ACTION_RESTART -> doRestart(intent.getBooleanExtra(EXTRA_PLAY_AFTER, false))
            else -> if (stream == null) stopSelf()
        }
        return START_NOT_STICKY
    }

    // ------------------------------------------------------------------
    // Início
    // ------------------------------------------------------------------
    private fun begin(intent: Intent) {
        if (stream?.isStreaming == true) return
        finishing = false

        val uri = Uri.parse(intent.getStringExtra(EXTRA_URI) ?: return fail("Vídeo não informado."))
        val url = intent.getStringExtra(EXTRA_URL) ?: return fail("URL não informada.")
        val bitrate = intent.getIntExtra(EXTRA_BITRATE, 4500) * 1000
        val loop = intent.getBooleanExtra(EXTRA_LOOP, false)
        autoPlay = intent.getBooleanExtra(EXTRA_AUTOPLAY, false)
        autoPlayDone = false
        val (w, h) = streamSize(intent.getIntExtra(EXTRA_WIDTH, 0), intent.getIntExtra(EXTRA_HEIGHT, 0))

        StreamState.reset()
        val clk = PlaybackClock()
        clock = clk
        StreamState.clock = clk
        StreamState.loop = loop
        StreamState.durationMs = intent.getLongExtra(EXTRA_DURATION, 0L)
        StreamState.platform = intent.getStringExtra(EXTRA_PLATFORM) ?: ""
        StreamState.status = StreamState.Status.CONNECTING
        StreamState.message = "Preparando o vídeo…"
        StreamState.targetBitrateBps = bitrate.toLong() + AUDIO_BITRATE

        acquireLocks()

        // Vídeo e áudio usam a mesma duração para o loop, para não desalinharem
        val loopUs = StreamState.durationMs * 1000L
        val video = FileVideoSource(applicationContext, uri, clk, loop, loopUs) { onVideoEnded() }
        val audio = FileAudioSource(applicationContext, uri, clk, loop, loopUs)
        videoSource = video
        audioSource = audio

        val s = try {
            GenericStream(applicationContext, this, video, audio)
        } catch (e: Throwable) {
            return fail("Erro ao iniciar o motor de vídeo: ${e.message}")
        }
        stream = s

        val videoOk = try {
            s.prepareVideo(w, h, bitrate, FPS, 2, 0)
        } catch (e: Throwable) {
            false
        }
        if (!videoOk) {
            return fail("Não consegui abrir esse vídeo. O formato pode não ser suportado pelo aparelho. Tente um MP4 H.264.")
        }
        val audioOk = try {
            s.prepareAudio(AUDIO_RATE, true, AUDIO_BITRATE)
        } catch (e: Throwable) {
            false
        }
        if (!audioOk) {
            return fail("Não consegui preparar o áudio da transmissão.")
        }
        // Continua enviando o quadro parado durante a espera/pausa
        try { s.getGlInterface().setForceRender(true, FPS) } catch (_: Throwable) {}
        try { s.getStreamClient().setReTries(MAX_RETRIES) } catch (_: Throwable) {}

        StreamState.message = "Conectando ao servidor…"
        try {
            s.startStream(url)
        } catch (e: Throwable) {
            return fail("Erro ao iniciar a transmissão: ${e.message}")
        }
        StreamState.stream = s
        main.removeCallbacks(ticker)
        main.post(ticker)
    }

    /** Resolução da transmissão: a do vídeo, limitada a 1080p e com números pares. */
    private fun streamSize(srcW: Int, srcH: Int): Pair<Int, Int> {
        if (srcW <= 0 || srcH <= 0) return 1280 to 720
        val landscape = srcW >= srcH
        val maxW = if (landscape) 1920 else 1080
        val maxH = if (landscape) 1080 else 1920
        val scale = minOf(1.0, minOf(maxW.toDouble() / srcW, maxH.toDouble() / srcH))
        var w = (srcW * scale).toInt()
        var h = (srcH * scale).toInt()
        w -= w % 2
        h -= h % 2
        return w.coerceAtLeast(2) to h.coerceAtLeast(2)
    }

    // ------------------------------------------------------------------
    // Play / pausa
    // ------------------------------------------------------------------
    private fun doPlay() {
        val c = clock ?: return
        if (!StreamState.isActive) return
        c.play()
        StreamState.message = "Vídeo rodando."
        updateNotification()
    }

    private fun doPause() {
        val c = clock ?: return
        c.pause()
        StreamState.message = "Vídeo pausado. A transmissão continua no ar com a imagem parada."
        updateNotification()
    }

    private fun doRestart(playAfter: Boolean) {
        val c = clock ?: return
        if (!StreamState.isActive) return
        c.pause()
        c.seekTo(0)
        videoSource?.requestSeek(0)
        audioSource?.requestSeek(0)
        if (playAfter) {
            StreamState.message = "Vídeo reiniciado do começo."
            // Espera o leitor voltar ao começo antes de soltar o play
            main.postDelayed({ doPlay() }, 400)
        } else {
            StreamState.message = "Vídeo voltou para o começo e está parado. Toque em DAR PLAY quando quiser."
        }
        updateNotification()
    }

    private fun onVideoEnded() {
        if (StreamState.loop) return
        // Dá 2 s para os últimos quadros saírem antes de encerrar
        main.postDelayed({
            finish(StreamState.Status.FINISHED, "Vídeo terminou. Transmissão finalizada.")
        }, 2000)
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
        StreamState.lastPositionMs = StreamState.positionMs()
        StreamState.stream = null
        clock?.pause()
        try {
            stream?.let { if (it.isOnPreview) it.stopPreview() }
        } catch (_: Throwable) {
        }
        try {
            stream?.let { if (it.isStreaming) it.stopStream() }
        } catch (_: Throwable) {
        }
        try { stream?.release() } catch (_: Throwable) {}
        stream = null
        clock = null
        videoSource = null
        audioSource = null
        StreamState.clock = null
        releaseLocks()
        StreamState.status = status
        StreamState.message = msg
        StreamState.bitrateBps = 0L
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (!finishing && stream != null) finish(StreamState.Status.IDLE, "Transmissão encerrada.")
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
        if (StreamState.liveSinceMs == 0L) StreamState.liveSinceMs = System.currentTimeMillis()
        if (autoPlay && !autoPlayDone) {
            autoPlayDone = true
            main.post { doPlay() }
        } else {
            StreamState.message = when {
                StreamState.reconnects > 0 -> "Reconectado (${StreamState.reconnects}x)."
                StreamState.isPlaying -> "Vídeo rodando."
                else -> "No ar, mostrando o primeiro quadro. Toque em DAR PLAY quando quiser começar."
            }
        }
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
            StreamState.Status.LIVE ->
                if (s.isPlaying) "AO VIVO • ${s.platform}" else "NO AR (vídeo parado) • ${s.platform}"
            StreamState.Status.RECONNECTING -> "Reconectando… • ${s.platform}"
            else -> "Conectando… • ${s.platform}"
        }
        val pos = StreamState.format(s.positionMs())
        val rem = s.remainingMs()
        val text = if (s.durationMs > 0 && !s.loop)
            "$pos / ${StreamState.format(s.durationMs)} • faltam ${StreamState.format(rem)}"
        else pos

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
        val b = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_live)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
        if (s.status == StreamState.Status.LIVE || s.status == StreamState.Status.RECONNECTING) {
            b.addAction(0, if (s.isPlaying) "Pausar" else "Dar play", playPauseIntent)
        }
        b.addAction(0, "Encerrar", stopIntent)
        return b.build()
    }

    private fun updateNotification() {
        if (finishing) return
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
