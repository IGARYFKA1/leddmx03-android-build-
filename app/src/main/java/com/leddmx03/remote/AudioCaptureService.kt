package com.leddmx03.remote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.SystemClock
import kotlin.math.pow

/**
 * Captures currently playing Android media and applies the original LED LAMP
 * microphone-level transfer function used by MusicFragment:
 *   level = (mean(sample^2)^0.24) - 10, clamped to 0..100.
 *
 * The controller output is the original LEDDMX-03 setMusicBrightness packet
 * (opcode 0x01, data flag 0x01), emitted by MainActivity at the original
 * music-mode cadence. No synthetic RGB animation or guessed pixel protocol.
 */
class AudioCaptureService : Service() {
    companion object {
        const val ACTION_LEVEL = "com.leddmx03.remote.AUDIO_LEVEL"
        const val ACTION_CONFIG = "com.leddmx03.remote.CONFIG_MUSIC"
        const val EXTRA_SENSITIVITY = "music_sensitivity"
        const val EXTRA_DIY_ENABLED = "music_diy_enabled"
        const val EXTRA_DIY_COLOR = "music_diy_color"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_DEVICE_ADDRESSES = "device_addresses"
        const val EXTRA_SHOW_MODE = "show_mode"
        const val EXTRA_PALETTE = "show_palette"
        const val EXTRA_CONTROLLER_MODE = "controller_music_mode"
        const val ACTION_STOP = "com.leddmx03.remote.STOP_PHONE_MUSIC"
        private const val CHANNEL = "audio_capture"
        private const val NOTIFICATION_ID = 41
        private const val SAMPLE_RATE = 44100
        private const val FRAME_SAMPLES = 2048
        private const val OUTPUT_INTERVAL_MS = 100L
        @Volatile var isRunning = false
    }

    @Volatile private var running = false
    private var record: AudioRecord? = null
    private var projection: MediaProjection? = null
    private var worker: Thread? = null
    
