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
import android.media.AudioTrack
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.lazysubx.app.MainActivity
import com.lazysubx.app.data.SettingsRepository
import com.lazysubx.app.data.TranslationProvider
import com.lazysubx.app.network.AsrClient
import com.lazysubx.app.network.GeminiLiveWebSocketClient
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
    private var audioTrack: AudioTrack? = null
    private var liveWsClient: GeminiLiveWebSocketClient? = null
    private var captureJob: Job? = null

    private val flowingThai = StringBuilder()
    private val flowingSource = StringBuilder()
    private val recentContext = ArrayDeque<String>()
    private var lastDeltaAtMs: Long = 0L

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
                audioTrack?.setVolume(updated.translatedVolume)
            },
            onCloseRequested = { stopSelf() },
            onRestartRequested = {
                synchronized(flowingThai) {
                    flowingThai.clear()
                    flowingSource.clear()
                    recentContext.clear()
                    lastDeltaAtMs = 0L
                }
                overlay?.updateTranscripts("", "กำลังเชื่อมต่อใหม่และฟังเสียงสื่อ...")
                if (repo.settings.value.translationProvider == TranslationProvider.GEMINI) {
                    liveWsClient?.connect(repo.settings.value)
                }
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
        overlay?.updateTranscripts("", "กำลังเชื่อมต่อและรอเสียงสื่อ...")
        overlay?.updateStatusColor(Color.rgb(56, 189, 248))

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

        val settings = repo.settings.value
        if (settings.translationProvider == TranslationProvider.GEMINI) {
            startGeminiLiveStreaming(record, settings)
        } else {
            startChunkedCapture(record)
        }
    }

    private fun isThaiCombiningMark(ch: Char): Boolean {
        val c = ch.code
        return c == 0x0E31 || (c in 0x0E34..0x0E3A) || (c in 0x0E47..0x0E4E)
    }

    private fun appendSentenceBoundary(sb: StringBuilder, newLine: Boolean) {
        if (sb.isEmpty()) return
        while (sb.endsWith(" ")) sb.deleteCharAt(sb.length - 1)
        if (newLine) {
            if (!sb.endsWith("\n")) sb.append("\n")
        } else {
            if (!sb.endsWith("\n")) {
                sb.append("  ")
            }
        }
    }

    private fun startGeminiLiveStreaming(record: AudioRecord, initialSettings: com.lazysubx.app.data.UserSettings) {
        val wsClient = GeminiLiveWebSocketClient(
            onStatus = { status, ready ->
                scope.launch(Dispatchers.Main) {
                    overlay?.updateStatusColor(if (ready) Color.rgb(16, 185, 129) else Color.rgb(245, 158, 11))
                    _liveState.value = _liveState.value.copy(statusText = status)
                    if (!ready && flowingThai.isEmpty()) {
                        overlay?.updateTranscripts("", status)
                    } else if (ready && flowingThai.isEmpty()) {
                        overlay?.updateTranscripts("", "พร้อมแปลสดแล้ว กำลังฟังเสียงสื่อ...")
                    }
                }
            },
            onTranslatedDelta = { delta ->
                val clean = delta.replace("\n", " ")
                if (clean.isEmpty()) return@GeminiLiveWebSocketClient
                val now = System.currentTimeMillis()
                scope.launch(Dispatchers.Main) {
                    val settings = repo.settings.value
                    val textNow: String
                    val srcNow: String
                    synchronized(flowingThai) {
                        val gapMs = if (lastDeltaAtMs == 0L) 0L else (now - lastDeltaAtMs)
                        lastDeltaAtMs = now
                        val firstChar = clean.firstOrNull()
                        val canInsert = flowingThai.isNotEmpty() &&
                            !flowingThai.endsWith(" ") &&
                            !flowingThai.endsWith("\n") &&
                            firstChar != null &&
                            !firstChar.isWhitespace() &&
                            !isThaiCombiningMark(firstChar)
                        if (canInsert) {
                            when {
                                gapMs >= 750L -> appendSentenceBoundary(flowingThai, settings.sentenceNewLine)
                                gapMs >= 260L -> flowingThai.append(" ")
                            }
                        }
                        flowingThai.append(clean)
                        if (flowingThai.length > 1200) {
                            flowingThai.delete(0, flowingThai.length - 1000)
                        }
                        textNow = flowingThai.toString().trim()
                        srcNow = if (settings.bilingual) flowingSource.toString().trim() else ""
                    }
                    overlay?.updateTranscripts(srcNow, textNow)
                    _liveState.value = _liveState.value.copy(lastTranslated = textNow.takeLast(160))
                }
            },
            onSourceDelta = { delta ->
                val clean = delta.replace("\n", " ")
                synchronized(flowingThai) {
                    flowingSource.append(clean)
                    if (flowingSource.length > 1500) {
                        flowingSource.delete(0, flowingSource.length - 1200)
                    }
                }
            },
            onTurnComplete = {
                val newLine = repo.settings.value.sentenceNewLine
                synchronized(flowingThai) {
                    appendSentenceBoundary(flowingThai, newLine)
                    lastDeltaAtMs = 0L
                }
            },
            onAudioOutPcm24k = { pcm24k ->
                if (repo.settings.value.playTranslatedAudio) {
                    playPcm24k(pcm24k)
                }
            }
        )
        liveWsClient = wsClient
        wsClient.connect(initialSettings)

        captureJob?.cancel()
        captureJob = scope.launch(Dispatchers.IO) {
            val readBuf = ByteArray(3200)
            while (isActive) {
                val read = record.read(readBuf, 0, readBuf.size)
                if (read > 0) {
                    wsClient.sendPcm16kChunk(readBuf, read)
                }
            }
        }
    }

    private fun playPcm24k(pcm: ByteArray) {
        val track = audioTrack ?: run {
            val minBuf = AudioTrack.getMinBufferSize(
                24_000,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4096)
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(24_000)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .build().also {
                    it.setVolume(repo.settings.value.translatedVolume)
                    it.play()
                    audioTrack = it
                }
        }
        track.write(pcm, 0, pcm.size)
    }

    private fun startChunkedCapture(record: AudioRecord) {
        overlay?.updateStatusColor(Color.rgb(16, 185, 129))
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
                if (rms >= minOf(settings.vadThreshold, 0.0015f)) {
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
            val ctx = synchronized(recentContext) { recentContext.toList() }

            val asrRes = asrClient.transcribe(pcm, settings)
            if (asrRes.isFailure) {
                val err = asrRes.exceptionOrNull()?.message ?: "ASR เชื่อมต่อไม่ได้"
                scope.launch(Dispatchers.Main) {
                    overlay?.updateStatusColor(Color.rgb(239, 68, 68))
                    _liveState.value = _liveState.value.copy(statusText = "ASR ผิดพลาด: $err")
                    if (flowingThai.isEmpty()) overlay?.updateTranscripts("", "[ASR: $err]")
                }
                return@launch
            }
            scope.launch(Dispatchers.Main) { overlay?.updateStatusColor(Color.rgb(16, 185, 129)) }
            val cleanTranscript = TranslatorClient.sanitizeSubtitle(asrRes.getOrNull().orEmpty())
            if (cleanTranscript.isBlank()) return@launch

            val transRes = translatorClient.translate(cleanTranscript, settings, ctx)
            val translated = transRes.getOrElse { "[แปลไม่สำเร็จ: ${it.message}]" }
            if (translated.isBlank()) return@launch

            appendFlowingChunk(cleanTranscript, translated, settings.bilingual, settings.sentenceNewLine)
        }
    }

    private fun appendFlowingChunk(source: String, translated: String, bilingual: Boolean, newLine: Boolean) {
        scope.launch(Dispatchers.Main) {
            val textNow: String
            synchronized(flowingThai) {
                if (recentContext.size >= 10) recentContext.removeFirst()
                recentContext.addLast(translated)

                if (flowingThai.isNotEmpty()) {
                    appendSentenceBoundary(flowingThai, newLine)
                }
                flowingThai.append(translated.replace("\n", " ").trim())
                if (flowingThai.length > 1200) {
                    flowingThai.delete(0, flowingThai.length - 1000)
                }
                textNow = flowingThai.toString()
            }
            overlay?.updateTranscripts(if (bilingual) source else "", textNow)
            _liveState.value = _liveState.value.copy(lastSource = source, lastTranslated = translated)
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
        liveWsClient?.close()
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        runCatching { audioTrack?.stop() }
        runCatching { audioTrack?.release() }
        runCatching { mediaProjection?.stop() }
        overlay?.hide()
        _liveState.value = LiveState(isRunning = false, statusText = "หยุดทำงานแล้ว")
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "Lazy-Subx Live Subtitle", NotificationManager.IMPORTANCE_LOW)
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
