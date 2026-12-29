package com.lazysubx.app.service

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.lazysubx.app.MainActivity
import com.lazysubx.app.data.SettingsRepository
import com.lazysubx.app.data.TranslationProvider
import com.lazysubx.app.network.AsrClient
import com.lazysubx.app.network.TranslatorClient
import com.lazysubx.app.overlay.SubtitleOverlayController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import kotlin.math.sqrt

data class LiveState(
    val isRunning: Boolean = false,
    val isLocked: Boolean = false,
    val statusText: String = "พร้อมทำงาน",
    val lastSource: String = "",
    val lastTranslated: String = ""
)

class LiveSubtitleService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var repo: SettingsRepository
    private val asrClient = AsrClient()
    private val translatorClient = TranslatorClient()

    private var overlay: SubtitleOverlayController? = null
    private var mediaProjection: MediaProjection? = null
    private var audioRecord: AudioRecord? = null
    private var captureJob: Job? = null

    private val sourceHistory = ArrayDeque<String>()
    private val translatedHistory = ArrayDeque<String>()

    override fun onCreate() {
        super.onCreate()
        repo = SettingsRepository(applicationContext)
        createNotificationChannel()
        overlay = SubtitleOverlayController(
            context = this,
            onGeometryChanged = { x, y, wDp, hDp ->
                repo.update { it.copy(overlayX = x, overlayY = y, overlayWidthDp = wDp, overlayHeightDp = hDp) }
            },
            onSettingsChanged = { transform ->
                val updated = repo.update(transform)
                overlay?.updateSettings(updated)
            },
            onCloseRequested = { stopSelf() },
            onRestartRequested = {
                sourceHistory.clear()
                translatedHistory.clear()
                overlay?.updateTranscripts("", "กำลังฟังเสียงสื่อ...")
            },
            onRestartAppRequested = { stopSelf() },
            onLockStateChanged = { locked ->
                _liveState.value = _liveState.value.copy(isLocked = locked)
            }
        )

        scope.launch {
            repo.settings.collect { settings ->
                overlay?.updateSettings(settings)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_LOCK -> {
                val next = !_liveState.value.isLocked
                overlay?.setTouchThroughLocked(next)
                return START_STICKY
            }
            ACTION_TOGGLE_BUBBLE -> {
                overlay?.toggleMiniBubble()
                return START_STICKY
            }
        }

        startForeground(NOTIF_ID, buildNotification())

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode != Activity.RESULT_OK || data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        overlay?.show(repo.settings.value)
        overlay?.updateTranscripts("", "กำลังรอเสียงจากสื่อ...")
        overlay?.updateStatusColor(Color.rgb(16, 185, 129))

        startMediaCapture(resultCode, data)
        _liveState.value = _liveState.value.copy(isRunning = true, statusText = "กำลังแปลซับสด")
        return START_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun startMediaCapture(resultCode: Int, data: Intent) {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mpm.getMediaProjection(resultCode, data)
        mediaProjection = projection

        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val sampleRate = 16_000
        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val record = AudioRecord.Builder()
            .setAudioFormat(audioFormat)
            .setBufferSizeInBytes(minBuf * 2)
            .setAudioPlaybackCaptureConfig(config)
            .build()

        audioRecord = record
        record.startRecording()

        captureJob?.cancel()
        captureJob = scope.launch(Dispatchers.IO) {
            val readBuf = ByteArray(3200)
            val chunkOut = ByteArrayOutputStream()
            var chunkStartMs = System.currentTimeMillis()
            var hasSpeech = false

            while (isActive) {
                val read = record.read(readBuf, 0, readBuf.size)
                if (read <= 0) continue

                val rms = computeRms(readBuf, read)
                val settings = repo.settings.value
                if (rms >= settings.vadThreshold) {
                    hasSpeech = true
                }
                chunkOut.write(readBuf, 0, read)

                val elapsed = System.currentTimeMillis() - chunkStartMs
                if (elapsed >= settings.chunkDurationMs) {
                    val pcm = chunkOut.toByteArray()
                    chunkOut.reset()
                    chunkStartMs = System.currentTimeMillis()

                    if (hasSpeech && pcm.isNotEmpty()) {
                        hasSpeech = false
                        processAudioChunk(pcm)
                    }
                }
            }
        }
    }

    private fun processAudioChunk(pcm: ByteArray) {
        scope.launch(Dispatchers.IO) {
            val settings = repo.settings.value
            val recentCtx = synchronized(translatedHistory) { translatedHistory.toList() }

            if (settings.translationProvider == TranslationProvider.GEMINI) {
                // Direct Audio -> Natural Thai via Gemini 3.5 Flash Lite (skips Sensvoice)
                val transRes = translatorClient.translateAudioDirectWithGemini(pcm, settings, recentCtx)
                val translated = transRes.getOrElse { "[Gemini Error: ${it.message}]" }
                if (translated.isBlank()) return@launch
                pushSubtitle(source = "", translated = translated, bilingual = settings.bilingual)
                return@launch
            }

            // ASR (Sensvoice) -> Filter noise -> Translate
            val asrRes = asrClient.transcribe(pcm, settings)
            val rawTranscript = asrRes.getOrNull()?.trim().orEmpty()
            val cleanTranscript = TranslatorClient.sanitizeSubtitle(rawTranscript)
            if (cleanTranscript.isBlank()) return@launch

            val transRes = translatorClient.translate(cleanTranscript, settings, recentCtx)
            val translated = transRes.getOrElse { "[แปลไม่สำเร็จ: ${it.message}]" }
            if (translated.isBlank()) return@launch

            pushSubtitle(source = cleanTranscript, translated = translated, bilingual = settings.bilingual)
        }
    }

    private fun pushSubtitle(source: String, translated: String, bilingual: Boolean) {
        scope.launch(Dispatchers.Main) {
            val outputFlow: String
            val sourceFlow: String
            synchronized(translatedHistory) {
                if (translatedHistory.size >= 40) translatedHistory.removeFirst()
                translatedHistory.addLast(translated)
                outputFlow = translatedHistory.joinToString("\n")

                if (source.isNotBlank()) {
                    if (sourceHistory.size >= 40) sourceHistory.removeFirst()
                    sourceHistory.addLast(source)
                }
                sourceFlow = if (bilingual && source.isNotBlank()) sourceHistory.lastOrNull().orEmpty() else ""
            }

            // Clean Thai-only flowing stream by default; scrollable history built in
            overlay?.updateTranscripts(sourceFlow, outputFlow)
            _liveState.value = _liveState.value.copy(
                lastSource = source,
                lastTranslated = translated
            )
        }
    }

    private fun computeRms(buf: ByteArray, len: Int): Float {
        var sum = 0.0
        var count = 0
        var i = 0
        while (i + 1 < len) {
            val sample = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF)).toShort()
            val norm = sample / 32768.0
            sum += norm * norm
            count++
            i += 2
        }
        return if (count == 0) 0f else sqrt(sum / count).toFloat()
    }

    override fun onDestroy() {
        captureJob?.cancel()
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        runCatching { mediaProjection?.stop() }
        overlay?.hide()
        _liveState.value = LiveState(isRunning = false, statusText = "หยุดทำงานแล้ว")
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Lazy-Subx Live Subtitle",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, LiveSubtitleService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val lockIntent = PendingIntent.getService(
            this, 2, Intent(this, LiveSubtitleService::class.java).setAction(ACTION_TOGGLE_LOCK),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Lazy-Subx กำลังแปลซับสด")
            .setContentText("แตะเพื่อเปิดแอป หรือกดล็อก/หยุดด้านล่าง")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openIntent)
            .addAction(0, "ล็อกสัมผัส", lockIntent)
            .addAction(0, "หยุด", stopIntent)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "lazy_subx_live"
        const val NOTIF_ID = 1001
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val ACTION_STOP = "com.lazysubx.STOP"
        const val ACTION_TOGGLE_LOCK = "com.lazysubx.TOGGLE_LOCK"
        const val ACTION_TOGGLE_BUBBLE = "com.lazysubx.TOGGLE_BUBBLE"

        private val _liveState = MutableStateFlow(LiveState())
        val liveState: StateFlow<LiveState> = _liveState
    }
}