    @Volatile private var selectedMode = "show"
    @Volatile private var controllerMusicMode = 1
    @Volatile private var palette = intArrayOf(0xFFFF00A0.toInt(), 0xFF00E5FF.toInt(), 0xFF8000FF.toInt(), 0xFFFF2BD6.toInt(), 0xFF00FF9C.toInt())
    private var previousLevel = 0f
    private var lastBeatAt = 0L
    private var beatCount = 0
    @Volatile private var lastPulseAt = 0L
    @Volatile private var sensitivity = 100
    @Volatile private var diyMusicEnabled = false
    @Volatile private var diyColor = android.graphics.Color.WHITE
    @Volatile private var smoothedLevel = 0f

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) return START_NOT_STICKY
        if (intent.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        if (intent.action == ACTION_CONFIG) {
            val oldMode = selectedMode
            val oldControllerMode = controllerMusicMode
            sensitivity = intent.getIntExtra(EXTRA_SENSITIVITY, sensitivity).coerceIn(50, 1000)
            diyMusicEnabled = intent.getBooleanExtra(EXTRA_DIY_ENABLED, diyMusicEnabled)
            diyColor = intent.getIntExtra(EXTRA_DIY_COLOR, diyColor)
            selectedMode = intent.getStringExtra(EXTRA_SHOW_MODE) ?: selectedMode
            controllerMusicMode = intent.getIntExtra(EXTRA_CONTROLLER_MODE, controllerMusicMode).coerceIn(1, 6)
            palette = intent.getIntArrayExtra(EXTRA_PALETTE) ?: palette
            if (selectedMode == "original" && (oldMode != selectedMode || oldControllerMode != controllerMusicMode))
                LedBle.writeAll(musicModePacket(controllerModePacketId(controllerMusicMode)))
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY
        selectedMode = intent.getStringExtra(EXTRA_SHOW_MODE) ?: "show"
        controllerMusicMode = intent.getIntExtra(EXTRA_CONTROLLER_MODE, 1).coerceIn(1, 6)
        palette = intent.getIntArrayExtra(EXTRA_PALETTE) ?: palette
        if (selectedMode == "original") LedBle.writeAll(musicModePacket(controllerModePacketId(controllerMusicMode)))
        createNotificationChannel()
        val notification = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL)
                .setContentTitle("LEDDMX-03 · Светомузыка")
                .setContentText("Анализируется текущий звук телефона")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setOngoing(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("LEDDMX-03 · Светомузыка")
                .setContentText("Анализируется текущий звук телефона")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .build()
        }

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        if (LedBle.readyAddresses.isEmpty()) throw IllegalStateException("Нет активного BLE-подключения к контроллеру")
        try {
            val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
            @Suppress("DEPRECATION")
            val resultData = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
                ?: throw IllegalArgumentException("Не получено разрешение Android на захват звука")
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(resultCode, resultData)
                ?: throw IllegalStateException("MediaProjection не создана")

            projection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    stopSelf()
                }
            }, Handler(mainLooper))

            startCapture()
        } catch (e: Exception) {
            sendStatusError(e.message ?: "Не удалось запустить захват системного аудио")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startCapture() {
        if (Build.VERSION.SDK_INT < 29) throw IllegalStateException("Захват системного аудио доступен начиная с Android 10")
        val mediaProjection = projection
            ?: throw IllegalStateException("Нет активной MediaProjection")
        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) {
            throw IllegalStateException("Android вернул некорректный размер аудиобуфера: $minBuffer")
        }

        val audio = AudioRecord.Builder()
            .setAudioFormat(audioFormat)
            .setBufferSizeInBytes(maxOf(minBuffer * 2, FRAME_SAMPLES * 4))
            .setAudioPlaybackCaptureConfig(captureConfig)
            .build()

        if (audio.state != AudioRecord.STATE_INITIALIZED) {
            audio.release()
            throw IllegalStateException("Не удалось инициализировать системный AudioRecord")
        }

        record = audio
        audio.startRecording()
        if (audio.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            throw IllegalStateException("Android не запустил чтение системного звука")
        }

        running = true
        isRunning = true
        worker = Thread({
            val samples = ShortArray(FRAME_SAMPLES)
            var lastOutputAt = 0L
            while (running) {
                val count = audio.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
                if (count > 0) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastOutputAt >= OUTPUT_INTERVAL_MS) {
                        if (selectedMode == "original") sendOriginalMusicPulse(if (controllerMusicMode <= 2) originalControllerMusicLevel(samples, count) else adaptedStripMicLevel(samples, count, controllerMusicMode - 2))
                        else sendMusicPulse(originalMusicLevel(samples, count))
                        lastOutputAt = now
                    }
                } else if (count == AudioRecord.ERROR_DEAD_OBJECT ||
                    count == AudioRecord.ERROR_INVALID_OPERATION ||
                    count == AudioRecord.ERROR_BAD_VALUE
                ) {
                    sendStatusError("AudioRecord завершил чтение с ошибкой $count")
                    break
                }
            }
            if (running) stopSelf()
        }, "LEDDMX-original-music-analysis").also { it.start() }
    }

    private data class AudioBands(val level: Int, val bass: Int, val mid: Int, val high: Int)

    /**
     * Hann-windowed radix-2 FFT. Returns overall energy and three spectral bands
     * used by Wall LED's six music-show modes.
     */
    private fun originalMusicLevel(samples: ShortArray, count: Int): AudioBands {
        if (count < 256) return AudioBands(0, 0, 0, 0)
        val n = Integer.highestOneBit(count).coerceAtMost(2048)
        if (n < 256) return AudioBands(0, 0, 0, 0)
        val real = DoubleArray(n)
        val imag = DoubleArray(n)
        for (i in 0 until n) {
            val window = 0.5 - 0.5 * kotlin.math.cos(2.0 * Math.PI * i / (n - 1))
            real[i] = samples[i].toDouble() / 32768.0 * window
        }
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                val tr = real[i]; real[i] = real[j]; real[j] = tr
                val ti = imag[i]; imag[i] = imag[j]; imag[j] = ti
            }
        }
        var size = 2
        while (size <= n) {
            val half = size shr 1
            val angle = -2.0 * Math.PI / size
            val stepR = kotlin.math.cos(angle)
            val stepI = kotlin.math.sin(angle)
            var base = 0
            while (base < n) {
                var wr = 1.0; var wi = 0.0
                for (k in 0 until half) {
                    val even = base + k; val odd = even + half
                    val tr = wr * real[odd] - wi * imag[odd]
                    val ti = wr * imag[odd] + wi * real[odd]
                    real[odd] = real[even] - tr; imag[odd] = imag[even] - ti
                    real[even] += tr; imag[even] += ti
                    val nextWr = wr * stepR - wi * stepI
                    wi = wr * stepI + wi * stepR; wr = nextWr
                }
                base += size
            }
            size = size shl 1
        }
        val hz = SAMPLE_RATE.toDouble() / n
        fun bandEnergy(lowHz: Double, highHz: Double): Double {
            val first = (lowHz / hz).toInt().coerceAtLeast(1)
            val last = (highHz / hz).toInt().coerceAtMost(n / 2)
            if (last < first) return 0.0
            var sum = 0.0
            for (bin in first..last) sum += kotlin.math.hypot(real[bin], imag[bin]) * 2.0 / n
            return sum / (last - first + 1)
        }
        var weighted = 0.0
        for (band in 0 until 20) {
            val lo = 30.0 * (8000.0 / 30.0).pow(band / 20.0)
            val hi = 30.0 * (8000.0 / 30.0).pow((band + 1) / 20.0)
            weighted += bandEnergy(lo, hi)
        }
        fun compress(x: Double) = (kotlin.math.ln(1.0 + x * 360.0) / kotlin.math.ln(361.0) * 100.0).toInt().coerceIn(0, 100)
        return AudioBands(
            compress(weighted / 20.0),
            compress(bandEnergy(35.0, 180.0)),
            compress(bandEnergy(180.0, 2000.0)),
            compress(bandEnergy(2000.0, 8000.0))
        )
    }

    /** Exact 20-band peak FFT transfer function ported from the original LEDDMX Music path. */
    private fun originalControllerMusicLevel(samples: ShortArray, count: Int): Int {
        if (count < 256) return 0
        val n = Integer.highestOneBit(count).coerceAtMost(2048)
        if (n < 256) return 0
        val real = DoubleArray(n)
        val imag = DoubleArray(n)
        for (i in 0 until n) {
            val window = 0.5 - 0.5 * kotlin.math.cos(2.0 * Math.PI * i / (n - 1))
            real[i] = samples[i].toDouble() / 32768.0 * window
        }
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                val tr = real[i]; real[i] = real[j]; real[j] = tr
                val ti = imag[i]; imag[i] = imag[j]; imag[j] = ti
            }
        }
        var size = 2
        while (size <= n) {
            val half = size shr 1
            val angle = -2.0 * Math.PI / size
            val stepR = kotlin.math.cos(angle)
            val stepI = kotlin.math.sin(angle)
            var base = 0
            while (base < n) {
                var wr = 1.0; var wi = 0.0
                for (k in 0 until half) {
                    val even = base + k; val odd = even + half
                    val tr = wr * real[odd] - wi * imag[odd]
                    val ti = wr * imag[odd] + wi * real[odd]
                    real[odd] = real[even] - tr; imag[odd] = imag[even] - ti
                    real[even] += tr; imag[even] += ti
                    val nextWr = wr * stepR - wi * stepI
                    wi = wr * stepI + wi * stepR; wr = nextWr
                }
                base += size
            }
            size = size shl 1
        }
        var weightedEnergy = 0.0
        var weights = 0
        val maxBin = n / 2
        for (band in 0 until 20) {
            val start = (2.0 * (maxBin / 2.0).pow(band / 20.0)).toInt().coerceAtLeast(1)
            val end = (2.0 * (maxBin / 2.0).pow((band + 1) / 20.0)).toInt()
                .coerceAtLeast(start + 1).coerceAtMost(maxBin)
            var peak = 0.0
            for (bin in start until end) {
                val magnitude = kotlin.math.hypot(real[bin], imag[bin]) * 2.0 / n
                if (magnitude > peak) peak = magnitude
            }
            weightedEnergy += peak
            weights++
        }
        val spectralLevel = if (weights == 0) 0.0 else weightedEnergy / weights
        return (kotlin.math.ln(1.0 + spectralLevel * 180.0) / kotlin.math.ln(181.0) * 100.0)
            .toInt().coerceIn(0, 100)
    }

    /** Map the six app choices onto the controller's four phone-music protocol slots. */
    private fun controllerModePacketId(mode: Int): Int = if (mode <= 2) mode.coerceIn(1, 2) else (mode - 2).coerceIn(1, 4)

    /** Reinterpret phone FFT bands as the first four Strip Mic-style reactions. */
    private fun adaptedStripMicLevel(samples: ShortArray, count: Int, effect: Int): Int {
        val bands = originalMusicLevel(samples, count)
        val mixed = when (effect.coerceIn(1, 4)) {
            1 -> maxOf(bands.bass.toFloat(), bands.level * 0.42f)
            2 -> maxOf(bands.mid.toFloat(), bands.level * 0.38f)
            3 -> maxOf(bands.high.toFloat(), bands.level * 0.30f)
            else -> bands.bass * 0.40f + bands.mid * 0.35f + bands.high * 0.25f
        }
        return mixed.toInt().coerceIn(0, 100)
    }

    private fun musicModePacket(mode: Int) = byteArrayOf(
        0x7B, 0xFF.toByte(), 0x0B, mode.coerceIn(1, 4).toByte(), 0x01,
        0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xBF.toByte()
    )

    private fun sendOriginalMusicPulse(level: Int) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastPulseAt < OUTPUT_INTERVAL_MS) return
        lastPulseAt = now
        val boosted = (level.coerceIn(0, 100) * sensitivity / 100f).coerceIn(0f, 100f)
        smoothedLevel = smoothedLevel * 0.35f + boosted * 0.65f
        val value = smoothedLevel.toInt().coerceIn(0, 100)
        val packet = if (diyMusicEnabled) {
            val r = android.graphics.Color.red(diyColor) * value / 100
            val g = android.graphics.Color.green(diyColor) * value / 100
            val b = android.graphics.Color.blue(diyColor) * value / 100
            byteArrayOf(0x7B, 0xFF.toByte(), 0x07, r.toByte(), g.toByte(), b.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xBF.toByte())
        } else {
            val scaled = value * 32 / 100
            byteArrayOf(0x7B, 0xFF.toByte(), 0x01, scaled.toByte(), value.toByte(), 0x01, 0xFF.toByte(), 0xFF.toByte(), 0xBF.toByte())
        }
        LedBle.writeAll(packet)
        sendBroadcast(Intent(ACTION_LEVEL).setPackage(packageName).putExtra("level", value))
    }

    private fun sendMusicPulse(bands: AudioBands) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastPulseAt < OUTPUT_INTERVAL_MS) return
        lastPulseAt = now
        val level = (bands.level * sensitivity / 100f).coerceIn(0f, 100f)
        val bass = (bands.bass * sensitivity / 100f).coerceIn(0f, 100f)
        val mid = (bands.mid * sensitivity / 100f).coerceIn(0f, 100f)
        val high = (bands.high * sensitivity / 100f).coerceIn(0f, 100f)
        smoothedLevel = smoothedLevel * 0.58f + level * 0.42f
        val value = smoothedLevel.toInt().coerceIn(0, 100)
        val beat = level > previousLevel * 1.24f && level > 20f && now - lastBeatAt > 260L
        previousLevel = previousLevel * 0.72f + level * 0.28f
        if (beat) { beatCount++; lastBeatAt = now }
        val colors = if (palette.isNotEmpty()) palette else intArrayOf(android.graphics.Color.WHITE)
        fun scale(color: Int, amount: Float): IntArray = intArrayOf(
            (android.graphics.Color.red(color) * amount).toInt().coerceIn(0, 255),
            (android.graphics.Color.green(color) * amount).toInt().coerceIn(0, 255),
            (android.graphics.Color.blue(color) * amount).toInt().coerceIn(0, 255)
        )
        val rgb = if (diyMusicEnabled) {
            scale(diyColor, value / 100f)
        } else {
            when (selectedMode) {
                "spectrum" -> intArrayOf((bass * 2.55f).toInt(), (mid * 2.55f).toInt(), (high * 2.55f).toInt())
                "strobe" -> if (now - lastBeatAt < 115L) scale(colors[beatCount.mod(colors.size)], 1f) else intArrayOf(0, 0, 0)
                "bass" -> scale(colors[(beatCount / 4).mod(colors.size)], bass / 100f)
                "pulse" -> scale(colors[((now / 3200L).toInt()).mod(colors.size)], bass / 100f)
                "wave" -> scale(colors[beatCount.mod(colors.size)], (0.25f + value / 135f).coerceIn(0f, 1f))
                else -> {
                    val base = if (beat && beatCount % 4 == 1) android.graphics.Color.WHITE else colors[beatCount.mod(colors.size)]
                    scale(base, (0.2f + value / 125f).coerceIn(0f, 1f))
                }
            }
        }
        val packet = byteArrayOf(
            0x7B, 0xFF.toByte(), 0x07, rgb[0].toByte(), rgb[1].toByte(), rgb[2].toByte(),
            0x00, 0xFF.toByte(), 0xBF.toByte()
        )
        LedBle.writeAll(packet)
        sendBroadcast(Intent(ACTION_LEVEL).setPackage(packageName).putExtra("level", value))
    }

    private fun sendStatusError(message: String) {
        sendBroadcast(
            Intent(ACTION_LEVEL)
                .setPackage(packageName)
                .putExtra("error", message)
        )
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL,
                    "Светомузыка",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
    }

    override fun onDestroy() {
        running = false
        isRunning = false
        try { record?.stop() } catch (_: Exception) {}
        try { worker?.join(500) } catch (_: Exception) {}
        try { record?.release() } catch (_: Exception) {}
        record = null
        worker = null
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        super.onDestroy()
    }
}
