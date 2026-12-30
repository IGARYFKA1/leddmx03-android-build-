package com.leddmx03.remote

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.widget.Toast
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebView

/**
 * Hosts the same page as the desktop version in a WebView. Android's WebView has no
 * Web Bluetooth, so the page talks to the strip through [LedBle], exposed as `window.AndroidBle`.
 */
class MainActivity : Activity() {
    private lateinit var web: WebView
    private var pendingMic: PermissionRequest? = null
    private var askedNotifications = false
    private data class PhoneMusicConfig(val sensitivity: Int, val diy: Boolean, val color: Int, val mode: String, val palette: IntArray, val controllerMode: Int)
    private var pendingMusicConfig: PhoneMusicConfig? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        actionBar?.hide() // the page has its own header
        web = WebView(this)
        setContentView(web)

        web.settings.javaScriptEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.settings.domStorageEnabled = true // saved scenes and schedules
        LedBle.init(this)
        LedBle.js = { js -> runOnUiThread { web.evaluateJavascript(js, null) } }
        web.addJavascriptInterface(Bridge(), "AndroidBle")

        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                if (PermissionRequest.RESOURCE_AUDIO_CAPTURE !in request.resources) {
                    request.deny()
                } else if (has(Manifest.permission.RECORD_AUDIO)) {
                    request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                } else {
                    pendingMic = request
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
                }
            }
        }

        // An https base URL makes the page a secure context, which getUserMedia requires.
        val html = assets.open("index.html").bufferedReader().use { it.readText() }
        web.loadDataWithBaseURL("https://wallled.app/", html, "text/html", "utf-8", null)

        val filter = android.content.IntentFilter(AudioCaptureService.ACTION_LEVEL)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(audioReceiver, filter, RECEIVER_NOT_EXPORTED)
        else {
            @Suppress("DEPRECATION")
            registerReceiver(audioReceiver, filter)
        }

        if (!LedBle.hasPermissions()) requestPermissions(LedBle.PERMISSIONS, REQ_BT)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PROJECTION) {
            val config = pendingMusicConfig
            pendingMusicConfig = null
            if (resultCode == RESULT_OK && data != null && config != null) {
                val addresses = LedBle.readyAddresses.toTypedArray()
                if (addresses.isEmpty()) {
                    web.evaluateJavascript("window.onNativeAudioLevel && window.onNativeAudioLevel(0, 'Сначала подключите LEDDMX-контроллер')", null)
                    return
                }
                val intent = Intent(this, AudioCaptureService::class.java).apply {
                    putExtra(AudioCaptureService.EXTRA_RESULT_CODE, resultCode)
                    putExtra(AudioCaptureService.EXTRA_RESULT_DATA, data)
                    putExtra(AudioCaptureService.EXTRA_DEVICE_ADDRESSES, addresses)
                    putExtra(AudioCaptureService.EXTRA_SENSITIVITY, config.sensitivity)
                    putExtra(AudioCaptureService.EXTRA_DIY_ENABLED, config.diy)
                    putExtra(AudioCaptureService.EXTRA_DIY_COLOR, config.color)
                    putExtra(AudioCaptureService.EXTRA_SHOW_MODE, config.mode)
                    putExtra(AudioCaptureService.EXTRA_PALETTE, config.palette)
                    putExtra(AudioCaptureService.EXTRA_CONTROLLER_MODE, config.controllerMode)
                }
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
            } else web.evaluateJavascript("window.onNativeAudioLevel && window.onNativeAudioLevel(0, 'Захват аудио отменён')", null)
        }
    }

    private val audioReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            val error = intent?.getStringExtra("error")
            val level = intent?.getIntExtra("level", 0) ?: 0
            val js = if (error != null) "window.onNativeAudioLevel && window.onNativeAudioLevel(0, ${org.json.JSONObject.quote(error)})"
                else "window.onNativeAudioLevel && window.onNativeAudioLevel($level, null)"
            runOnUiThread { if (::web.isInitialized) web.evaluateJavascript(js, null) }
        }
    }

    private fun beginSystemMusic(sensitivity: Int, diy: Boolean, color: Int, mode: String, paletteCsv: String, controllerMode: Int) {
        if (LedBle.readyAddresses.isEmpty()) {
            Toast.makeText(this, "Сначала подключите контроллер", Toast.LENGTH_SHORT).show()
            return
        }
        pendingMusicConfig = PhoneMusicConfig(sensitivity.coerceIn(50, 1000), diy, color, mode, parsePalette(paletteCsv), controllerMode.coerceIn(0, 3))
        if (!has(Manifest.permission.RECORD_AUDIO)) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_CAPTURE_AUDIO)
            return
        }
        launchProjectionForPendingMusic()
    }

    private fun parsePalette(csv: String): IntArray {
        val parsed = csv.split(',').mapNotNull { try { android.graphics.Color.parseColor(it.trim()) } catch (_: Exception) { null } }
        return (parsed.ifEmpty { listOf(android.graphics.Color.RED, android.graphics.Color.GREEN, android.graphics.Color.BLUE) }).toIntArray()
    }

    private fun launchProjectionForPendingMusic() {
        if (pendingMusicConfig == null) return
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(manager.createScreenCaptureIntent(), REQ_PROJECTION)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        if (code == REQ_CAPTURE_AUDIO) {
            if (has(Manifest.permission.RECORD_AUDIO)) launchProjectionForPendingMusic()
            else web.evaluateJavascript("window.onNativeAudioLevel && window.onNativeAudioLevel(0, 'Нет разрешения на захват аудио')", null)
            return
        }
        if (code == REQ_MIC) {
            val req = pendingMic ?: return
            pendingMic = null
            if (has(Manifest.permission.RECORD_AUDIO)) req.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
            else req.deny()
        }
    }

    override fun onDestroy() {
        LedBle.js = null
        try { unregisterReceiver(audioReceiver) } catch (_: Exception) {}
        web.destroy()
        super.onDestroy()
    }

    private fun has(perm: String) = checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED

    inner class Bridge {
        @JavascriptInterface
        fun connect(key: String) {
            if (!LedBle.hasPermissions()) runOnUiThread { requestPermissions(LedBle.PERMISSIONS, REQ_BT) }
            LedBle.connect(key)
        }

        @JavascriptInterface
        fun disconnect(key: String) = LedBle.disconnect(key)

        @JavascriptInterface
        fun write(key: String, hex: String) = LedBle.write(key, hex)

        /** The page's schedules as JSON; alarms run them, also while the app is closed. */
        @JavascriptInterface
        fun setSchedules(json: String) {
            Schedules.save(this@MainActivity, json)
            if (json.length > 2 && !has(Manifest.permission.POST_NOTIFICATIONS) && !askedNotifications) {
                askedNotifications = true
                runOnUiThread { requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFY) }
            }
        }

        @JavascriptInterface
        fun startSystemMusic(sensitivity: Int, diy: Boolean, colorHex: String, mode: String, paletteCsv: String, controllerMode: Int) {
            val color = try { android.graphics.Color.parseColor(colorHex) } catch (_: Exception) { android.graphics.Color.WHITE }
            runOnUiThread { beginSystemMusic(sensitivity, diy, color, mode, paletteCsv, controllerMode) }
        }

        @JavascriptInterface
        fun configureSystemMusic(sensitivity: Int, diy: Boolean, colorHex: String, mode: String, paletteCsv: String, controllerMode: Int) {
            val color = try { android.graphics.Color.parseColor(colorHex) } catch (_: Exception) { android.graphics.Color.WHITE }
            val config = PhoneMusicConfig(sensitivity.coerceIn(50, 1000), diy, color, mode, parsePalette(paletteCsv), controllerMode.coerceIn(0, 3))
            if (AudioCaptureService.isRunning) {
                val i = Intent(this@MainActivity, AudioCaptureService::class.java).apply {
                    action = AudioCaptureService.ACTION_CONFIG
                    putExtra(AudioCaptureService.EXTRA_SENSITIVITY, config.sensitivity)
                    putExtra(AudioCaptureService.EXTRA_DIY_ENABLED, config.diy)
                    putExtra(AudioCaptureService.EXTRA_DIY_COLOR, config.color)
                    putExtra(AudioCaptureService.EXTRA_SHOW_MODE, config.mode)
                    putExtra(AudioCaptureService.EXTRA_PALETTE, config.palette)
                    putExtra(AudioCaptureService.EXTRA_CONTROLLER_MODE, config.controllerMode)
                }
                startService(i)
            } else pendingMusicConfig = config
        }

        @JavascriptInterface
        fun stopSystemMusic() { stopService(Intent(this@MainActivity, AudioCaptureService::class.java)) }

        @JavascriptInterface
        fun keepScreenOn(on: Boolean) = runOnUiThread {
            if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private companion object {
        const val REQ_BT = 1
        const val REQ_MIC = 2
        const val REQ_NOTIFY = 3
        const val REQ_PROJECTION = 4
        const val REQ_CAPTURE_AUDIO = 5
    }
}
