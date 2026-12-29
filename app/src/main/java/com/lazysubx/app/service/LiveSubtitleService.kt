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
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.lazysubx.app.MainActivity
import com.lazysubx.app.data.ProcessingMode
import com.lazysubx.app.data.SettingsRepository
import com.lazysubx.app.network.AsrClient
import com.lazysubx.app.network.GeminiLiveClient
import com.lazysubx.app.network.GeminiAudioAsrClient
import com.lazysubx.app.network.TranslatorClient
import com.lazysubx.app.overlay.SubtitleOverlayController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    private val geminiAudioAsrClient = GeminiAudioAsrClient()
    private val translatorClient = TranslatorClient()

    private var overlay: SubtitleOverlayController? = null
    private var mediaProjection: MediaProjection? = null
    private var audioRecord: AudioRecord? = null
    private var captureJob: Job? = null
    private var processingJob: Job? = null
    private var liveConnectJob: Job? = null
    private var liveRotationJob: Job? = null
    @Volatile private var liveClient: GeminiLiveClient? = null
    @Volatile private var liveStreamingActive = false
    @Volatile private var liveRotating = false
    private val rotationAudioLock = Any()
    private val rotationAudioQueue = ArrayDeque<ByteArray>()
    private var liveDraftThai: String = ""
    private val audioQueue = Channel<ByteArray>(capacity = 4)

    private val flowingThai = StringBuilder()
    private val recentContext = ArrayDeque<String>()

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
                synchronized(flowingThai) {
                    flowingThai.clear()
                    synchronized(recentContext) { recentContext.clear() }
                    liveDraftThai = ""
                }
                overlay?.updateTranscripts("", "กำลังเชื่อมต่อใหม่และฟังเสียงสื่อ...")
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
        val settings = repo.settings.value
        if (settings.processingMode == ProcessingMode.GEMINI_LIVE || settings.processingMode == ProcessingMode.GEMINI_LIVE_TRANSLATE_PREVIEW) {
            liveConnectJob?.cancel()
            val client = createGeminiLiveClient(settings)
            liveClient = client
            liveConnectJob = scope.launch(Dispatchers.IO) {
                try {
                    client.connect()
                    withContext(Dispatchers.Main.immediate) {
                        liveStreamingActive = true
                        _liveState.value = _liveState.value.copy(statusText = "Gemini Live เชื่อมต่อแล้ว กำลังฟังเสียง")
                        overlay?.updateStatusColor(Color.rgb(16, 185, 129))
                        startGeminiLiveCapture(record, client)
                    }
                } catch (error: Exception) {
                    liveStreamingActive = false
                    client.close()
                    liveClient = null
                    withContext(Dispatchers.Main.immediate) {
                        if (settings.processingMode != ProcessingMode.GEMINI_LIVE && settings.processingMode != ProcessingMode.GEMINI_LIVE_TRANSLATE_PREVIEW) {
                            _liveState.value = _liveState.value.copy(statusText = "Gemini Live ใช้ไม่ได้ กำลังใช้โหมด ASR ที่เลือก")
                            record.startRecording()
                            startChunkedCapture(record)
                        } else {
                            _liveState.value = _liveState.value.copy(
                                isRunning = false,
                                statusText = "Gemini Live เชื่อมต่อไม่ได้: ${error.message ?: "ตรวจสอบ API Key และสิทธิ์โมเดล"}"
                            )
                            overlay?.updateStatusColor(Color.rgb(239, 68, 68))
                            overlay?.updateTranscripts("", _liveState.value.statusText)
                            Toast.makeText(this@LiveSubtitleService, _liveState.value.statusText, Toast.LENGTH_LONG).show()
                            stopSelf()
                        }
                    }
                }
            }
        } else {
            record.startRecording()
            startChunkedCapture(record)
        }
    }

    private fun createGeminiLiveClient(
        settings: com.lazysubx.app.data.UserSettings,
        contextHint: String = ""
    ): GeminiLiveClient {
        lateinit var created: GeminiLiveClient
        created = GeminiLiveClient(
            apiKey = settings.geminiApiKey,
            model = when (settings.processingMode) {
                ProcessingMode.GEMINI_LIVE_TRANSLATE_PREVIEW -> settings.geminiLiveTranslatePreviewModel
                else -> settings.geminiLiveModel
            },
            targetLanguage = settings.targetLanguage,
            contextHint = contextHint,
            onDraft = { source, translated ->
                scope.launch(Dispatchers.Main.immediate) { renderLiveDraft(source, translated) }
            },
            onFinal = { source, translated ->
                scope.launch(Dispatchers.Main.immediate) {
                    appendFlowingChunk(source, translated, repo.settings.value.bilingual, repo.settings.value.sentenceNewLine)
                }
            },
            onError = { message ->
                scope.launch(Dispatchers.Main.immediate) {
                    if (liveClient !== created) return@launch
                    _liveState.value = _liveState.value.copy(statusText = message)
                    overlay?.updateStatusColor(Color.rgb(239, 68, 68))
                    overlay?.updateTranscripts("", message)
                    if (liveStreamingActive && !liveRotating) {
                        Toast.makeText(this@LiveSubtitleService, message, Toast.LENGTH_LONG).show()
                        stopSelf()
                    }
                }
            },
            onGoAway = { _ -> requestLiveRotation(repo.settings.value) }
        )
        return created
    }

    private fun requestLiveRotation(settings: com.lazysubx.app.data.UserSettings) {
        if (liveRotationJob?.isActive == true) return
        liveRotationJob = scope.launch(Dispatchers.IO) {
            val previous = liveClient ?: return@launch
            val contextHint = synchronized(recentContext) {
                recentContext.toList().takeLast(6).joinToString(" / ")
            }
            val replacement = createGeminiLiveClient(settings, contextHint)
            try {
                // Prepare the replacement before retiring the current connection.
                replacement.connect()
                synchronized(rotationAudioLock) { liveRotating = true }
                previous.finishInput()
                // Allow the retiring stream to deliver its final transcript pair.
                delay(1_350L)

                var flushSucceeded = true
                synchronized(rotationAudioLock) {
                    liveClient = replacement
                    while (rotationAudioQueue.isNotEmpty()) {
                        if (!replacement.sendAudio(rotationAudioQueue.removeFirst())) {
                            flushSucceeded = false
                            break
                        }
                    }
                    liveRotating = false
                }
                if (!flushSucceeded) error("ไม่สามารถส่งเสียงต่อหลังเปลี่ยนเซสชัน Gemini Live ได้")
                previous.close()
                withContext(Dispatchers.Main.immediate) {
                    _liveState.value = _liveState.value.copy(statusText = "Gemini Live เชื่อมต่อเซสชันใหม่แล้ว")
                    overlay?.updateStatusColor(Color.rgb(16, 185, 129))
                }
            } catch (error: Exception) {
                replacement.close()
                synchronized(rotationAudioLock) {
                    liveRotating = false
                    rotationAudioQueue.clear()
                }
                withContext(Dispatchers.Main.immediate) {
                    _liveState.value = _liveState.value.copy(
                        statusText = "เปลี่ยนเซสชัน Gemini Live ไม่สำเร็จ: ${error.message ?: "กรุณาเริ่มใหม่"}"
                    )
                    overlay?.updateStatusColor(Color.rgb(239, 68, 68))
                    Toast.makeText(this@LiveSubtitleService, _liveState.value.statusText, Toast.LENGTH_LONG).show()
                    stopSelf()
                }
            }
        }
    }

    private fun startGeminiLiveCapture(record: AudioRecord, client: GeminiLiveClient) {
        liveClient = client
        record.startRecording()
        captureJob?.cancel()
        captureJob = scope.launch(Dispatchers.IO) {
            try {
                val readBuffer = ByteArray(GeminiLiveClient.AUDIO_FRAME_BYTES)
                val pending = ByteArrayOutputStream(GeminiLiveClient.AUDIO_FRAME_BYTES * 2)
                while (isActive) {
                    val read = record.read(readBuffer, 0, readBuffer.size)
                    if (read < 0) error("AudioRecord อ่านเสียงไม่สำเร็จ ($read)")
                    if (read == 0) continue
                    pending.write(readBuffer, 0, read)
                    val buffered = pending.toByteArray()
                    var offset = 0
                    while (buffered.size - offset >= GeminiLiveClient.AUDIO_FRAME_BYTES && isActive) {
                        val frame = buffered.copyOfRange(offset, offset + GeminiLiveClient.AUDIO_FRAME_BYTES)
                        val accepted = synchronized(rotationAudioLock) {
                            if (liveRotating) {
                                if (rotationAudioQueue.size >= MAX_ROTATION_AUDIO_FRAMES) false
                                else { rotationAudioQueue.addLast(frame); true }
                            } else {
                                liveClient?.sendAudio(frame) ?: false
                            }
                        }
                        if (!accepted) error("ส่งเสียงไป Gemini Live ไม่ทัน คิวเสียงเต็ม")
                        offset += GeminiLiveClient.AUDIO_FRAME_BYTES
                    }
                    pending.reset()
                    if (offset < buffered.size) pending.write(buffered, offset, buffered.size - offset)
                }
            } catch (error: Exception) {
                if (isActive) {
                    withContext(Dispatchers.Main.immediate) {
                        _liveState.value = _liveState.value.copy(
                            statusText = "ระบบรับเสียงหยุดทำงาน: ${error.message ?: "เกิดข้อผิดพลาด"}"
                        )
                        overlay?.updateStatusColor(Color.rgb(239, 68, 68))
                        overlay?.updateTranscripts("", _liveState.value.statusText)
                        Toast.makeText(this@LiveSubtitleService, _liveState.value.statusText, Toast.LENGTH_LONG).show()
                        stopSelf()
                    }
                }
            }
        }
    }

    private fun renderLiveDraft(source: String, translated: String) {
        val settings = repo.settings.value
        val displayText: String
        synchronized(flowingThai) {
            liveDraftThai = translated
            displayText = buildString {
                append(flowingThai)
                if (liveDraftThai.isNotBlank()) {
                    if (isNotEmpty()) append(if (settings.sentenceNewLine) "\n" else "  ")
                    append(liveDraftThai.trim())
                }
            }
        }
        overlay?.updateTranscripts(if (settings.bilingual) source else "", displayText)
    }

    private fun appendSentenceBoundary(sb: StringBuilder, newLine: Boolean) {
        if (sb.isEmpty()) return
        while (sb.endsWith(" ")) sb.deleteCharAt(sb.length - 1)
        if (newLine) {
            if (!sb.endsWith("\n")) sb.append("\n")
        } else if (!sb.endsWith("\n")) {
            sb.append("  ")
        }
    }

    private fun startChunkedCapture(record: AudioRecord) {
        overlay?.updateStatusColor(Color.rgb(16, 185, 129))
        captureJob?.cancel()
        processingJob?.cancel()
        while (audioQueue.tryReceive().isSuccess) { /* discard stale audio from previous capture */ }
        processingJob = scope.launch(Dispatchers.IO) {
            for (pcm in audioQueue) {
                if (!isActive) break
                try {
                    processAudioChunk(pcm)
                } catch (error: Exception) {
                    withContext(Dispatchers.Main.immediate) {
                        _liveState.value = _liveState.value.copy(
                            statusText = "ประมวลผลเสียงไม่สำเร็จ: ${error.message ?: "unknown"}"
                        )
                    }
                }
            }
        }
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
                if (rms >= settings.vadThreshold.coerceIn(0.0005f, 0.05f)) {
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
                        if (audioQueue.trySend(pcm).isFailure) {
                            withContext(Dispatchers.Main.immediate) {
                                _liveState.value = _liveState.value.copy(
                                    statusText = "คิว Fun-voice เต็ม ระบบหยุดเพื่อป้องกันการข้ามเสียง"
                                )
                                overlay?.updateStatusColor(Color.rgb(239, 68, 68))
                                overlay?.updateTranscripts("", _liveState.value.statusText)
                                Toast.makeText(this@LiveSubtitleService, _liveState.value.statusText, Toast.LENGTH_LONG).show()
                                stopSelf()
                            }
                            return@launch
                        }
                    }
                }
            }
        }
    }

    private suspend fun processAudioChunk(pcm: ByteArray) {
        val settings = repo.settings.value
        val context = synchronized(recentContext) { recentContext.toList() }

        val transcriptResult = when (settings.processingMode) {
            ProcessingMode.FUNVOICE_GEMINI -> asrClient.transcribe(pcm, settings)
            ProcessingMode.GEMINI_AUDIO_GEMINI -> geminiAudioAsrClient.transcribe(pcm, settings)
            ProcessingMode.GEMINI_LIVE, ProcessingMode.GEMINI_LIVE_TRANSLATE_PREVIEW -> Result.failure(IllegalStateException("Gemini Live ไม่ควรเข้าคิว ASR แบบตัดช่วง"))
        }
        if (transcriptResult.isFailure) {
            val message = transcriptResult.exceptionOrNull()?.message ?: "ASR เชื่อมต่อไม่ได้"
            withContext(Dispatchers.Main.immediate) {
                overlay?.updateStatusColor(Color.rgb(239, 68, 68))
                _liveState.value = _liveState.value.copy(statusText = "ASR ผิดพลาด: $message")
            }
            return
        }

        val transcript = TranslatorClient.sanitizeSubtitle(transcriptResult.getOrNull().orEmpty())
        if (transcript.isBlank()) return

        withContext(Dispatchers.Main.immediate) {
            overlay?.updateStatusColor(Color.rgb(16, 185, 129))
        }

        val translationResult = translatorClient.translate(transcript, settings, context)
        val translated = translationResult.getOrElse { error ->
            withContext(Dispatchers.Main.immediate) {
                _liveState.value = _liveState.value.copy(
                    statusText = "แปลไม่สำเร็จ: ${error.message ?: "ข้อผิดพลาดไม่ทราบสาเหตุ"}"
                )
            }
            return
        }
        if (translated.isBlank()) return

        appendFlowingChunk(transcript, translated, settings.bilingual, settings.sentenceNewLine)
    }

    private suspend fun appendFlowingChunk(source: String, translated: String, bilingual: Boolean, newLine: Boolean) {
        withContext(Dispatchers.Main.immediate) {
            val textNow: String
            synchronized(flowingThai) {
                liveDraftThai = ""
                synchronized(recentContext) {
                    if (recentContext.size >= 10) recentContext.removeFirst()
                    recentContext.addLast(source)
                }

                if (flowingThai.isNotEmpty()) appendSentenceBoundary(flowingThai, newLine)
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
        processingJob?.cancel()
        liveConnectJob?.cancel()
        liveRotationJob?.cancel()
        liveStreamingActive = false
        liveRotating = false
        synchronized(rotationAudioLock) { rotationAudioQueue.clear() }
        runCatching { liveClient?.finishInput() }
        runCatching { liveClient?.close() }
        liveClient = null
        audioQueue.cancel()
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
        private const val MAX_ROTATION_AUDIO_FRAMES = 40

        private val _liveState = MutableStateFlow(LiveState())
        val liveState: StateFlow<LiveState> = _liveState
    }
}
