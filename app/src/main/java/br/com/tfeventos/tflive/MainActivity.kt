package br.com.tfeventos.tflive

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.View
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

class MainActivity : AppCompatActivity() {

    companion object {
        private const val P_YOUTUBE = "YouTube"
        private const val P_VIMEO = "Vimeo"
        private const val P_ZOOM = "Zoom"
        private const val P_OTHER = "Outro"
        private const val YOUTUBE_URL = "rtmp://a.rtmp.youtube.com/live2"
    }

    private lateinit var prefs: SharedPreferences

    private lateinit var btnPick: MaterialButton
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
    private lateinit var btnGo: MaterialButton
    private lateinit var dot: View
    private lateinit var tvStatus: TextView
    private lateinit var tvTime: TextView
    private lateinit var progress: ProgressBar
    private lateinit var tvBitrate: TextView
    private lateinit var tvMessage: TextView
    private lateinit var btnBattery: MaterialButton

    private var videoUri: Uri? = null
    private var videoDurationMs = 0L
    private var videoShortSide = 0
    private var platform = P_YOUTUBE

    private val ui = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            render()
            ui.postDelayed(this, 1000)
        }
    }

    private val pickVideo =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) setVideo(uri, fromPicker = true)
        }

    private val askNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    // ------------------------------------------------------------------
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("tflive", Context.MODE_PRIVATE)

        btnPick = findViewById(R.id.btnPick)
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
        btnGo = findViewById(R.id.btnGo)
        dot = findViewById(R.id.dot)
        tvStatus = findViewById(R.id.tvStatus)
        tvTime = findViewById(R.id.tvTime)
        progress = findViewById(R.id.progress)
        tvBitrate = findViewById(R.id.tvBitrate)
        tvMessage = findViewById(R.id.tvMessage)
        btnBattery = findViewById(R.id.btnBattery)

        // Vídeo
        btnPick.setOnClickListener {
            if (StreamState.isActive) return@setOnClickListener
            pickVideo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
        }
        prefs.getString("video_uri", null)?.let { setVideo(Uri.parse(it), fromPicker = false) }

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
        updateBitrateHint()

        // Loop
        swLoop.isChecked = prefs.getBoolean("loop", false)
        swLoop.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("loop", checked).apply()
        }

        btnGo.setOnClickListener { onGoClicked() }
        btnBattery.setOnClickListener { openBatterySettings() }

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onResume() {
        super.onResume()
        ui.removeCallbacks(tick)
        ui.post(tick)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(tick)
        savePlatformFields(platform)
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

            videoUri = uri
            videoDurationMs = dur
            videoShortSide = minOf(w, h)

            val sb = StringBuilder()
            sb.append(displayName(uri)).append('\n')
            sb.append("${w}×${h} • ${StreamState.format(dur)}")
            if (videoShortSide > 1080) {
                sb.append("\n⚠ Vídeo acima de 1080p: o celular pode não dar conta. Ideal exportar em 1080p.")
            }
            if (rot == 90 || rot == 270) {
                sb.append("\n⚠ Vídeo gravado na vertical: faça um teste antes da live oficial.")
            }
            tvVideo.text = sb.toString()
            tvVideo.setTextColor(getColor(R.color.white))
            prefs.edit().putString("video_uri", uri.toString()).apply()
        } catch (e: Exception) {
            videoUri = null
            videoDurationMs = 0L
            videoShortSide = 0
            tvVideo.text = "Nenhum vídeo escolhido"
            tvVideo.setTextColor(getColor(R.color.muted))
            prefs.edit().remove("video_uri").apply()
            if (fromPicker) toast("Não consegui ler esse vídeo. Tente outro arquivo.")
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
        updateBitrateHint()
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
        "4500" -> R.id.btnBr45
        "6000" -> R.id.btnBr6
        else -> R.id.btnBrAuto
    }

    private fun bitrateKeyForId(id: Int) = when (id) {
        R.id.btnBr25 -> "2500"
        R.id.btnBr45 -> "4500"
        R.id.btnBr6 -> "6000"
        else -> "auto"
    }

    private fun chosenBitrateKbps(): Int {
        return when (bitrateKeyForId(tgBitrate.checkedButtonId)) {
            "2500" -> 2500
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
    // Iniciar / parar
    // ------------------------------------------------------------------
    private fun onGoClicked() {
        if (StreamState.isActive) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Parar a transmissão?")
                .setMessage("A live vai ser encerrada agora.")
                .setPositiveButton("Parar") { _, _ -> StreamService.stop(this) }
                .setNegativeButton("Continuar", null)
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

        StreamState.reset()
        StreamState.status = StreamState.Status.CONNECTING
        StreamState.message = "Preparando…"
        StreamService.start(
            this, uri, full, chosenBitrateKbps(), swLoop.isChecked, videoDurationMs, platform
        )
        render()
    }

    // ------------------------------------------------------------------
    // Tela de status
    // ------------------------------------------------------------------
    private fun render() {
        val s = StreamState
        val (label, colorRes) = when (s.status) {
            StreamState.Status.IDLE -> "Pronto" to R.color.st_idle
            StreamState.Status.CONNECTING -> "Conectando…" to R.color.st_connecting
            StreamState.Status.LIVE -> "AO VIVO" to R.color.st_live
            StreamState.Status.RECONNECTING -> "Reconectando…" to R.color.st_connecting
            StreamState.Status.FINISHED -> "Finalizado" to R.color.st_ok
            StreamState.Status.ERROR -> "Erro" to R.color.tf_red
        }
        tvStatus.text = label
        dot.backgroundTintList = ColorStateList.valueOf(getColor(colorRes))
        dot.alpha = if (s.status == StreamState.Status.LIVE && (System.currentTimeMillis() / 1000) % 2 == 0L) 0.25f else 1f

        val active = s.isActive
        if (active) {
            val pos = s.positionMs()
            if (s.durationMs > 0 && !s.loop) {
                tvTime.text = "${StreamState.format(pos)} / ${StreamState.format(s.durationMs)}"
                progress.progress = ((pos * 1000) / s.durationMs).toInt().coerceIn(0, 1000)
            } else {
                tvTime.text = StreamState.format(s.elapsedMs()) + if (s.loop) "  (loop)" else ""
                progress.progress = if (s.durationMs > 0) ((pos * 1000) / s.durationMs).toInt().coerceIn(0, 1000) else 0
            }
            tvBitrate.text = if (s.bitrateBps > 0)
                "Enviando ${"%.1f".format(s.bitrateBps / 1_000_000.0).replace('.', ',')} Mbps"
            else ""
        } else {
            if (s.status == StreamState.Status.IDLE) {
                tvTime.text = "00:00:00"
                progress.progress = 0
            }
            tvBitrate.text = ""
        }
        tvMessage.text = s.message

        if (active) {
            btnGo.text = "PARAR TRANSMISSÃO"
            btnGo.backgroundTintList = ColorStateList.valueOf(getColor(R.color.st_idle))
        } else {
            btnGo.text = "INICIAR TRANSMISSÃO"
            btnGo.backgroundTintList = ColorStateList.valueOf(getColor(R.color.tf_red))
        }
        setInputsEnabled(!active)
    }

    private fun setInputsEnabled(enabled: Boolean) {
        btnPick.isEnabled = enabled
        for (i in 0 until tgPlatform.childCount) tgPlatform.getChildAt(i).isEnabled = enabled
        for (i in 0 until tgBitrate.childCount) tgBitrate.getChildAt(i).isEnabled = enabled
        etUrl.isEnabled = enabled
        etKey.isEnabled = enabled
        swLoop.isEnabled = enabled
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
