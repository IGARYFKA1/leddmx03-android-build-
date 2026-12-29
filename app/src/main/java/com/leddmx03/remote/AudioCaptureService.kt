package com.leddmx03.remote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothManager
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
        const val ACTION_SET_MODE = "com.leddmx03.remote.SET_MUSIC_MODE"
        const val ACTION_CONFIG = "com.leddmx03.remote.CONFIG_MUSIC"
        const val EXTRA_SENSITIVITY = "music_sensitivity"
        const val EXTRA_DIY_ENABLED = "music_diy_enabled"
        const val EXTRA_DIY_COLOR = "music_diy_color"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_DEVICE_ADDRESSES = "device_addresses"
        const val EXTRA_MUSIC_MODE = "music_mode"
        private val SERVICE_UUID = java.util.UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb")
        private val CHARACTERISTIC_UUID = java.util.UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb")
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
    private val gattByAddress = java.util.concurrent.ConcurrentHashMap<String, BluetoothGatt>()
    private val characteristicByAddress = java.util.concurrent.ConcurrentHashMap<String, BluetoothGattCharacteristic>()
    @Volatile private var selectedMode = 0
    @Volatile private var lastPulseAt = 0L
    @Volatile private var sensitivity = 220
    @Volatile private var diyMusicEnabled = false
    @Volatile private var diyColor = android.graphics.Color.WHITE
    @Volatile private var smoothedLevel = 0f

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) return START_NOT_STICKY
        if (intent.action == ACTION_SET_MODE) {
            selectedMode = intent.getIntExtra(EXTRA_MUSIC_MODE, selectedMode).coerceIn(0, 3)
            gattByAddress.keys.toList().forEach { sendControllerPacket(it, musicModePacket(selectedMode)) }
            return START_NOT_STICKY
        }
        if (intent.action == ACTION_CONFIG) {
            sensitivity = intent.getIntExtra(EXTRA_SENSITIVITY, sensitivity).coerceIn(50, 400)
            diyMusicEnabled = intent.getBooleanExtra(EXTRA_DIY_ENABLED, diyMusicEnabled)
            diyColor = intent.getIntExtra(EXTRA_DIY_COLOR, diyColor)
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY
        selectedMode = intent.getIntExtra(EXTRA_MUSIC_MODE, 0).coerceIn(0, 3)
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

        connectControllers(intent.getStringArrayExtra(EXTRA_DEVICE_ADDRESSES) ?: emptyArray())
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
                        sendMusicPulse(level)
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
     * Phone Music mode: the original app fed Visualizer FFT frames into
     * VisualizerView.updateVisualizer(). The system-playback source has no
     * MediaPlayer audio session, so perform the equivalent spectral analysis
     * directly on captured PCM: Hann window + radix-2 FFT + 20 logarithmic
     * bands. Return a 0..100 pulse level for setMusicBrightness().
     */
    private fun originalMusicLevel(samples: ShortArray, count: Int): Int {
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
                var wr = 1.0
                var wi = 0.0
                for (k in 0 until half) {
                    val even = base + k
                    val odd = even + half
                    val tr = wr * real[odd] - wi * imag[odd]
                    val ti = wr * imag[odd] + wi * real[odd]
                    real[odd] = real[even] - tr
                    imag[odd] = imag[even] - ti
                    real[even] += tr
                    imag[even] += ti
                    val nextWr = wr * stepR - wi * stepI
                    wi = wr * stepI + wi * stepR
                    wr = nextWr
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
            val end = (2.0 * (maxBin / 2.0).pow((band + 1) / 20.0)).toInt().coerceAtLeast(start + 1)
                .coerceAtMost(maxBin)
            var peak = 0.0
            for (bin in start until end) {
                val magnitude = kotlin.math.hypot(real[bin], imag[bin]) * 2.0 / n
                if (magnitude > peak) peak = magnitude
            }
            weightedEnergy += peak
            weights++
        }
        val spectralLevel = if (weights == 0) 0.0 else weightedEnergy / weights
        // Log compression keeps quiet playback responsive without clipping peaks.
        return (kotlin.math.ln(1.0 + spectralLevel * 180.0) / kotlin.math.ln(181.0) * 100.0)
            .toInt().coerceIn(0, 100)
    }

    /**
     * The Activity owns the UI only. BLE links and music output are owned by
     * this foreground service, so they survive Activity destruction.
     */
    @Suppress("MissingPermission")
    private fun connectControllers(addresses: Array<String>) {
        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            sendStatusError("Нет разрешения Bluetooth Connect для фоновой службы")
            return
        }
        val adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
            ?: run { sendStatusError("Bluetooth-адаптер недоступен"); return }
        addresses.distinct().forEach { address ->
            if (gattByAddress.containsKey(address)) return@forEach
            try {
                val device = adapter.getRemoteDevice(address)
                val gatt = if (Build.VERSION.SDK_INT >= 23)
                    device.connectGatt(this, false, controllerCallback, BluetoothDevice.TRANSPORT_LE)
                else device.connectGatt(this, false, controllerCallback)
                if (gatt != null) gattByAddress[address] = gatt
            } catch (e: Exception) {
                sendStatusError("Не удалось подключить $address: ${e.message}")
            }
        }
        if (addresses.isEmpty()) sendStatusError("Не переданы адреса подключённых контроллеров для Music")
    }

    private val controllerCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                try { gatt.discoverServices() } catch (_: Exception) {}
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                val address = gatt.device.address
                characteristicByAddress.remove(address)
                gattByAddress.remove(address)
                try { gatt.close() } catch (_: Exception) {}
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            val characteristic = gatt.getService(SERVICE_UUID)?.getCharacteristic(CHARACTERISTIC_UUID)
                ?: return
            characteristicByAddress[gatt.device.address] = characteristic
            sendControllerPacket(gatt.device.address, musicModePacket(selectedMode))
        }
    }

    private fun musicModePacket(mode: Int) = byteArrayOf(
        0x7B, 0xFF.toByte(), 0x0B, mode.coerceIn(0, 3).toByte(), 0x01,
        0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xBF.toByte()
    )

    private fun sendMusicPulse(level: Int) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastPulseAt < OUTPUT_INTERVAL_MS) return
        lastPulseAt = now
        val boosted = (level.coerceIn(0, 100) * sensitivity / 100f).coerceIn(0f, 100f)
        smoothedLevel = smoothedLevel * 0.58f + boosted * 0.42f
        val value = smoothedLevel.toInt().coerceIn(0, 100)
        val packet = if (diyMusicEnabled) {
            val r = android.graphics.Color.red(diyColor) * value / 100
            val g = android.graphics.Color.green(diyColor) * value / 100
            val b = android.graphics.Color.blue(diyColor) * value / 100
            byteArrayOf(0x7B,0xFF.toByte(),0x07,r.toByte(),g.toByte(),b.toByte(),0xFF.toByte(),0xFF.toByte(),0xBF.toByte())
        } else {
            val scaled = value * 32 / 100
            byteArrayOf(
                0x7B, 0xFF.toByte(), 0x01, scaled.toByte(), value.toByte(), 0x01,
                0xFF.toByte(), 0xFF.toByte(), 0xBF.toByte()
            )
        }
        gattByAddress.keys.toList().forEach { address ->
            sendControllerPacket(address, packet)
        }
    }

    @Suppress("DEPRECATION", "MissingPermission")
    private fun sendControllerPacket(address: String, packet: ByteArray) {
        val gatt = gattByAddress[address] ?: return
        val characteristic = characteristicByAddress[address] ?: return
        try {
            characteristic.value = packet
            characteristic.writeType =
                if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0)
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            gatt.writeCharacteristic(characteristic)
        } catch (_: Exception) { }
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
        characteristicByAddress.clear()
        gattByAddress.values.toList().forEach { try { it.disconnect(); it.close() } catch (_: Exception) {} }
        gattByAddress.clear()
        super.onDestroy()
    }
}
