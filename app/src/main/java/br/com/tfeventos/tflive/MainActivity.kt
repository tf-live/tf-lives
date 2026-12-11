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
        private const val MAX_TIMES = 99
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
    private lateinit var tvNowLabel: TextView
    private lateinit var tvTime: TextView
    private lateinit var progress: ProgressBar
    private lateinit var tvRemaining: TextView
    private lateinit var tvProgram: TextView
    private lateinit var tvLive: TextView
    private lateinit var netDot: View
    private lateinit var tvNet: TextView
    private lateinit var tvNetDetail: TextView
    private lateinit var tvMessage: TextView

    // Controles
    private lateinit var btnPlay: MaterialButton
    private lateinit var rowPlayer: View
    private lateinit var btnRestart: MaterialButton
    private lateinit var btnNext: MaterialButton
    private lateinit var btnMonitor: MaterialButton
    private lateinit var tvMonitorHint: TextView
    private lateinit var btnGo: MaterialButton
    private lateinit var btnSyncMinus: MaterialButton
    private lateinit var btnSyncPlus: MaterialButton
    private lateinit var tvSync: TextView

    // Configuração
    private lateinit var slotUis: List<SlotUi>
    private lateinit var tgPlatform: MaterialButtonToggleGroup
    private lateinit var tilUrl: TextInputLayout
    private lateinit var tilKey: TextInputLayout
    private lateinit var etUrl: TextInputEditText
    private lateinit var etKey: TextInputEditText
    private lateinit var tvPlatformHint: TextView
    private lateinit var tgBitrate: MaterialButtonToggleGroup
    private lateinit var tvBitrateHint: TextView
    private lateinit var swAutoPlay: MaterialSwitch
    private lateinit var btnBattery: MaterialButton

    private var platform = P_YOUTUBE

    // Prévia
    private var thumbBitmap: Bitmap? = null
    private var thumbUri: Uri? = null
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

    /** Os controles de um espaço de vídeo (Abertura, Principal, Encerramento). */
    private inner class SlotUi(val index: Int, val root: View) {
        val title: TextView = root.findViewById(R.id.slotTitle)
        val badge: TextView = root.findViewById(R.id.slotBadge)
        val info: TextView = root.findViewById(R.id.slotInfo)
        val gallery: MaterialButton = root.findViewById(R.id.slotGallery)
        val files: MaterialButton = root.findViewById(R.id.slotFiles)
        val remove: MaterialButton = root.findViewById(R.id.slotRemove)
        val loop: MaterialSwitch = root.findViewById(R.id.slotLoop)
        val loopRow: View = root.findViewById(R.id.slotLoopRow)
        val minus: MaterialButton = root.findViewById(R.id.slotMinus)
        val times: TextView = root.findViewById(R.id.slotTimes)
        val plus: MaterialButton = root.findViewById(R.id.slotPlus)
        val infinite: MaterialButton = root.findViewById(R.id.slotInfinite)
        val loopHint: TextView = root.findViewById(R.id.slotLoopHint)
        val goto: MaterialButton = root.findViewById(R.id.slotGoto)
        var active = false
    }

    // Galeria (seletor de fotos e vídeos do Android)
    private val pickFromGallery =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) setSlotVideo(prefs.getInt("pending_slot", Program.MAIN), uri)
        }

    // Arquivos do aparelho (Downloads, pastas, cartão SD, Drive…)
    private val pickFromFiles =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) setSlotVideo(prefs.getInt("pending_slot", Program.MAIN), uri)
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
        tvNowLabel = findViewById(R.id.tvNowLabel)
        tvTime = findViewById(R.id.tvTime)
        progress = findViewById(R.id.progress)
        tvRemaining = findViewById(R.id.tvRemaining)
        tvProgram = findViewById(R.id.tvProgram)
        tvLive = findViewById(R.id.tvLive)
        netDot = findViewById(R.id.netDot)
        tvNet = findViewById(R.id.tvNet)
        tvNetDetail = findViewById(R.id.tvNetDetail)
        tvMessage = findViewById(R.id.tvMessage)
        btnPlay = findViewById(R.id.btnPlay)
        rowPlayer = findViewById(R.id.rowPlayer)
        btnRestart = findViewById(R.id.btnRestart)
        btnNext = findViewById(R.id.btnNext)
        btnMonitor = findViewById(R.id.btnMonitor)
        tvMonitorHint = findViewById(R.id.tvMonitorHint)
        btnGo = findViewById(R.id.btnGo)
        btnSyncMinus = findViewById(R.id.btnSyncMinus)
        btnSyncPlus = findViewById(R.id.btnSyncPlus)
        tvSync = findViewById(R.id.tvSync)
        tgPlatform = findViewById(R.id.tgPlatform)
        tilUrl = findViewById(R.id.tilUrl)
        tilKey = findViewById(R.id.tilKey)
        etUrl = findViewById(R.id.etUrl)
        etKey = findViewById(R.id.etKey)
        tvPlatformHint = findViewById(R.id.tvPlatformHint)
        tgBitrate = findViewById(R.id.tgBitrate)
        tvBitrateHint = findViewById(R.id.tvBitrateHint)
        swAutoPlay = findViewById(R.id.swAutoPlay)
        btnBattery = findViewById(R.id.btnBattery)
        slotUis = listOf(
            SlotUi(0, findViewById(R.id.slot0)),
            SlotUi(1, findViewById(R.id.slot1)),
            SlotUi(2, findViewById(R.id.slot2))
        )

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
        swAutoPlay.isChecked = prefs.getBoolean("autoplay", false)
        swAutoPlay.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("autoplay", checked).apply()
        }

        // Sincronia do áudio (vale na hora, inclusive ao vivo)
        StreamState.audioOffsetMs = prefs.getInt("audio_offset_v5", 0)
        btnSyncMinus.setOnClickListener { changeSync(-20) }
        btnSyncPlus.setOnClickListener { changeSync(+20) }
        updateSyncLabel()

        btnGo.setOnClickListener { onGoClicked() }
        btnPlay.setOnClickListener { onPlayClicked() }
        btnRestart.setOnClickListener { onRestartClicked() }
        btnNext.setOnClickListener { onNextClicked() }
        btnMonitor.setOnClickListener { onMonitorClicked() }
        volumeControlStream = AudioManager.STREAM_MUSIC
        btnBattery.setOnClickListener { openBatterySettings() }

        // Vídeos do programa
        migrateOldPrefs()
        restoreSlots()
        setupSlots()
        if (Program.hasAnyMedia() && !StreamState.isLoaded) {
            Engine.refresh(this, chosenBitrateKbps())?.let { StreamState.message = it }
        }
        loadThumbnail()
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
        // Fechou o app sem transmissão: solta os vídeos
        if (isFinishing && !StreamState.isActive) Engine.release()
    }

    // ------------------------------------------------------------------
    // Vídeos do programa (3 espaços)
    // ------------------------------------------------------------------

    /** Versões antigas tinham 1 vídeo só: ele vira o Principal. */
    private fun migrateOldPrefs() {
        val old = prefs.getString("video_uri", null) ?: return
        val e = prefs.edit()
        if (prefs.getString("slot1_uri", null) == null) {
            e.putString("slot1_uri", old)
            if (prefs.getBoolean("loop", false)) {
                e.putBoolean("slot1_loop", true).putBoolean("slot1_inf", true)
            }
        }
        e.remove("video_uri").remove("loop").apply()
    }

    /** Lê os vídeos e o looping salvos (se o app acabou de abrir). */
    private fun restoreSlots() {
        for (i in 0 until Program.COUNT) {
            val s = Program.slots[i]
            s.loopOn = prefs.getBoolean("slot${i}_loop", false)
            s.loopTimes = prefs.getInt("slot${i}_times", 2).coerceIn(2, MAX_TIMES)
            s.loopInfinite = prefs.getBoolean("slot${i}_inf", false)
        }
        if (Program.hasAnyMedia()) return   // app já estava rodando (ex.: girou a tela)
        for (i in 0 until Program.COUNT) {
            val u = prefs.getString("slot${i}_uri", null) ?: continue
            val m = readMedia(Uri.parse(u))
            if (m != null) Program.slots[i].media = m
            else prefs.edit().remove("slot${i}_uri").apply()
        }
    }

    private fun setupSlots() {
        for (su in slotUis) {
            val i = su.index
            val s = Program.slots[i]
            su.title.text = "${i + 1} • ${Program.titles[i].uppercase(Locale.getDefault())}" +
                if (i == Program.MAIN) "" else "  (opcional)"
            su.gallery.setOnClickListener { pickFor(i, true) }
            su.files.setOnClickListener { pickFor(i, false) }
            su.remove.setOnClickListener { onRemoveSlot(i) }
            su.loop.isChecked = s.loopOn
            su.loop.setOnCheckedChangeListener { _, checked ->
                s.loopOn = checked
                saveLoop(i)
                render()
            }
            su.minus.setOnClickListener {
                s.loopTimes = if (s.loopInfinite) s.loopTimes else (s.loopTimes - 1).coerceAtLeast(2)
                s.loopInfinite = false
                saveLoop(i)
                render()
            }
            su.plus.setOnClickListener {
                s.loopTimes = if (s.loopInfinite) s.loopTimes else (s.loopTimes + 1).coerceAtMost(MAX_TIMES)
                s.loopInfinite = false
                saveLoop(i)
                render()
            }
            su.infinite.setOnClickListener {
                s.loopInfinite = !s.loopInfinite
                saveLoop(i)
                render()
            }
            su.goto.setOnClickListener { onGotoSlot(i) }
        }
    }

    private fun saveLoop(i: Int) {
        val s = Program.slots[i]
        prefs.edit()
            .putBoolean("slot${i}_loop", s.loopOn)
            .putInt("slot${i}_times", s.loopTimes)
            .putBoolean("slot${i}_inf", s.loopInfinite)
            .apply()
    }

    private fun pickFor(slot: Int, gallery: Boolean) {
        if (StreamState.isActive && slot == StreamState.curSlot) {
            toast("Esse vídeo está no ar agora. Troque depois que ele terminar.")
            return
        }
        prefs.edit().putInt("pending_slot", slot).apply()
        if (gallery) {
            pickFromGallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
        } else {
            try {
                pickFromFiles.launch(arrayOf("video/*"))
            } catch (_: Exception) {
                toast("Não encontrei o gerenciador de arquivos do aparelho.")
            }
        }
    }

    /** Lê as informações do vídeo (duração, tamanho, áudio). null se não der para usar. */
    private fun readMedia(uri: Uri): SlotMedia? {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(this, uri)
            val hasVideo = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
            val dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (!hasVideo || dur <= 0L) {
                null
            } else {
                val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                val vertical = rot == 90 || rot == 270
                val hasAudio = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
                SlotMedia(uri, displayName(uri), dur, if (vertical) h else w, if (vertical) w else h, hasAudio)
            }
        } catch (_: Exception) {
            null
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
    }

    private fun setSlotVideo(slot: Int, uri: Uri) {
        if (slot !in 0 until Program.COUNT) return
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {
        }
        if (StreamState.isActive && slot == StreamState.curSlot) {
            toast("Esse vídeo está no ar agora. Troque depois que ele terminar.")
            return
        }
        val m = readMedia(uri)
        if (m == null) {
            toast("Não consegui ler esse vídeo. Tente outro arquivo (de preferência MP4 H.264).")
            return
        }
        Program.slots[slot].media = m
        prefs.edit().putString("slot${slot}_uri", uri.toString()).apply()
        val err = Engine.refresh(this, chosenBitrateKbps())
        if (err != null) {
            StreamState.message = err
            toast(err)
        } else {
            StreamState.message = "${Program.titles[slot]}: ${m.name} carregado." +
                if (StreamState.isActive) "" else " Dê play para conferir antes de transmitir."
        }
        Engine.onSlotChanged(slot)
        attachPreview()
        previewMode = -1
        loadThumbnail()
        updateBitrateHint()
        render()
    }

    private fun onRemoveSlot(slot: Int) {
        if (Program.slots[slot].media == null) return
        if (StreamState.isActive && slot == StreamState.curSlot) {
            toast("Esse vídeo está no ar agora. Ele não pode ser tirado.")
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Tirar o vídeo ${ofSlot(slot)}?")
            .setMessage("O espaço fica vazio e o programa pula ele.")
            .setPositiveButton("Tirar") { _, _ ->
                Program.slots[slot].media = null
                prefs.edit().remove("slot${slot}_uri").apply()
                Engine.refresh(this, chosenBitrateKbps())?.let { StreamState.message = it }
                Engine.onSlotChanged(slot)
                previewMode = -1
                loadThumbnail()
                updateBitrateHint()
                render()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun onGotoSlot(slot: Int) {
        if (Program.slots[slot].media == null || !StreamState.isLoaded) return
        val go = {
            Engine.jumpTo(slot, StreamState.isPlaying)
            StreamState.message = "Foi para: ${Program.titles[slot]}."
            ui.postDelayed({ render() }, 150)
        }
        if (StreamState.isActive) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Ir para ${withArt(slot)} agora?")
                .setMessage("O vídeo atual será cortado no ar.")
                .setPositiveButton("Ir agora") { _, _ -> go() }
                .setNegativeButton("Cancelar", null)
                .show()
        } else {
            go()
        }
    }

    /** Miniatura do primeiro vídeo do programa (aparece até o player abrir). */
    private fun loadThumbnail() {
        val first = Program.firstSlotWithMedia()
        val uri = if (first >= 0) Program.slots[first].media?.uri else null
        if (uri == thumbUri && (uri == null || thumbBitmap != null)) return
        thumbUri = uri
        val token = ++thumbToken
        if (uri == null) {
            thumbBitmap = null
            previewMode = -1
            return
        }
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
    // Prévia (miniatura do arquivo ou o que está saindo)
    // ------------------------------------------------------------------
    private fun updatePreview() {
        val playerOn = StreamState.isLoaded && previewSurface != null && StreamState.stream?.isOnPreview == true
        val mode = when {
            playerOn -> 2
            thumbBitmap != null && Program.hasAnyMedia() -> 1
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
            else -> {
                val side = Program.referenceMedia()?.shortSide ?: 0
                when {
                    side >= 1080 -> 4500
                    side >= 720 -> 2500
                    side > 0 -> 1500
                    else -> 4500
                }
            }
        }
    }

    private fun updateBitrateHint() {
        val kbps = chosenBitrateKbps()
        val mbps = "%.1f".format(kbps / 1000.0).replace('.', ',')
        val auto = bitrateKeyForId(tgBitrate.checkedButtonId) == "auto"
        tvBitrateHint.text = if (auto)
            "Automático: $mbps Mbps para o vídeo principal. Sua internet precisa de pelo menos o dobro de upload."
        else
            "$mbps Mbps. Sua internet precisa de pelo menos o dobro de upload."
    }

    // ------------------------------------------------------------------
    // Sincronia
    // ------------------------------------------------------------------
    private fun changeSync(deltaMs: Int) {
        val v = (StreamState.audioOffsetMs + deltaMs).coerceIn(-500, 1000)
        StreamState.audioOffsetMs = v
        prefs.edit().putInt("audio_offset_v5", v).apply()
        updateSyncLabel()
    }

    private fun updateSyncLabel() {
        val v = StreamState.audioOffsetMs
        tvSync.text = if (v >= 0) "áudio +$v ms" else "áudio $v ms"
    }

    // ------------------------------------------------------------------
    // Iniciar / play / reiniciar / próximo / encerrar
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

        if (!Program.hasAnyMedia()) {
            toast("Escolha pelo menos o vídeo principal.")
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
            val err = Engine.refresh(this, chosenBitrateKbps())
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
        val cur = StreamState.curSlot
        val first = Program.firstSlotWithMedia()
        val items = arrayOf<CharSequence>(
            "▶  Reiniciar ${withArt(cur)} e dar play",
            "⏸  Voltar ao início ${ofSlot(cur)} (parado)",
            "⏮  Voltar ao começo do programa: ${slotName(first)} (parado)"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(if (StreamState.isActive) "Reiniciar (a live continua no ar)" else "Reiniciar")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> Engine.restartCurrent(true)
                    1 -> Engine.restartCurrent(false)
                    else -> Engine.restartProgram(false)
                }
                ui.postDelayed({ render() }, 150)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun onNextClicked() {
        if (!StreamState.isLoaded) return
        val n = Program.nextSlotWithMedia(StreamState.curSlot)
        if (n < 0) return
        val go = {
            Engine.skipToNext()
            ui.postDelayed({ render() }, 150)
        }
        if (StreamState.isActive) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Pular para ${withArt(n)} agora?")
                .setMessage("O vídeo atual será cortado no ar.")
                .setPositiveButton("Pular") { _, _ -> go() }
                .setNegativeButton("Cancelar", null)
                .show()
        } else {
            go()
        }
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
    private fun slotName(i: Int) = Program.titles.getOrElse(i) { "vídeo" }

    /** "a Abertura" / "o Principal" / "o Encerramento" */
    private fun withArt(i: Int) = (if (i == 0) "a " else "o ") + slotName(i)

    /** "da Abertura" / "do Principal" / "do Encerramento" */
    private fun ofSlot(i: Int) = (if (i == 0) "da " else "do ") + slotName(i)

    /** "2ª de 3 vezes" / "4ª vez (looping infinito)" para o vídeo atual. */
    private fun passText(slot: Int, pass: Int): String {
        val s = Program.slots.getOrNull(slot) ?: return ""
        return when {
            s.loopOn && s.loopInfinite -> "${pass}ª vez (looping infinito)"
            s.loopOn && pass <= s.loopTimes -> "${pass}ª de ${s.loopTimes} vezes"
            pass > 1 -> "${pass}ª vez"
            else -> ""
        }
    }

    private fun render() {
        val s = StreamState
        val playing = s.isPlaying
        val loaded = s.isLoaded
        val cur = s.curSlot
        val atStart = s.atProgramStart()
        val player = when {
            !Program.hasAnyMedia() -> "escolha os vídeos"
            !loaded -> "preparando"
            s.programEnded -> "programa terminou"
            playing -> "rodando: ${slotName(cur)}"
            atStart -> "no início"
            else -> "pausado: ${slotName(cur)}"
        }
        val (label, colorRes) = when (s.status) {
            StreamState.Status.IDLE -> "FORA DO AR • $player" to R.color.st_idle
            StreamState.Status.CONNECTING -> "Conectando…" to R.color.st_connecting
            StreamState.Status.LIVE ->
                if (playing) "AO VIVO • ${slotName(cur)}" to R.color.st_live
                else if (atStart) "NO AR • aguardando play" to R.color.st_connecting
                else "NO AR • pausado" to R.color.st_connecting
            StreamState.Status.RECONNECTING -> "Reconectando…" to R.color.st_connecting
            StreamState.Status.FINISHED -> "Live finalizada • $player" to R.color.st_ok
            StreamState.Status.ERROR -> "Erro na live • $player" to R.color.tf_red
        }
        tvStatus.text = label
        dot.backgroundTintList = ColorStateList.valueOf(getColor(colorRes))
        dot.alpha = if (s.status == StreamState.Status.LIVE && playing &&
            (System.currentTimeMillis() / 500) % 2 == 0L) 0.25f else 1f

        // Vídeo atual: já rodou / duração, quanto falta, e o programa inteiro
        if (loaded && cur >= 0) {
            val pt = passText(cur, s.curPass)
            tvNowLabel.text = "Vídeo atual: ${slotName(cur)}" + if (pt.isNotEmpty()) " • $pt" else ""
            tvTime.text = "${StreamState.format(s.curPosMs)} / ${StreamState.format(s.curDurMs)}"
            progress.progress = if (s.curDurMs > 0) ((s.curPosMs * 1000) / s.curDurMs).toInt().coerceIn(0, 1000) else 0
            tvRemaining.text = "Faltam ${StreamState.format((s.curDurMs - s.curPosMs).coerceAtLeast(0))} deste vídeo"
            val rem = s.programRemainingMs
            tvProgram.text = when {
                rem < 0 -> "Programa: looping infinito ligado • sem horário de término"
                s.programEnded -> "Programa: terminou"
                playing -> "Programa: faltam ${StreamState.format(rem)} • termina ~${clockFormat.format(Date(System.currentTimeMillis() + rem))}"
                else -> "Programa: faltam ${StreamState.format(rem)} • parado"
            }
        } else {
            tvNowLabel.text = "Vídeo atual"
            tvTime.text = "00:00:00 / 00:00:00"
            progress.progress = 0
            tvRemaining.text = ""
            tvProgram.text = ""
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

        // Botões do player
        val active = s.isActive
        val vis = if (loaded) View.VISIBLE else View.GONE
        btnPlay.visibility = vis
        rowPlayer.visibility = vis
        btnMonitor.visibility = vis
        tvMonitorHint.visibility = vis
        btnPlay.isEnabled = loaded
        btnRestart.isEnabled = loaded
        val next = Program.nextSlotWithMedia(cur)
        btnNext.isEnabled = loaded && next >= 0
        btnNext.text = if (next >= 0) "${slotName(next).uppercase(Locale.getDefault())}  ⏭" else "PRÓXIMO  ⏭"
        if (playing) {
            btnPlay.text = "⏸  PAUSAR"
            btnPlay.backgroundTintList = ColorStateList.valueOf(getColor(R.color.st_connecting))
        } else {
            btnPlay.text = when {
                s.programEnded -> "▶  DAR PLAY DE NOVO (do começo)"
                atStart -> "▶  DAR PLAY"
                else -> "▶  CONTINUAR"
            }
            btnPlay.backgroundTintList = ColorStateList.valueOf(getColor(R.color.st_ok))
        }
        if (s.monitorOn) {
            btnMonitor.text = "🎧  OUVINDO (toque para desligar)"
            btnMonitor.backgroundTintList = ColorStateList.valueOf(getColor(R.color.monitor_on))
            btnMonitor.strokeWidth = 0
        } else {
            btnMonitor.text = "🎧  OUVIR ÁUDIO"
            btnMonitor.backgroundTintList = ColorStateList.valueOf(getColor(android.R.color.transparent))
            btnMonitor.strokeWidth = (1 * resources.displayMetrics.density).toInt()
        }
        tvMonitorHint.text = if (s.monitorOn)
            "Som tocando no celular/fone só para você conferir. O áudio da transmissão não muda."
        else
            "OUVIR toca o áudio no celular/fone só para você. Ligar ou desligar não muda o áudio da transmissão."
        if (active) {
            btnGo.text = "ENCERRAR TRANSMISSÃO"
            btnGo.backgroundTintList = ColorStateList.valueOf(getColor(R.color.st_idle))
        } else {
            btnGo.text = "INICIAR TRANSMISSÃO"
            btnGo.backgroundTintList = ColorStateList.valueOf(getColor(R.color.tf_red))
        }
        setInputsEnabled(!active)
        renderSlots()
    }

    private fun renderSlots() {
        val s = StreamState
        val loaded = s.isLoaded
        val cur = if (loaded) s.curSlot else -1
        val next = if (loaded) Program.nextSlotWithMedia(cur) else -1
        for (su in slotUis) {
            val i = su.index
            val sl = Program.slots[i]
            val m = sl.media
            val isCur = cur == i && m != null

            // Informações do arquivo
            if (m != null) {
                val sb = StringBuilder()
                sb.append(m.name).append('\n')
                sb.append("${m.width}×${m.height} • ${StreamState.format(m.durationMs)}")
                if (!m.hasAudio) sb.append(" • sem áudio")
                if (m.shortSide > 1080) sb.append("\n⚠ Acima de 1080p: vai sair em 1080p. Se o celular engasgar, exporte em 1080p.")
                if (m.height > m.width) sb.append("\n⚠ Vídeo na vertical: faça um teste antes da live oficial.")
                su.info.text = sb.toString()
                su.info.setTextColor(getColor(R.color.white))
            } else {
                su.info.text = if (i == Program.MAIN) "Nenhum vídeo — escolha o vídeo principal" else "Nenhum vídeo (opcional)"
                su.info.setTextColor(getColor(R.color.muted))
            }

            // Selo: tocando agora / a seguir
            when {
                isCur -> {
                    su.badge.visibility = View.VISIBLE
                    su.badge.text = when {
                        s.programEnded -> "TERMINOU"
                        s.isActive && s.isPlaying -> "NO AR"
                        s.isPlaying -> "TOCANDO"
                        else -> "ATUAL • PAUSADO"
                    }
                    val c = if (s.isActive && s.isPlaying) R.color.tf_red else R.color.st_ok
                    su.badge.backgroundTintList = ColorStateList.valueOf(getColor(c))
                }
                i == next && m != null -> {
                    su.badge.visibility = View.VISIBLE
                    su.badge.text = "A SEGUIR"
                    su.badge.backgroundTintList = ColorStateList.valueOf(getColor(R.color.st_idle))
                }
                else -> su.badge.visibility = View.GONE
            }
            if (isCur != su.active) {
                su.active = isCur
                su.root.setBackgroundResource(if (isCur) R.drawable.slot_bg_active else R.drawable.slot_bg)
            }

            // Escolher / tirar: no ar, o vídeo que está tocando fica travado
            val lockedNow = s.isActive && isCur
            su.gallery.isEnabled = !lockedNow
            su.files.isEnabled = !lockedNow
            su.remove.isEnabled = m != null && !lockedNow

            // Looping (dá para mudar a qualquer momento, inclusive ao vivo)
            if (su.loop.isChecked != sl.loopOn) su.loop.isChecked = sl.loopOn
            su.loopRow.visibility = if (sl.loopOn) View.VISIBLE else View.GONE
            su.times.text = if (sl.loopInfinite) "∞" else "${sl.loopTimes}x"
            su.minus.isEnabled = sl.loopInfinite || sl.loopTimes > 2
            su.plus.isEnabled = sl.loopInfinite || sl.loopTimes < MAX_TIMES
            if (sl.loopInfinite) {
                su.infinite.text = "∞ INFINITO • LIGADO"
                su.infinite.backgroundTintList = ColorStateList.valueOf(getColor(R.color.monitor_on))
                su.infinite.strokeWidth = 0
            } else {
                su.infinite.text = "∞ INFINITO"
                su.infinite.backgroundTintList = ColorStateList.valueOf(getColor(android.R.color.transparent))
                su.infinite.strokeWidth = (1 * resources.displayMetrics.density).toInt()
            }
            val after = Program.nextSlotWithMedia(i)
            val thenText = if (after >= 0) "passa para ${withArt(after)}" else "encerra o programa"
            su.loopHint.text = when {
                m == null -> ""
                !sl.loopOn -> "Toca 1 vez e $thenText."
                sl.loopInfinite -> "Repete sem parar até você desligar o looping. Depois termina a vez atual e $thenText."
                else -> "Toca ${sl.loopTimes} vezes no total e depois $thenText."
            }

            // Ir para este vídeo agora
            su.goto.visibility = if (loaded && m != null && !isCur) View.VISIBLE else View.GONE
        }
    }

    private fun setInputsEnabled(enabled: Boolean) {
        for (i in 0 until tgPlatform.childCount) tgPlatform.getChildAt(i).isEnabled = enabled
        for (i in 0 until tgBitrate.childCount) tgBitrate.getChildAt(i).isEnabled = enabled
        etUrl.isEnabled = enabled
        etKey.isEnabled = enabled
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
                toast("Abra Configurações → Apps → TF INSTAT LIVE → Bateria → Sem restrições.")
            }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
