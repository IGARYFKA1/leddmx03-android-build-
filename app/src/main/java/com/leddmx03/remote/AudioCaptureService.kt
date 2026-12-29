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
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val CHANNEL = "audio_capture"
        private const val NOTIFICATION_ID = 41
        private const val SAMPLE_RATE = 44100
        private const val FRAME_SAMPLES = 2048
        private const val OUTPUT_INTERVAL_MS = 100L
    }

    @Volatile private var running = false
    private var record: AudioRecord? = null
    private var projection: MediaProjection? = null
    private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (running) return START_NOT_STICKY
        if (intent == null) return START_NOT_STICKY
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

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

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
        worker = Thread({
            val samples = ShortArray(FRAME_SAMPLES)
            var lastOutputAt = 0L
            while (running) {
                val count = audio.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
                if (count > 0) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastOutputAt >= OUTPUT_INTERVAL_MS) {
                        val level = originalMusicLevel(samples, count)
                        sendBroadcast(
                            Intent(ACTION_LEVEL)
                                .setPackage(packageName)
                                .putExtra("music_level", level)
                        )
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
        }, "LEDDMX-original-music-analysis").also { it.start() }
    }

    /**
     * Port of MusicFragment$46.run() + MusicFragment$41.handleMessage().
     * Use Long multiplication to avoid the original Java short*short overflow.
     */
    private fun originalMusicLevel(samples: ShortArray, count: Int): Int {
        if (count <= 0) return 0
        var energy = 0.0
        for (i in 0 until count) {
            val value = samples[i].toDouble()
            energy += value * value
        }
        val meanSquare = energy / count
        return (meanSquare.pow(0.24) - 10.0)
            .toInt()
            .coerceIn(0, 100)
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
