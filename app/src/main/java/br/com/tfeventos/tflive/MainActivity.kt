package br.com.tfeventos.tflive

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    companion object {
        private const val P_YOUTUBE = "YouTube"
        private const val P_VIMEO = "Vimeo"
        private const val P_ZOOM = "Zoom"
        private const val P_OTHER = "Outro"
        private const val YOUTUBE_URL = "rtmp://a.rtmp.youtube.com/live2"
        private const val AUDIO_KBPS = 160
    }

    private enum class NetLevel { NONE, BAD, GOOD, GREAT }

    private lateinit var prefs: SharedPreferences

    // Monitor
    private lateinit var previewFrame: FrameLayout
    private lateinit var previewTexture: TextureView
    private lateinit var ivThumb: ImageView
    private lateinit var tvPreviewEmpty: TextView
    private lateinit var tvPreviewBadge: TextView
    private lateinit var dot: View
    private lateinit var tvStatus: TextView
    private lateinit var tvTime: TextView
    private lateinit var progress: ProgressBar
    private lateinit var tvRemaining: TextView
    private lateinit var tvLive: TextView
    private lateinit var netDot: View
    private lateinit var tvNet: TextView
    private lateinit var tvNetDetail: TextView
    private lateinit var tvMessage: TextView

    // Controles
    private lateinit var btnPlay: MaterialButton
    private lateinit var btnRestart: MaterialButton
    private lateinit var btnMonitor: MaterialButton
    private lateinit var tvMonitorHint: TextView
    private lateinit var btnGo: MaterialButton
    private lateinit var btnSyncMinus: MaterialButton
    private lateinit var btnSyncPlus: MaterialButton
    private lateinit var tvSync: TextView

    // Configuração
    private lateinit var btnGallery: MaterialButton
    private lateinit var btnFiles: MaterialButton
    private lateinit var tvVideo: TextView
    private lateinit var tgPlatform: MaterialButtonToggleGroup
    private lateinit var tilUrl: TextInputLayout
    private lateinit var tilKey: TextInputLayout
    private lateinit var etUrl: TextInputEditText
    private lateinit var etKey: TextInputEditText
    private lateinit var tvPlatformHint: TextView
    private lateinit var tgBitrate: MaterialButtonToggleGroup
    private lateinit var tvBitrateHint: TextView
    private lateinit var swLoop: MaterialSwitch
    private lateinit var swAutoPlay: MaterialSwitch
    private lateinit var btnBattery: MaterialButton

    private var videoUri: Uri? = null
    private var videoDurationMs = 0L
    private var videoShortSide = 0
    private var videoW = 0          // largura de exibição (já considerando rotação)
    private var videoH = 0
    private var platform = P_YOUTUBE

    // Prévia
    private var thumbBitmap: Bitmap? = null
    private var thumbToken = 0
    private var previewMode = -1    // 0 = vazio, 1 = miniatura, 2 = player
    private var textureReady = false
    private var resumed = false
    private var previewSurface: Surface? = null   // entregue ao Engine enquanto a tela está ativa

    // Medidor de internet
    private val netHistory = ArrayDeque<Int>()
    private val dropWindow = ArrayDeque<Long>()

    private val clockFormat = SimpleDateFormat("HH:mm", Locale.getDefault())

    private val ui = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            render()
            ui.postDelayed(this, 500)
        }
    }

    // Galeria (seletor de fotos e vídeos do Android)
    private val pickFromGallery =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) setVideo(uri, fromPicker = true)
        }

    // Arquivos do aparelho (Downloads, pastas, cartão SD, Drive…)
    private val pickFromFiles =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) setVideo(uri, fromPicker = true)
        }

    private val askNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    // ------------------------------------------------------------------
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("tflive", Context.MODE_PRIVATE)

        previewFrame = findViewById(R.id.previewFrame)
        previewTexture = findViewById(R.id.previewTexture)
        ivThumb = findViewById(R.id.ivThumb)
        tvPreviewEmpty = findViewById(R.id.tvPreviewEmpty)
        tvPreviewBadge = findViewById(R.id.tvPreviewBadge)
        dot = findViewById(R.id.dot)
        tvStatus = findViewById(R.id.tvStatus)
        tvTime = findViewById(R.id.tvTime)
        progress = findViewById(R.id.progress)
        tvRemaining = findViewById(R.id.tvRemaining)
        tvLive = findViewById(R.id.tvLive)
        netDot = findViewById(R.id.netDot)
        tvNet = findViewById(R.id.tvNet)
        tvNetDetail = findViewById(R.id.tvNetDetail)
        tvMessage = findViewById(R.id.tvMessage)
        btnPlay = findViewById(R.id.btnPlay)
        btnRestart = findViewById(R.id.btnRestart)
        btnMonitor = findViewById(R.id.btnMonitor)
        tvMonitorHint = findViewById(R.id.tvMonitorHint)
        btnGo = findViewById(R.id.btnGo)
        btnSyncMinus = findViewById(R.id.btnSyncMinus)
        btnSyncPlus = findViewById(R.id.btnSyncPlus)
        tvSync = findViewById(R.id.tvSync)
        btnGallery = findViewById(R.id.btnGallery)
        btnFiles = findViewById(R.id.btnFiles)
        tvVideo = findViewById(R.id.tvVideo)
        tgPlatform = findViewById(R.id.tgPlatform)
        tilUrl = findViewById(R.id.tilUrl)
        tilKey = findViewById(R.id.tilKey)
        etUrl = findViewById(R.id.etUrl)
        etKey = findViewById(R.id.etKey)
        tvPlatformHint = findViewById(R.id.tvPlatformHint)
        tgBitrate = findViewById(R.id.tgBitrate)
        tvBitrateHint = findViewById(R.id.tvBitrateHint)
        swLoop = findViewById(R.id.swLoop)
        swAutoPlay = findViewById(R.id.swAutoPlay)
        btnBattery = findViewById(R.id.btnBattery)

        // Prévia sempre em 16:9
        previewFrame.post {
            val lp = previewFrame.layoutParams
            lp.height = previewFrame.width * 9 / 16
            previewFrame.layoutParams = lp
        }
        previewTexture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                textureReady = true
                previewMode = -1
                attachPreview()
                render()
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                detachPreview()
                attachPreview()
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                detachPreview()
                textureReady = false
                previewMode = -1
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }

        // Vídeo
        btnGallery.setOnClickListener {
            if (StreamState.isActive) return@setOnClickListener
            pickFromGallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
        }
        btnFiles.setOnClickListener {
            if (StreamState.isActive) return@setOnClickListener
            try {
                pickFromFiles.launch(arrayOf("video/*"))
            } catch (_: Exception) {
                toast("Não encontrei o gerenciador de arquivos do aparelho.")
            }
        }

        // Plataforma
        platform = prefs.getString("platform", P_YOUTUBE) ?: P_YOUTUBE
        tgPlatform.check(idForPlatform(platform))
        loadPlatformFields(platform)
        tgPlatform.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val newPlatform = platformForId(checkedId)
            if (newPlatform == platform) return@addOnButtonCheckedListener
            savePlatformFields(platform)
            platform = newPlatform
            prefs.edit().putString("platform", platform).apply()
            loadPlatformFields(platform)
        }

        // Bitrate
        tgBitrate.check(idForBitrate(prefs.getString("bitrate", "auto") ?: "auto"))
        tgBitrate.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.edit().putString("bitrate", bitrateKeyForId(checkedId)).apply()
            updateBitrateHint()
        }

        // Opções
        swLoop.isChecked = prefs.getBoolean("loop", false)
        StreamState.loop = swLoop.isChecked
        swLoop.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("loop", checked).apply()
            Engine.setLoop(checked)
        }
        swAutoPlay.isChecked = prefs.getBoolean("autoplay", false)
        swAutoPlay.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("autoplay", checked).apply()
        }

        // Sincronia do áudio (vale na hora, inclusive ao vivo)
        StreamState.audioOffsetMs = prefs.getInt("audio_offset_ms", 80)
        btnSyncMinus.setOnClickListener { changeSync(-20) }
        btnSyncPlus.setOnClickListener { changeSync(+20) }
        updateSyncLabel()

        btnGo.setOnClickListener { onGoClicked() }
        btnPlay.setOnClickListener { onPlayClicked() }
        btnRestart.setOnClickListener { onRestartClicked() }
        btnMonitor.setOnClickListener { onMonitorClicked() }
        volumeControlStream = AudioManager.STREAM_MUSIC
        btnBattery.setOnClickListener { openBatterySettings() }

        // Último vídeo usado
        prefs.getString("video_uri", null)?.let { setVideo(Uri.parse(it), fromPicker = false) }
        updateBitrateHint()

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onStart() {
        super.onStart()
        Engine.setUiVisible(true)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        previewMode = -1
        attachPreview()
        ui.removeCallbacks(tick)
        ui.post(tick)
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        ui.removeCallbacks(tick)
        detachPreview()
        previewMode = -1
        savePlatformFields(platform)
    }

    override fun onStop() {
        super.onStop()
        // Saiu do app sem transmitir: o vídeo pausa e o som do monitor para.
        // (Girar a tela não conta.)
        if (!isChangingConfigurations) Engine.setUiVisible(false)
    }

    override fun onDestroy() {
        super.onDestroy()
        // Fechou o app sem transmissão: solta o vídeo
        if (isFinishing && !StreamState.isActive) Engine.release()
    }

    // ------------------------------------------------------------------
    // Vídeo
    // ------------------------------------------------------------------
    private fun setVideo(uri: Uri, fromPicker: Boolean) {
        if (fromPicker) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {
            }
        }
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(this, uri)
            val hasVideo = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
            if (!hasVideo) throw IllegalStateException("sem vídeo")
            val dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val vertical = rot == 90 || rot == 270

            videoUri = uri
            videoDurationMs = dur
            videoShortSide = minOf(w, h)
            videoW = if (vertical) h else w
            videoH = if (vertical) w else h

            val sb = StringBuilder()
            sb.append(displayName(uri)).append('\n')
            sb.append("${videoW}×${videoH} • duração ${StreamState.format(dur)}")
            if (videoShortSide > 1080) {
                sb.append("\n⚠ Vídeo acima de 1080p: vai ser transmitido em 1080p. Se o celular engasgar, exporte em 1080p.")
            }
            if (vertical) {
                sb.append("\n⚠ Vídeo gravado na vertical: faça um teste antes da live oficial.")
            }
            tvVideo.text = sb.toString()
            tvVideo.setTextColor(getColor(R.color.white))
            prefs.edit().putString("video_uri", uri.toString()).apply()
            loadThumbnail(uri)
            // Carrega no player (play/pausa e áudio funcionam antes de transmitir)
            val err = Engine.load(this, uri, dur, videoW, videoH, chosenBitrateKbps(), swLoop.isChecked)
            if (err != null) {
                StreamState.message = err
                if (fromPicker) toast(err)
            } else if (fromPicker) {
                StreamState.message = "Vídeo carregado. Dê play para conferir antes de transmitir."
            }
            previewMode = -1
        } catch (e: Exception) {
            if (!StreamState.isActive) Engine.release()
            videoUri = null
            videoDurationMs = 0L
            videoShortSide = 0
            videoW = 0
            videoH = 0
            thumbBitmap = null
            previewMode = -1
            tvVideo.text = "Nenhum vídeo escolhido"
            tvVideo.setTextColor(getColor(R.color.muted))
            prefs.edit().remove("video_uri").apply()
            if (fromPicker) toast("Não consegui ler esse vídeo. Tente outro arquivo.")
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
        updateBitrateHint()
    }

    /** Gera a miniatura do vídeo (quadro de 1 s) em segundo plano. */
    private fun loadThumbnail(uri: Uri) {
        val token = ++thumbToken
        Thread {
            var bmp: Bitmap? = null
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(this, uri)
                val frame = r.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: r.getFrameAtTime(0)
                if (frame != null) {
                    val maxW = 960
                    bmp = if (frame.width > maxW)
                        Bitmap.createScaledBitmap(frame, maxW, frame.height * maxW / frame.width, true)
                    else frame
                }
            } catch (_: Exception) {
            } finally {
                try { r.release() } catch (_: Exception) {}
            }
            runOnUiThread {
                if (token == thumbToken) {
                    thumbBitmap = bmp
                    previewMode = -1
                    render()
                }
            }
        }.start()
    }

    private fun displayName(uri: Uri): String {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } catch (_: Exception) {
            null
        } ?: "vídeo"
    }

    // ------------------------------------------------------------------
    // Prévia (miniatura do arquivo ou o que está saindo ao vivo)
    // ------------------------------------------------------------------
    private fun updatePreview() {
        val playerOn = StreamState.isLoaded && previewSurface != null && StreamState.stream?.isOnPreview == true
        val mode = when {
            playerOn -> 2
            thumbBitmap != null && videoUri != null -> 1
            else -> 0
        }
        if (mode == 2) {
            tvPreviewBadge.text = if (StreamState.isActive) "SAINDO NA TRANSMISSÃO" else "PRÉVIA • FORA DO AR"
        }
        if (mode == previewMode) return
        previewMode = mode
        when (mode) {
            2 -> {
                ivThumb.visibility = View.GONE
                tvPreviewEmpty.visibility = View.GONE
                tvPreviewBadge.visibility = View.VISIBLE
            }
            1 -> {
                ivThumb.visibility = View.VISIBLE
                ivThumb.setImageBitmap(thumbBitmap)
                tvPreviewEmpty.visibility = View.GONE
                tvPreviewBadge.visibility = View.VISIBLE
                tvPreviewBadge.text = "PRÉVIA DO ARQUIVO"
            }
            else -> {
                ivThumb.visibility = View.VISIBLE
                ivThumb.setImageDrawable(null)
                tvPreviewEmpty.visibility = View.VISIBLE
                tvPreviewBadge.visibility = View.GONE
            }
        }
    }

    /** Entrega a tela de prévia para o player (quando a tela está ativa). */
    private fun attachPreview() {
        if (previewSurface != null || !resumed || !textureReady) return
        val tex = previewTexture.surfaceTexture ?: return
        val w = previewTexture.width
        val h = previewTexture.height
        if (w <= 0 || h <= 0) return
        val surf = Surface(tex)
        previewSurface = surf
        Engine.setPreview(surf, w, h)
        previewMode = -1
    }

    private fun detachPreview() {
        val surf = previewSurface ?: return
        previewSurface = null
        Engine.setPreview(null, 0, 0)
        try { surf.release() } catch (_: Throwable) {}
        previewMode = -1
    }

    // ------------------------------------------------------------------
    // Plataforma
    // ------------------------------------------------------------------
    private fun idForPlatform(p: String) = when (p) {
        P_VIMEO -> R.id.btnVimeo
        P_ZOOM -> R.id.btnZoom
        P_OTHER -> R.id.btnOther
        else -> R.id.btnYouTube
    }

    private fun platformForId(id: Int) = when (id) {
        R.id.btnVimeo -> P_VIMEO
        R.id.btnZoom -> P_ZOOM
        R.id.btnOther -> P_OTHER
        else -> P_YOUTUBE
    }

    private fun loadPlatformFields(p: String) {
        var url = prefs.getString("url_$p", "") ?: ""
        if (url.isEmpty() && p == P_YOUTUBE) url = YOUTUBE_URL
        etUrl.setText(url)
        etKey.setText(prefs.getString("key_$p", "") ?: "")
        tilUrl.error = null
        tilKey.error = null
        tvPlatformHint.text = when (p) {
            P_YOUTUBE -> "No YouTube Studio: Criar → Transmitir ao vivo → copie a chave de transmissão. A URL já vem preenchida."
            P_VIMEO -> "No evento do Vimeo, escolha usar encoder externo e copie a URL RTMPS e a stream key do painel Stream."
            P_ZOOM -> "Só funciona em Webinar, Zoom Events ou Sessions com \"Incoming livestream (RTMP)\" ativado. Copie a URL e a key geradas pelo Zoom. Reunião comum não recebe RTMP."
            else -> "Cole a URL do servidor. Se a key já estiver dentro da URL, deixe o campo da key vazio."
        }
    }

    private fun savePlatformFields(p: String) {
        prefs.edit()
            .putString("url_$p", etUrl.text?.toString()?.trim() ?: "")
            .putString("key_$p", etKey.text?.toString()?.trim() ?: "")
            .apply()
    }

    // ------------------------------------------------------------------
    // Bitrate
    // ------------------------------------------------------------------
    private fun idForBitrate(key: String) = when (key) {
        "2500" -> R.id.btnBr25
        "3500" -> R.id.btnBr35
        "4500" -> R.id.btnBr45
        "6000" -> R.id.btnBr6
        else -> R.id.btnBrAuto
    }

    private fun bitrateKeyForId(id: Int) = when (id) {
        R.id.btnBr25 -> "2500"
        R.id.btnBr35 -> "3500"
        R.id.btnBr45 -> "4500"
        R.id.btnBr6 -> "6000"
        else -> "auto"
    }

    private fun chosenBitrateKbps(): Int {
        return when (bitrateKeyForId(tgBitrate.checkedButtonId)) {
            "2500" -> 2500
            "3500" -> 3500
            "4500" -> 4500
            "6000" -> 6000
            else -> when {
                videoShortSide >= 1080 -> 4500
                videoShortSide >= 720 -> 2500
                videoShortSide > 0 -> 1500
                else -> 4500
            }
        }
    }

    private fun updateBitrateHint() {
        val kbps = chosenBitrateKbps()
        val mbps = "%.1f".format(kbps / 1000.0).replace('.', ',')
        val auto = bitrateKeyForId(tgBitrate.checkedButtonId) == "auto"
        tvBitrateHint.text = if (auto)
            "Automático: $mbps Mbps para esse vídeo. Sua internet precisa de pelo menos o dobro de upload."
        else
            "$mbps Mbps. Sua internet precisa de pelo menos o dobro de upload."
    }

    // ------------------------------------------------------------------
    // Sincronia
    // ------------------------------------------------------------------
    private fun changeSync(deltaMs: Int) {
        val v = (StreamState.audioOffsetMs + deltaMs).coerceIn(-500, 1000)
        StreamState.audioOffsetMs = v
        prefs.edit().putInt("audio_offset_ms", v).apply()
        updateSyncLabel()
    }

    private fun updateSyncLabel() {
        val v = StreamState.audioOffsetMs
        tvSync.text = if (v >= 0) "áudio +$v ms" else "áudio $v ms"
    }

    // ------------------------------------------------------------------
    // Iniciar / play / reiniciar / encerrar
    // ------------------------------------------------------------------
    private fun onGoClicked() {
        if (StreamState.isActive) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Encerrar a transmissão?")
                .setMessage("A live vai sair do ar agora.")
                .setPositiveButton("Encerrar") { _, _ -> StreamService.stop(this) }
                .setNegativeButton("Continuar no ar", null)
                .show()
            return
        }

        val uri = videoUri
        if (uri == null) {
            toast("Escolha um vídeo primeiro.")
            return
        }
        val url = etUrl.text?.toString()?.trim().orEmpty()
        val key = etKey.text?.toString()?.trim().orEmpty()

        tilUrl.error = null
        tilKey.error = null
        if (!url.startsWith("rtmp://", true) && !url.startsWith("rtmps://", true)) {
            tilUrl.error = "A URL precisa começar com rtmp:// ou rtmps://"
            return
        }
        if (key.isEmpty() && platform != P_OTHER) {
            tilKey.error = "Cole a stream key"
            return
        }
        savePlatformFields(platform)

        val full = when {
            key.isEmpty() -> url
            url.trimEnd('/').endsWith("/$key") -> url
            else -> url.trimEnd('/') + "/" + key
        }

        if (!StreamState.isLoaded) {
            val err = Engine.load(this, uri, videoDurationMs, videoW, videoH, chosenBitrateKbps(), swLoop.isChecked)
            if (err != null) {
                toast(err)
                return
            }
            attachPreview()
        }
        StreamState.resetTransmission()
        StreamState.status = StreamState.Status.CONNECTING
        StreamState.message = "Preparando…"
        StreamService.start(this, full, chosenBitrateKbps(), platform, swAutoPlay.isChecked)
        render()
    }

    private fun onPlayClicked() {
        if (!StreamState.isLoaded) return
        if (StreamState.isPlaying) Engine.pause() else Engine.play()
        render()
    }

    private fun onRestartClicked() {
        if (!StreamState.isLoaded) return
        val msg = if (StreamState.isActive)
            "A transmissão continua no ar. O vídeo volta para 00:00:00."
        else "O vídeo volta para 00:00:00 (você está fora do ar)."
        MaterialAlertDialogBuilder(this)
            .setTitle("Reiniciar o vídeo do começo?")
            .setMessage(msg)
            .setPositiveButton("Reiniciar e dar play") { _, _ ->
                Engine.restart(true)
                ui.postDelayed({ render() }, 150)
            }
            .setNeutralButton("Voltar ao início parado") { _, _ ->
                Engine.restart(false)
                ui.postDelayed({ render() }, 150)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    /** Liga/desliga o som no celular. O áudio da transmissão não muda. */
    private fun onMonitorClicked() {
        if (!StreamState.isLoaded) return
        Engine.setMonitor(!StreamState.monitorOn)
        render()
    }

    // ------------------------------------------------------------------
    // Internet: verde ótima, amarela boa, vermelha ruim, cinza sem conexão
    // ------------------------------------------------------------------
    private fun evaluateNet(): Pair<NetLevel, String> {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork
        val caps = if (network != null) cm.getNetworkCapabilities(network) else null
        if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            netHistory.clear()
            return NetLevel.NONE to "Celular sem conexão de rede"
        }
        val type = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "dados móveis"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "cabo"
            else -> "rede"
        }
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
            netHistory.clear()
            return NetLevel.NONE to "Conectado no $type, mas sem acesso à internet"
        }

        val s = StreamState
        if (s.status == StreamState.Status.RECONNECTING) {
            return NetLevel.BAD to "A conexão com o servidor caiu, reconectando ($type)"
        }
        val st = s.stream
        if (s.status == StreamState.Status.LIVE && st != null) {
            try {
                // Medição real: quanto da fila de envio está ocupada e quadros descartados
                val client = st.getStreamClient()
                val size = client.getCacheSize()
                val items = client.getItemsInCache()
                val pct = if (size > 0) items * 100 / size else 0
                val dropped = client.getDroppedVideoFrames()
                dropWindow.addLast(dropped)
                while (dropWindow.size > 10) dropWindow.removeFirst()   // ~5 s
                val recentDrops = dropped - dropWindow.first()
                val severity = when {
                    pct >= 50 || recentDrops >= 15 -> 2
                    pct >= 15 || recentDrops > 0 -> 1
                    else -> 0
                }
                netHistory.addLast(severity)
                while (netHistory.size > 6) netHistory.removeFirst()     // pior dos últimos ~3 s
                val level = when (netHistory.maxOrNull() ?: 0) {
                    0 -> NetLevel.GREAT
                    1 -> NetLevel.GOOD
                    else -> NetLevel.BAD
                }
                return level to "Medido na transmissão • fila de envio $pct% • $type"
            } catch (_: Throwable) {
            }
        }

        // Fora da live: estimativa do próprio Android
        netHistory.clear()
        dropWindow.clear()
        val upKbps = caps.linkUpstreamBandwidthKbps
        val needKbps = chosenBitrateKbps() + AUDIO_KBPS
        if (upKbps <= 0) return NetLevel.GOOD to "$type conectado (o Android não informou a velocidade)"
        val up = "%.1f".format(upKbps / 1000.0).replace('.', ',')
        val level = when {
            upKbps >= needKbps * 2 -> NetLevel.GREAT
            upKbps >= needKbps * 6 / 5 -> NetLevel.GOOD
            else -> NetLevel.BAD
        }
        return level to "Estimativa do Android: ~$up Mbps de upload • $type"
    }

    private fun renderNet() {
        val (level, detail) = evaluateNet()
        val (label, colorRes) = when (level) {
            NetLevel.GREAT -> "Internet: ótima" to R.color.net_great
            NetLevel.GOOD -> "Internet: boa" to R.color.net_good
            NetLevel.BAD -> "Internet: ruim" to R.color.net_bad
            NetLevel.NONE -> "Internet: sem conexão" to R.color.net_none
        }
        tvNet.text = label
        netDot.backgroundTintList = ColorStateList.valueOf(getColor(colorRes))
        tvNetDetail.text = detail
    }

    // ------------------------------------------------------------------
    // Tela de status
    // ------------------------------------------------------------------
    private fun render() {
        val s = StreamState
        val playing = s.isPlaying
        val pos = s.positionMs()
        val player = when {
            !s.isLoaded -> "escolha um vídeo"
            playing -> "vídeo rodando"
            s.atEnd() -> "vídeo no fim"
            pos == 0L -> "vídeo no início"
            else -> "vídeo pausado"
        }
        val offAir = "FORA DO AR • $player"
        val (label, colorRes) = when (s.status) {
            StreamState.Status.IDLE -> offAir to R.color.st_idle
            StreamState.Status.CONNECTING -> "Conectando…" to R.color.st_connecting
            StreamState.Status.LIVE ->
                if (playing) "AO VIVO • vídeo rodando" to R.color.st_live
                else if (pos == 0L) "NO AR • aguardando play" to R.color.st_connecting
                else "NO AR • vídeo pausado" to R.color.st_connecting
            StreamState.Status.RECONNECTING -> "Reconectando…" to R.color.st_connecting
            StreamState.Status.FINISHED -> "Live finalizada • $player" to R.color.st_ok
            StreamState.Status.ERROR -> "Erro na live • $player" to R.color.tf_red
        }
        tvStatus.text = label
        dot.backgroundTintList = ColorStateList.valueOf(getColor(colorRes))
        dot.alpha = if (s.status == StreamState.Status.LIVE && playing &&
            (System.currentTimeMillis() / 500) % 2 == 0L) 0.25f else 1f

        // Tempo: já rodou / total, quanto falta e horário previsto de término
        val dur = if (s.isLoaded) s.durationMs else videoDurationMs
        tvTime.text = if (dur > 0) "${StreamState.format(pos)} / ${StreamState.format(dur)}"
        else StreamState.format(pos)
        progress.progress = if (dur > 0) ((pos * 1000) / dur).toInt().coerceIn(0, 1000) else 0

        val rem = if (dur > 0) (dur - pos).coerceAtLeast(0) else -1L
        tvRemaining.text = when {
            s.isLoaded && s.loop -> "Em loop: sem horário de término"
            rem < 0 -> ""
            playing -> {
                val endAt = clockFormat.format(Date(System.currentTimeMillis() + rem))
                "Faltam ${StreamState.format(rem)} • termina ~$endAt"
            }
            s.isLoaded -> "Faltam ${StreamState.format(rem)} • parado"
            else -> ""
        }

        tvLive.text = if (s.isActive) {
            val parts = mutableListOf<String>()
            if (s.liveSinceMs > 0) parts.add("No ar há ${StreamState.format(s.liveForMs())}")
            if (s.bitrateBps > 0) parts.add("enviando ${"%.1f".format(s.bitrateBps / 1_000_000.0).replace('.', ',')} Mbps")
            parts.joinToString(" • ")
        } else ""
        tvMessage.text = s.message

        renderNet()
        updatePreview()

        // Botões
        val active = s.isActive
        val loaded = s.isLoaded
        val vis = if (loaded) View.VISIBLE else View.GONE
        btnPlay.visibility = vis
        findViewById<View>(R.id.rowPlayer).visibility = vis
        tvMonitorHint.visibility = vis
        btnPlay.isEnabled = loaded
        btnRestart.isEnabled = loaded && pos > 0
        if (playing) {
            btnPlay.text = "⏸  PAUSAR VÍDEO"
            btnPlay.backgroundTintList = ColorStateList.valueOf(getColor(R.color.st_connecting))
        } else {
            btnPlay.text = when {
                s.atEnd() -> "▶  DAR PLAY DE NOVO (do começo)"
                pos == 0L -> "▶  DAR PLAY NO VÍDEO"
                else -> "▶  CONTINUAR VÍDEO"
            }
            btnPlay.backgroundTintList = ColorStateList.valueOf(getColor(R.color.st_ok))
        }
        if (s.monitorOn) {
            btnMonitor.text = "🎧  OUVINDO"
            btnMonitor.backgroundTintList = ColorStateList.valueOf(getColor(R.color.monitor_on))
            btnMonitor.strokeWidth = 0
        } else {
            btnMonitor.text = "🎧  OUVIR ÁUDIO"
            btnMonitor.backgroundTintList = ColorStateList.valueOf(getColor(android.R.color.transparent))
            btnMonitor.strokeWidth = (1 * resources.displayMetrics.density).toInt()
        }
        tvMonitorHint.text = if (s.monitorOn)
            "Som tocando no celular/fone para você conferir. Toque em OUVINDO para desligar. O áudio da transmissão não muda."
        else
            "OUVIR toca o áudio do vídeo no celular/fone só para você. Ligar ou desligar não muda o áudio da transmissão."
        if (active) {
            btnGo.text = "ENCERRAR TRANSMISSÃO"
            btnGo.backgroundTintList = ColorStateList.valueOf(getColor(R.color.st_idle))
        } else {
            btnGo.text = "INICIAR TRANSMISSÃO"
            btnGo.backgroundTintList = ColorStateList.valueOf(getColor(R.color.tf_red))
        }
        setInputsEnabled(!active)
    }

    private fun setInputsEnabled(enabled: Boolean) {
        btnGallery.isEnabled = enabled
        btnFiles.isEnabled = enabled
        for (i in 0 until tgPlatform.childCount) tgPlatform.getChildAt(i).isEnabled = enabled
        for (i in 0 until tgBitrate.childCount) tgBitrate.getChildAt(i).isEnabled = enabled
        etUrl.isEnabled = enabled
        etKey.isEnabled = enabled
        swLoop.isEnabled = enabled
        swAutoPlay.isEnabled = enabled
    }

    // ------------------------------------------------------------------
    // Bateria
    // ------------------------------------------------------------------
    private fun openBatterySettings() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            toast("Já está liberado. O app pode rodar em segundo plano.")
            return
        }
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:$packageName"))
            )
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                toast("Abra Configurações → Apps → TF Live → Bateria → Sem restrições.")
            }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
