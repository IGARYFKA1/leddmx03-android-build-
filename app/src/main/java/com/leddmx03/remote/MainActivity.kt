package com.leddmx03.remote

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.projection.MediaProjectionManager
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import java.util.UUID

class MainActivity : Activity() {
    private val serviceId = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb")
    private val charId = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb")
    private val remotes = LinkedHashMap<String, Remote>()
    private lateinit var adapter: BluetoothAdapter
    private lateinit var list: LinearLayout
    private lateinit var status: TextView
    private lateinit var log: TextView
    private lateinit var rgbInputs: Array<EditText>
    private var syncingRgbInputs = false
    private lateinit var wheel: ColorWheel
    private lateinit var favoriteList: LinearLayout
    private var brightness = 100
    private var brightnessControl: SeekBar? = null
    private var effectSpeed = 50
    private var effectCategory = "all"
    private var selectedFamily: String? = null
    private var diySteps = 30
    private var diyPeriod = 10
    private val diyColors = mutableListOf(0xFFFF3030.toInt(),0xFFFFB52E.toInt(),0xFF35D978.toInt(),0xFF348CFF.toInt(),0xFFBD63FF.toInt())
    private var diyRunning = false
    private var diyStarted = 0L
    private var diyRunnable: Runnable? = null
    private lateinit var diyPalette: LinearLayout
    private lateinit var diyStatus: TextView
    private lateinit var diyPresetList: LinearLayout
    private var liveRunnable = Runnable { broadcast(colorPacket(rgb[0]*brightness/100,rgb[1]*brightness/100,rgb[2]*brightness/100)) }
    private lateinit var prefs: android.content.SharedPreferences
    private val rgb = intArrayOf(255,255,255)
    private val handler = Handler(Looper.getMainLooper())
    private var scanCallback: ScanCallback? = null
    private var audioReceiver: BroadcastReceiver? = null
    private var audioStarted = false
    private var phoneMusicMode = false
    private var selectedMusicMode = 1
    private var voiceSensitivity = 100
    private var musicDiyEnabled = false
    private var musicSensitivityValue = 220
    private var smoothedBass = 0f
    private var smoothedMid = 0f
    private var smoothedTreble = 0f
    private var busy = false
    private val pending = java.util.ArrayDeque<Pair<Remote, ByteArray>>()
    private val bg = Color.rgb(10, 14, 24)
    private val panel = Color.rgb(23, 30, 45)
    private val muted = Color.rgb(151, 164, 185)
    private val accent = Color.rgb(104, 119, 255)
    private val green = Color.rgb(70, 205, 151)

    private inner class Remote(val device: BluetoothDevice) {
        var gatt: BluetoothGatt? = null
        var ch: BluetoothGattCharacteristic? = null
        var connected = false
        var selected = true
        var lastSentColor: Int? = null
        var channelOrder: String
            get() = prefs.getString("channel_order_" + device.address, "RGB") ?: "RGB"
            set(value) { prefs.edit().putString("channel_order_" + device.address, value).apply() }
        var customName: String
            get() = prefs.getString("device_name_${device.address}", null) ?: ""
            set(value) { prefs.edit().putString("device_name_${device.address}", value).apply() }
        val displayName: String
            get() = customName.ifBlank { try { device.name ?: "LED контроллер" } catch (_:Exception) { "LED контроллер" } }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("leddmx_settings", MODE_PRIVATE)
        adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
        }
        val scroll = ScrollView(this).apply { clipToPadding = false; setPadding(0,0,0,18) }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(22), dp(20), dp(24))
        }
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(-1,0,1f))
        setContentView(root)

        body.addView(text("LEDDMX-03", 29, Color.WHITE, true))
        body.addView(text("SMART LIGHT CONTROL", 11, accent, true))
        val statusCard = card()
        status = text("Bluetooth готов к работе", 14, Color.WHITE, true)
        statusCard.addView(status)
        body.addView(statusCard, margin(-1,-2,0,16,0,0))
        body.addView(button("⌕    Найти контроллеры", true) { scan() }, margin(-1,dp(54),0,0,0,18))

        body.addView(sectionTitle("Устройства", "Выбери контроллеры для группового управления"))
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(list)
        body.addView(button("Освободить все контроллеры", false) {
            remotes.values.toList().forEach { release(it) }
            say("Соединения закрываются. После отключения другой телефон сможет подключиться, если контроллер поддерживает последовательных клиентов.")
        }, margin(-1,dp(46),0,8,0,20))

        body.addView(sectionTitle("Цвет и яркость", "Настрой RGB и отправь цвет выбранным устройствам"))
        val colorCard = card()
        wheel = ColorWheel(this).apply { onPick = { c -> setRgb(Color.red(c),Color.green(c),Color.blue(c),true) } }
        colorCard.addView(wheel, LinearLayout.LayoutParams(-1,dp(270)))
        colorCard.addView(text("Яркость",13,Color.WHITE,true))
        val bright = SeekBar(this).apply {
            max=100; progress=100
            setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s:SeekBar?,v:Int,user:Boolean) {
                    brightness=v; updateColorPreview(); if(user) queueLiveColor()
                }
                override fun onStartTrackingTouch(s:SeekBar?) {}
                override fun onStopTrackingTouch(s:SeekBar?) {}
            })
        }
        brightnessControl = bright
        colorCard.addView(bright)
        colorCard.addView(sectionTitle("Готовые цвета","Нажми для моментального применения"))
        val presetGrid = GridLayout(this).apply { columnCount=6 }
        val presetData = arrayOf(
            "Красный" to 0xFFFF3030.toInt(),"Оранжевый" to 0xFFFF9D24.toInt(),
            "Жёлтый" to 0xFFFFE34B.toInt(),"Зелёный" to 0xFF36D978.toInt(),
            "Синий" to 0xFF348CFF.toInt(),"Фиолетовый" to 0xFFBD63FF.toInt(),
            "Розовый" to 0xFFFF65B5.toInt(),"Белый" to Color.WHITE,
            "Бирюза" to 0xFF7FFFE5.toInt(),"Тёплый" to 0xFFFFC5A0.toInt(),
            "Холодный" to 0xFF7893B8.toInt(),"Выкл." to Color.BLACK
        )
        presetData.forEach { p ->
            val swatch = View(this).apply {
                background=rounded(p.second,9)
                contentDescription=p.first
                setOnClickListener { setRgb(Color.red(p.second),Color.green(p.second),Color.blue(p.second),true) }
            }
            presetGrid.addView(swatch,GridLayout.LayoutParams().apply {
                width=0; height=dp(34); columnSpec=GridLayout.spec(GridLayout.UNDEFINED,1f)
                setMargins(dp(3),dp(3),dp(3),dp(3))
            })
        }
        colorCard.addView(presetGrid)
        colorCard.addView(sectionTitle("Избранное","Долгое нажатие удаляет сохранённый цвет"))
        favoriteList = LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL }
        colorCard.addView(favoriteList)
        colorCard.addView(button("＋ Сохранить цвет",false) { saveFavorite() })
        renderFavorites()
        val labels = arrayOf("R","G","B")
        rgbInputs = Array(3) { i ->
            val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            line.addView(text(labels[i],13,muted,true),LinearLayout.LayoutParams(dp(34),-2))
            val field = EditText(this).apply {
                inputType=android.text.InputType.TYPE_CLASS_NUMBER
                setSingleLine(true);setTextColor(Color.WHITE);setHintTextColor(muted)
                setText(rgb[i].toString());textSize=15f
                filters=arrayOf(android.text.InputFilter.LengthFilter(3))
                setPadding(dp(10),dp(4),dp(10),dp(4))
                background=rounded(Color.rgb(38,47,65),8)
                addTextChangedListener(object:android.text.TextWatcher {
                    override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int) {}
                    override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int) {
                        if(syncingRgbInputs)return
                        val value=s?.toString()?.toIntOrNull()
                        if(value!=null && value in 0..255) { rgb[i]=value;updateColorPreview();queueLiveColor() }
                    }
                    override fun afterTextChanged(s:android.text.Editable?) {}
                })
            }
            line.addView(field,LinearLayout.LayoutParams(dp(76),dp(42)))
            colorCard.addView(line,margin(-1,-2,0,6,0,0))
            field
        }
        colorCard.addView(text("Изменения цвета отправляются автоматически в выбранную группу.",12,muted))
        body.addView(colorCard, margin(-1,-2,0,0,0,20))

        body.addView(sectionTitle("Встроенные эффекты", "Полный каталог веб-пульта · 211 вариантов"))
        buildEffectsSection(body)
        body.addView(sectionTitle("Свой RGB DIY", "Собственная палитра и анимации"))
        buildDiySection(body)

        body.addView(sectionTitle("Журнал соединения", "Последние события BLE"))
        val logCard = card()
        log = text("Приложение готово.",12,muted)
        logCard.addView(log)
        body.addView(logCard)
        // Reorganize the long screen into short, independent feature tabs.
        val header = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20),dp(12),dp(20),dp(4)) }
        val original = (0 until body.childCount).map { body.getChildAt(it) }
        body.removeAllViews()
        root.removeAllViews()
        for (i in 0..3) header.addView(original[i])
        root.addView(header)
        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(6),dp(4),dp(6),dp(8)) }
        root.addView(tabs)
        val pageHost = FrameLayout(this)
        root.addView(pageHost, LinearLayout.LayoutParams(-1,0,1f))
        val pages = ArrayList<ScrollView>()
        val pageBodies = ArrayList<LinearLayout>()
        repeat(6) {
            val pageBody = LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(16),dp(12),dp(16),dp(22)) }
            val pageScroll = ScrollView(this).apply { clipToPadding=false; addView(pageBody) }
            pages.add(pageScroll); pageBodies.add(pageBody)
            pageHost.addView(pageScroll, FrameLayout.LayoutParams(-1,-1))
        }
        fun moveToPage(page:Int, indices:IntRange) { indices.forEach { pageBodies[page].addView(original[it]) } }
        moveToPage(0,4..6)   // devices
        moveToPage(1,7..8)   // color
        moveToPage(2,9..10)  // built-in effects
        moveToPage(3,11..12) // DIY
        moveToPage(5,13..14) // connection log
        val audioTitle=sectionTitle("Светомузыка","Реакция на звук, который воспроизводится другими приложениями")
        pageBodies[4].addView(audioTitle)
        val audioCard=card()
        audioCard.addView(text("Источник: весь доступный системный звук Android 10+ — музыка, видео и игры. Выбирать приложение не нужно.",13,Color.WHITE,true))
        audioCard.addView(text("В системном окне выбери «Весь экран», если Android предлагает выбор источника. После разрешения можно свернуть LEDDMX-03: захват продолжится в фоновой службе. Некоторые приложения могут запрещать захват аудио.",12,muted))
        val audioState=text("Voice: встроенный микрофон контроллера",13,muted,true)
        audioCard.addView(audioState)
        val modeTabs=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL }
        val voiceTab=button("Voice",true) { selectPhoneMusicMode(false,audioState,modeTabs) }
        val musicTab=button("Music",false) { selectPhoneMusicMode(true,audioState,modeTabs) }
        modeTabs.addView(voiceTab,LinearLayout.LayoutParams(0,dp(46),1f).apply { setMargins(0,0,dp(5),0) })
        modeTabs.addView(musicTab,LinearLayout.LayoutParams(0,dp(46),1f).apply { setMargins(dp(5),0,0,0) })
        audioCard.addView(modeTabs,margin(-1,-2,0,10,0,8))
        audioCard.addView(text("Режим реакции",13,Color.WHITE,true))
        val modeGrid=GridLayout(this).apply { columnCount=2 }
        for(mode in 1..4) {
            modeGrid.addView(button("♫   $mode",true) {
                selectedMusicMode=mode
                if(phoneMusicMode) {
                    setServiceMusicMode(mode-1)
                    if(!audioStarted) startAudioCapture()
                } else {
                    broadcast(voiceControlModePacket(mode-1))
                }
                say("Выбран режим $mode: ${if(phoneMusicMode) "Music" else "Voice"}")
            },GridLayout.LayoutParams().apply {
                width=0; height=dp(58); columnSpec=GridLayout.spec(GridLayout.UNDEFINED,1f)
                setMargins(dp(4),dp(4),dp(4),dp(4))
            })
        }
        audioCard.addView(modeGrid)
        audioCard.addView(text("Чувствительность Voice",13,Color.WHITE,true),margin(-1,-2,0,8,0,0))
        val sensitivityValue=text("100",13,muted)
        audioCard.addView(sensitivityValue)
        val sensitivity=SeekBar(this).apply {
            max=100; progress=100
            setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s:SeekBar?,v:Int,user:Boolean) {
                    sensitivityValue.text="$v"
                    if(user && !phoneMusicMode) { voiceSensitivity=v; broadcast(voiceSensitivityPacket(v)) }
                }
                override fun onStartTrackingTouch(s:SeekBar?) {}
                override fun onStopTrackingTouch(s:SeekBar?) {}
            })
        }
        audioCard.addView(sensitivity)
        audioCard.addView(text("Чувствительность Music",13,Color.WHITE,true),margin(-1,-2,0,12,0,0))
        val musicSensitivityValue=text("220%",13,muted)
        audioCard.addView(musicSensitivityValue)
        val musicSensitivity=SeekBar(this).apply {
            max=350; progress=170
            setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s:SeekBar?,v:Int,user:Boolean) {
                    val gain=v+50
                    this@MainActivity.musicSensitivityValue=gain
                    musicSensitivityValue.text="$gain%"
                    if(user) configureMusicService(gain, musicDiyEnabled, diyColors.firstOrNull() ?: Color.WHITE)
                }
                override fun onStartTrackingTouch(s:SeekBar?) {}
                override fun onStopTrackingTouch(s:SeekBar?) {}
            })
        }
        audioCard.addView(musicSensitivity)
        val musicDiySwitch=Switch(this).apply {
            text="DIY: дыхание выбранным цветом"
            setTextColor(Color.WHITE)
            isChecked=musicDiyEnabled
            setOnCheckedChangeListener { _, checked ->
                musicDiyEnabled=checked
                configureMusicService(this@MainActivity.musicSensitivityValue,checked,diyColors.firstOrNull() ?: Color.WHITE)
            }
        }
        audioCard.addView(musicDiySwitch,margin(-1,-2,0,8,0,0))
        audioCard.addView(button("Взять цвет №1 из DIY-палитры",false) {
            configureMusicService(this@MainActivity.musicSensitivityValue,musicDiyEnabled,diyColors.firstOrNull() ?: Color.WHITE)
            say("Цвет светомузыки обновлён из DIY-палитры")
        })
        audioCard.addView(text("DIY-дыхание использует первый цвет палитры DIY и изменяет его яркость по уровню музыки. Обычный Music оставляет штатный музыкальный эффект контроллера.",12,muted))
        audioCard.addView(text("Music захватывает системный звук после разрешения Android. После этого можно свернуть приложение и перейти в любое другое. Android и отдельные приложения могут ограничивать захват.",12,muted))
        audioCard.addView(button("▶ Запустить Music-захват",true) { selectPhoneMusicMode(true,audioState,modeTabs); startAudioCapture() },margin(-1,dp(48),0,8,0,4))
        audioCard.addView(button("■ Остановить Music-захват",false) { stopAudioCapture(); audioState.text="Music: остановлено" },margin(-1,dp(44),0,4,0,0))
        pageBodies[4].addView(audioCard,margin(-1,-2,0,0,0,18))
        val tabNames=arrayOf("Устройства","Цвет","Эффекты","DIY","Звук","Журнал")
        fun showTab(index:Int) {
            pages.forEachIndexed { i,v -> v.visibility=if(i==index) View.VISIBLE else View.GONE }
            for(i in 0 until tabs.childCount) {
                val b=tabs.getChildAt(i) as TextView
                b.setTextColor(if(i==index) Color.WHITE else muted)
                b.background=rounded(if(i==index) accent else panel,10)
            }
        }
        tabNames.forEachIndexed { index,label ->
            val tab=TextView(this).apply {
                text=label; textSize=11f; gravity=Gravity.CENTER; setTextColor(muted)
                setPadding(dp(3),dp(11),dp(3),dp(11))
                setOnClickListener { showTab(index) }
            }
            tabs.addView(tab,LinearLayout.LayoutParams(0,dp(42),1f).apply { setMargins(dp(2),0,dp(2),0) })
        }
        showTab(0)
        setContentView(root)
        registerAudioReceiver()
        askPermissions()
    }


    private fun startAudioCapture() {
        if (Build.VERSION.SDK_INT < 29) {
            say("Захват системного звука требует Android 10 или новее.")
            return
        }
        val manager=getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(manager.createScreenCaptureIntent(),7001)
    }

    private fun configureMusicService(gain:Int,diy:Boolean,color:Int) {
        if(!audioStarted) return
        val intent=Intent(this,AudioCaptureService::class.java)
            .setAction(AudioCaptureService.ACTION_CONFIG)
            .putExtra(AudioCaptureService.EXTRA_SENSITIVITY,gain.coerceIn(50,400))
            .putExtra(AudioCaptureService.EXTRA_DIY_ENABLED,diy)
            .putExtra(AudioCaptureService.EXTRA_DIY_COLOR,color)
        try { startService(intent) } catch(e:Exception) { say("Не удалось обновить настройки Music: ${e.message}") }
    }

    private fun setServiceMusicMode(mode:Int) {
        if(!audioStarted) return
        val intent=Intent(this,AudioCaptureService::class.java)
            .setAction(AudioCaptureService.ACTION_SET_MODE)
            .putExtra(AudioCaptureService.EXTRA_MUSIC_MODE,mode.coerceIn(0,3))
        try { startService(intent) } catch(e:Exception) { say("Не удалось сменить режим Music: ${e.message}") }
    }

    private fun stopAudioCapture() {
        try { stopService(Intent(this,AudioCaptureService::class.java)) } catch (_:Exception) {}
        audioStarted=false
        smoothedBass=0f; smoothedMid=0f; smoothedTreble=0f
        say("Светомузыка остановлена.")
    }

    @Deprecated("Handled for MediaProjection consent result")
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if(requestCode==7001) {
            if(resultCode==Activity.RESULT_OK && data!=null) {
                val addresses=remotes.values.filter { it.selected && it.connected }.map { it.device.address }.toTypedArray()
                val intent=Intent(this,AudioCaptureService::class.java)
                    .putExtra(AudioCaptureService.EXTRA_RESULT_CODE,resultCode)
                    .putExtra(AudioCaptureService.EXTRA_RESULT_DATA,data)
                    .putExtra(AudioCaptureService.EXTRA_DEVICE_ADDRESSES,addresses)
                    .putExtra(AudioCaptureService.EXTRA_MUSIC_MODE,selectedMusicMode-1)
                    .putExtra(AudioCaptureService.EXTRA_SENSITIVITY,musicSensitivityValue)
                    .putExtra(AudioCaptureService.EXTRA_DIY_ENABLED,musicDiyEnabled)
                    .putExtra(AudioCaptureService.EXTRA_DIY_COLOR,diyColors.firstOrNull() ?: Color.WHITE)
                try {
                    if(Build.VERSION.SDK_INT>=26) startForegroundService(intent) else startService(intent)
                    audioStarted=true
                    say("Захват системного аудио запущен.")
                } catch(e:Exception) { say("Не удалось запустить захват аудио: ${e.message}") }
            } else say("Разрешение на захват звука не предоставлено.")
        }
    }

    private fun registerAudioReceiver() {
        if(audioReceiver!=null)return
        audioReceiver=object:BroadcastReceiver() {
            override fun onReceive(context:Context?,intent:Intent?) {
                if(intent?.action!=AudioCaptureService.ACTION_LEVEL)return
                intent.getStringExtra("error")?.let { say(it); return }
                // Music pulses are sent directly by AudioCaptureService over its own BLE links.
                // Activity receiver is intentionally not part of the output path.
            }
        }
        val filter=IntentFilter(AudioCaptureService.ACTION_LEVEL)
        if(Build.VERSION.SDK_INT>=33) registerReceiver(audioReceiver,filter,Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") registerReceiver(audioReceiver,filter)
    }

    override fun onDestroy() {
        // Keep MediaProjection alive in the foreground service when Activity is closed or recreated.
        audioReceiver?.let { try { unregisterReceiver(it) } catch (_:Exception) {} }
        audioReceiver=null
        super.onDestroy()
    }

    private fun setRgb(r:Int,g:Int,b:Int,send:Boolean) {
        rgb[0]=r; rgb[1]=g; rgb[2]=b
        updateColorPreview()
        if(send) queueLiveColor()
    }
    private fun updateColorPreview() {
        if(::rgbInputs.isInitialized) {
            syncingRgbInputs=true
            for(i in 0..2) if(rgbInputs[i].text.toString()!=rgb[i].toString()) rgbInputs[i].setText(rgb[i].toString())
            syncingRgbInputs=false
        }
        if(::wheel.isInitialized) wheel.setMarker(Color.rgb(rgb[0],rgb[1],rgb[2]))
    }
    private fun queueLiveColor() {
        handler.removeCallbacks(liveRunnable)
        handler.postDelayed(liveRunnable,110)
    }
    private fun saveFavorite() {
        val arr=org.json.JSONArray(prefs.getString("favorites","[]") ?: "[]")
        val hex=String.format("#%06X",0xFFFFFF and Color.rgb(rgb[0],rgb[1],rgb[2]))
        for(i in 0 until arr.length()) {
            val item=arr.optJSONObject(i)
            val oldColor=if(item!=null) item.optString("color") else arr.optString(i)
            val oldBrightness=if(item!=null) item.optInt("brightness",100) else 100
            if(oldColor.equals(hex,true) && oldBrightness==brightness) {
                say("Этот цвет с такой яркостью уже сохранён"); return
            }
        }
        arr.put(org.json.JSONObject().put("color",hex).put("brightness",brightness))
        prefs.edit().putString("favorites",arr.toString()).apply()
        renderFavorites()
        say("Цвет и яркость сохранены")
    }
    private fun renderFavorites() {
        if(!::favoriteList.isInitialized) return
        favoriteList.removeAllViews()
        val arr=org.json.JSONArray(prefs.getString("favorites","[]") ?: "[]")
        for(i in 0 until arr.length()) {
            val item=arr.optJSONObject(i)
            val value=if(item!=null) item.optString("color","#FFFFFF") else arr.optString(i)
            val savedBrightness=if(item!=null) item.optInt("brightness",100).coerceIn(0,100) else 100
            val color=try { Color.parseColor(value) } catch(e:Exception) { Color.WHITE }
            val entry=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; gravity=Gravity.CENTER }
            val swatch=View(this).apply {
                background=rounded(color,7)
                contentDescription="$value, яркость $savedBrightness%"
                setOnClickListener {
                    brightness=savedBrightness
                    brightnessControl?.progress=savedBrightness
                    setRgb(Color.red(color),Color.green(color),Color.blue(color),true)
                    say("Избранный цвет применён · яркость $savedBrightness%")
                }
                setOnLongClickListener {
                    val next=org.json.JSONArray()
                    for(j in 0 until arr.length()) if(j!=i) next.put(arr.get(j))
                    prefs.edit().putString("favorites",next.toString()).apply()
                    renderFavorites()
                    true
                }
            }
            entry.addView(swatch,LinearLayout.LayoutParams(dp(36),dp(32)))
            entry.addView(text("$savedBrightness%",10,muted))
            entry.setOnLongClickListener { swatch.performLongClick() }
            favoriteList.addView(entry,LinearLayout.LayoutParams(dp(48),dp(52)).apply { setMargins(dp(3),dp(3),dp(3),dp(3)) })
        }
    }
    private inner class ColorWheel(ctx:android.content.Context):View(ctx) {
        var onPick:((Int)->Unit)?=null
        private val paint=android.graphics.Paint(3)
        private val bitmap=android.graphics.Bitmap.createBitmap(600,600,android.graphics.Bitmap.Config.ARGB_8888)
        private var marker=Color.RED
        private var trackingTouch=false
        init {
            val pixels=IntArray(600*600)
            for(y in 0 until 600) for(x in 0 until 600) {
                val dx=x-300.0; val dy=y-300.0; val d=kotlin.math.sqrt(dx*dx+dy*dy)
                pixels[y*600+x]=if(d<=294) Color.HSVToColor(floatArrayOf(((kotlin.math.atan2(dy,dx)*180/Math.PI+360)%360).toFloat(),(d/294).toFloat(),1f)) else Color.TRANSPARENT
            }
            bitmap.setPixels(pixels,0,600,0,0,600,600)
            paint.isFilterBitmap=true
            paint.isAntiAlias=true
        }
        fun setMarker(c:Int) { marker=c; invalidate() }
        override fun onDraw(canvas:android.graphics.Canvas) {
            super.onDraw(canvas)
            val size=kotlin.math.min(width,height).toFloat(); val left=(width-size)/2; val top=(height-size)/2
            canvas.drawBitmap(bitmap,null,android.graphics.RectF(left,top,left+size,top+size),paint)
            val hsv=FloatArray(3); Color.colorToHSV(marker,hsv); val a=hsv[0]*Math.PI/180
            val rad=hsv[1]*294*size/600; val x=left+size/2+kotlin.math.cos(a)*rad; val y=top+size/2+kotlin.math.sin(a)*rad
            paint.color=Color.WHITE; paint.style=android.graphics.Paint.Style.STROKE; paint.strokeWidth=dp(3).toFloat()
            canvas.drawCircle(x.toFloat(),y.toFloat(),dp(9).toFloat(),paint); paint.style=android.graphics.Paint.Style.FILL
        }
        override fun onTouchEvent(e:android.view.MotionEvent):Boolean {
            val size=kotlin.math.min(width,height).toFloat()
            if(size<=0f)return false
            val left=(width-size)/2f;val top=(height-size)/2f
            val dx=((e.x-left-size/2f)*600f/size).toDouble()
            val dy=((e.y-top-size/2f)*600f/size).toDouble()
            val distance=kotlin.math.sqrt(dx*dx+dy*dy)
            when(e.action) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    if(distance>294.0)return false
                    trackingTouch=true
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                android.view.MotionEvent.ACTION_MOVE -> if(!trackingTouch)return false
                android.view.MotionEvent.ACTION_UP,android.view.MotionEvent.ACTION_CANCEL -> {
                    val wasTracking=trackingTouch;trackingTouch=false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    return wasTracking
                }
                else -> return trackingTouch
            }
            val dist=kotlin.math.min(294.0,distance)
            val hue=((kotlin.math.atan2(dy,dx)*180/Math.PI+360)%360).toFloat()
            onPick?.invoke(Color.HSVToColor(floatArrayOf(hue,(dist/294).toFloat(),1f)))
            return true
        }
    }



    private data class Effect(val id:Int,val name:String,val source:String,val cat:String)
    private fun loadEffects():List<Effect> {
        return try {
            val raw = try {
                assets.open("effects.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
            } catch (_:Exception) {
                val bytes=java.util.zip.GZIPInputStream(assets.open("effects.json.gz")).use { it.readBytes() }
                String(bytes,Charsets.UTF_8)
            }
            val json=org.json.JSONArray(raw); val out=ArrayList<Effect>()
            for(i in 0 until json.length()) { val o=json.getJSONObject(i); out.add(Effect(o.getInt("id"),o.getString("name"),o.getString("source"),o.getString("cat"))) }
            if(out.size!=211) say("Каталог загружен частично: ${out.size}/211") else say("Каталог эффектов загружен: ${out.size}")
            out
        } catch(e:Exception) {
            say("Ошибка каталога эффектов: ${e.javaClass.simpleName}: ${e.message}")
            emptyList()
        }
    }
    private fun effectFamily(source:String):String {
        return source.replace(Regex("^(Forward|Backward|Open|Close)\\s+",RegexOption.IGNORE_CASE),"")
            .replace(Regex("\\s*/\\s*.*$")," ")
            .replace(Regex("\\b(?:7|6)\\s*COLORS?\\b",RegexOption.IGNORE_CASE)," ")
            .replace(Regex("\\b(?:RD|GN|BU|YE|CN|VT|WH|BK)\\b",RegexOption.IGNORE_CASE)," ")
            .replace(Regex("\\s+ON\\s+",RegexOption.IGNORE_CASE)," фон ")
            .replace(Regex("\\bфон\\b",RegexOption.IGNORE_CASE)," ")
            .replace(Regex("\\s+")," ").trim().ifBlank { "Прочие эффекты" }
    }
    private data class EffectParts(val direction:String,val palette:String,val background:String)
    private fun effectParts(e:Effect):EffectParts {
        val src=e.source
        val direction=when { src.startsWith("Forward",true)->"Вперёд";src.startsWith("Backward",true)->"Назад";src.startsWith("Open",true)->"Открытие";src.startsWith("Close",true)->"Закрытие";else->"Обычный" }
        val names=mapOf("RD" to "Красный","GN" to "Зелёный","BU" to "Синий","YE" to "Жёлтый","CN" to "Бирюзовый","VT" to "Фиолетовый","WH" to "Белый","BK" to "Чёрный")
        val before=src.replace(Regex("\\s+ON\\s+[A-Z]{2}\\s*$",RegexOption.IGNORE_CASE),"")
        val codes=Regex("\\b(?:RD|GN|BU|YE|CN|VT|WH|BK)\\b",RegexOption.IGNORE_CASE).findAll(before).map{it.value.uppercase()}.toList()
        val palette=when { codes.isNotEmpty()->codes.map{names[it]?:it}.joinToString(" + ");src.contains("6 Colors",true)->"6 цветов";src.contains("7 Colors",true)->"7 цветов";else->"7 цветов" }
        val bgCode=Regex("\\s+ON\\s+([A-Z]{2})\\s*$",RegexOption.IGNORE_CASE).find(src)?.groupValues?.get(1)?.uppercase()
        return EffectParts(direction,palette,bgCode?.let{names[it]?:it}?: "")
    }
    private fun buildEffectsSection(body:LinearLayout) {
        val c=card()
        val all=loadEffects()
        val search=EditText(this).apply { hint="Поиск эффекта по названию";setSingleLine(true);setTextColor(Color.WHITE);setHintTextColor(muted) }
        c.addView(search)
        val cats=arrayOf("Все группы","Движение","Шторы","Цветовые","Специальные")
        val catKeys=arrayOf("all","motion","curtain","color","special")
        val spinner=Spinner(this).apply { adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,cats) }
        c.addView(spinner)
        val families=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL}
        val params=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL}
        c.addView(families);c.addView(params)
        val statusLine=text("Выбери семейство эффекта.",12,muted);c.addView(statusLine)
        fun renderFamilies() {
            families.removeAllViews();params.removeAllViews()
            val q=search.text.toString().trim().lowercase()
            val filtered=all.filter { (effectCategory=="all"||it.cat==effectCategory) && (q.isEmpty()||it.id.toString().contains(q)||it.name.lowercase().contains(q)||it.source.lowercase().contains(q)||effectFamily(it.source).lowercase().contains(q)) }
            val grouped=filtered.groupBy{effectFamily(it.source)}
            grouped.keys.sorted().forEach { family ->
                families.addView(button(family,selectedFamily==family) { selectedFamily=family;renderFamilies() },margin(-1,dp(42),0,3,0,3))
            }
            val family=selectedFamily
            if(family!=null && grouped.containsKey(family)) {
                val variants=grouped[family] ?: emptyList()
                params.addView(text(family,16,Color.WHITE,true))
                val dimensions=listOf("Направление" to { e:Effect->effectParts(e).direction },"Цветовая схема" to { e:Effect->effectParts(e).palette },"Цвет фона" to { e:Effect->effectParts(e).background })
                val spinners=ArrayList<Pair<Int,Spinner>>()
                dimensions.forEachIndexed { index,dim ->
                    val values=variants.map{dim.second(it)}.filter{it.isNotBlank()}.distinct()
                    if(values.size>1) {
                        params.addView(text(dim.first,12,muted))
                        val sp=Spinner(this).apply{adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,values)}
                        params.addView(sp);spinners.add(index to sp)
                    }
                }
                params.addView(button("Применить эффект",true) {
                    val chosen=variants.firstOrNull { e -> spinners.all { pair ->
                        val actual=when(pair.first){0->effectParts(e).direction;1->effectParts(e).palette;else->effectParts(e).background}
                        actual==pair.second.selectedItem?.toString()
                    } } ?: variants.firstOrNull()
                    if(chosen!=null){broadcast(modePacket(chosen.id));statusLine.text="Отправлен: ${chosen.name} · ID ${chosen.id}"}
                },margin(-1,dp(46),0,8,0,0))
            }
            statusLine.text="Найдено вариантов: ${filtered.size} из ${all.size}"
        }
        spinner.onItemSelectedListener=object:android.widget.AdapterView.OnItemSelectedListener{
            override fun onNothingSelected(parent:android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent:android.widget.AdapterView<*>?,view:View?,position:Int,id:Long){effectCategory=catKeys[position];selectedFamily=null;renderFamilies()}
        }
        search.addTextChangedListener(object:android.text.TextWatcher{
            override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int){}
            override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int){selectedFamily=null;renderFamilies()}
            override fun afterTextChanged(s:android.text.Editable?){}
        })
        renderFamilies()
        c.addView(text("Скорость эффекта: 50%",13,Color.WHITE,true))
        val speedLabel=c.getChildAt(c.childCount-1) as TextView
        c.addView(SeekBar(this).apply{max=99;progress=49;setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener{
            override fun onProgressChanged(s:SeekBar?,v:Int,user:Boolean){effectSpeed=v+1;speedLabel.text="Скорость эффекта: ${effectSpeed}%"}
            override fun onStartTrackingTouch(s:SeekBar?){};override fun onStopTrackingTouch(s:SeekBar?){}
        })})
        c.addView(button("Применить скорость",false){
            broadcast(byteArrayOf(0x7B,0xFF.toByte(),0x02,effectSpeed.toByte(),0xFF.toByte(),0x00,0xFF.toByte(),0xFF.toByte(),0xBF.toByte()))
            say("Отправлена скорость эффекта: ${effectSpeed}%")
        })
        body.addView(c,margin(-1,-2,0,0,0,20))
    }

    private fun buildDiySection(body: LinearLayout) {
        val c=card()
        c.addView(sectionTitle("Свой RGB DIY","Анимации генерируются телефоном и передаются как RGB-кадры по BLE. Неподтверждённые DIY-команды контроллера не используются."))
        val countLabel=text("Количество цветов: ${diyColors.size}",13,Color.WHITE,true); c.addView(countLabel)
        val count=SeekBar(this).apply {
            max=8; progress=diyColors.size-2
            setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s:SeekBar?,v:Int,user:Boolean) {
                    if(!user)return
                    val n=v+2
                    while(diyColors.size<n)diyColors.add(Color.WHITE)
                    while(diyColors.size>n)diyColors.removeAt(diyColors.lastIndex)
                    countLabel.text="Количество цветов: $n"; renderDiyPalette()
                }
                override fun onStartTrackingTouch(s:SeekBar?) {}
                override fun onStopTrackingTouch(s:SeekBar?) {}
            })
        }; c.addView(count)
        diyPalette=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }; c.addView(diyPalette); renderDiyPalette()
        val name=EditText(this).apply { hint="Название RGB-пресета"; setSingleLine(true); setTextColor(Color.WHITE) }; c.addView(name)
        c.addView(button("Сохранить пресет",false){ saveDiyPreset(name.text.toString()) })
        diyPresetList=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }; c.addView(diyPresetList); renderDiyPresets()
        c.addView(text("Плавность перехода: 1–30",13,Color.WHITE,true))
        c.addView(SeekBar(this).apply { max=29; progress=29; setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s:SeekBar?,v:Int,user:Boolean){diySteps=v+1}
            override fun onStartTrackingTouch(s:SeekBar?){}; override fun onStopTrackingTouch(s:SeekBar?){}
        }) })
        c.addView(text("Длительность полного перехода: 0,2–4,0 с",13,Color.WHITE,true))
        c.addView(SeekBar(this).apply { max=38; progress=8; setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s:SeekBar?,v:Int,user:Boolean){diyPeriod=v+2}
            override fun onStartTrackingTouch(s:SeekBar?){}; override fun onStopTrackingTouch(s:SeekBar?){}
        }) })
        val grid=GridLayout(this).apply { columnCount=2 }
        listOf("Прыжки" to "jump","Плавный переход" to "fade","Дыхание · выбранный цвет" to "breathe","Дыхание · палитра" to "breathe-cycle","Мерцание" to "strobe","Радуга" to "rainbow").forEach { p ->
            grid.addView(button(p.first,false){startDiy(p.second)},GridLayout.LayoutParams().apply {
                width=0;height=dp(46);columnSpec=GridLayout.spec(GridLayout.UNDEFINED,1f);setMargins(dp(3),dp(3),dp(3),dp(3))
            })
        }; c.addView(grid)
        c.addView(button("Стоп",false){stopDiy()})
        diyStatus=text("Палитра готова. Подключи контроллер и выбери эффект.",12,muted); c.addView(diyStatus)
        body.addView(c,margin(-1,-2,0,0,0,20))

    }

    private fun renderDiyPalette() {
        if(!::diyPalette.isInitialized)return
        diyPalette.removeAllViews()
        diyColors.forEachIndexed { i,color ->
            val row=LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL }
            row.addView(text("Цвет ${i+1}",13,muted),LinearLayout.LayoutParams(dp(75),-2))
            row.addView(View(this).apply{background=rounded(color,8)},LinearLayout.LayoutParams(dp(40),dp(34)))
            row.addView(button("Изменить",false){showDiyColorPicker(i)})
            diyPalette.addView(row,margin(-1,-2,0,3,0,3))
        }
    }

    private fun showDiyColorPicker(index:Int) {
        val current=intArrayOf(Color.red(diyColors[index]),Color.green(diyColors[index]),Color.blue(diyColors[index]))
        var chosen=Color.rgb(current[0],current[1],current[2])
        val box=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(18),dp(8),dp(18),dp(8)) }
        val preview=View(this).apply { background=rounded(chosen,10) }
        box.addView(preview,LinearLayout.LayoutParams(-1,dp(42)))
        val picker=ColorWheel(this).apply {
            setMarker(chosen)
            onPick={color->chosen=color;current[0]=Color.red(color);current[1]=Color.green(color);current[2]=Color.blue(color);preview.background=rounded(color,10)}
        }
        box.addView(picker,LinearLayout.LayoutParams(-1,dp(230)))
        val labels=arrayOf("R","G","B")
        val fields=ArrayList<EditText>()
        for(i in 0..2) {
            val row=LinearLayout(this).apply{gravity=Gravity.CENTER_VERTICAL}
            row.addView(text(labels[i],12,muted,true),LinearLayout.LayoutParams(dp(30),-2))
            val field=EditText(this).apply {
                inputType=android.text.InputType.TYPE_CLASS_NUMBER;setSingleLine(true)
                setTextColor(Color.WHITE);setText(current[i].toString());textSize=15f
                filters=arrayOf(android.text.InputFilter.LengthFilter(3))
                setPadding(dp(10),dp(3),dp(10),dp(3));background=rounded(Color.rgb(38,47,65),8)
                addTextChangedListener(object:android.text.TextWatcher {
                    override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int){}
                    override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int) {
                        val value=s?.toString()?.toIntOrNull()
                        if(value!=null && value in 0..255) {
                            current[i]=value;chosen=Color.rgb(current[0],current[1],current[2])
                            preview.background=rounded(chosen,10);picker.setMarker(chosen)
                        }
                    }
                    override fun afterTextChanged(s:android.text.Editable?){}
                })
            }
            fields.add(field);row.addView(field,LinearLayout.LayoutParams(dp(76),dp(42)));box.addView(row)
        }
        val saved=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; setPadding(0,dp(8),0,dp(4)) }
        val fav=org.json.JSONArray(prefs.getString("favorites","[]")?:"[]")
        for(i in 0 until fav.length()) {
            val color=try { Color.parseColor(fav.optString(i)) } catch(e:Exception) { Color.WHITE }
            val swatch=View(this).apply {
                background=rounded(color,7)
                setOnClickListener {
                    chosen=color;current[0]=Color.red(color);current[1]=Color.green(color);current[2]=Color.blue(color)
                    preview.background=rounded(color,10);picker.setMarker(color)
                    for(k in 0..2) fields[k].setText(current[k].toString())
                }
            }
            saved.addView(swatch,LinearLayout.LayoutParams(dp(34),dp(34)).apply { setMargins(dp(3),dp(3),dp(3),dp(3)) })
        }
        if(fav.length()>0) { box.addView(text("Сохранённые цвета · нажми для выбора",12,muted));box.addView(saved) }
        AlertDialog.Builder(this).setTitle("Цвет "+(index+1)).setView(box)
            .setPositiveButton("Сохранить") { _,_->diyColors[index]=chosen;renderDiyPalette() }
            .setNegativeButton("Отмена",null).show()
    }
    private fun saveDiyPreset(raw:String) {
        val arr=org.json.JSONArray(prefs.getString("diy_presets","[]")?:"[]")
        arr.put(org.json.JSONObject().put("name",raw.trim().ifBlank{"Пресет ${arr.length()+1}"})
            .put("colors",org.json.JSONArray(diyColors)).put("steps",diySteps).put("period",diyPeriod))
        prefs.edit().putString("diy_presets",arr.toString()).apply();renderDiyPresets();say("RGB-пресет сохранён")
    }

    private fun renderDiyPresets() {
        if(!::diyPresetList.isInitialized)return
        diyPresetList.removeAllViews()
        val arr=org.json.JSONArray(prefs.getString("diy_presets","[]")?:"[]")
        for(i in 0 until arr.length()){
            val item=arr.optJSONObject(i)?:continue
            val row=LinearLayout(this).apply{gravity=Gravity.CENTER_VERTICAL}
            row.addView(button(item.optString("name","Пресет"),false){
                val a=item.optJSONArray("colors")?:return@button
                diyColors.clear();for(j in 0 until a.length())diyColors.add(a.optInt(j,Color.WHITE))
                diySteps=item.optInt("steps",30).coerceIn(1,30);diyPeriod=item.optInt("period",10).coerceIn(2,40)
                renderDiyPalette();say("Загружен пресет")
            },LinearLayout.LayoutParams(0,dp(42),1f))
            row.addView(button("×",false){
                val next=org.json.JSONArray();for(j in 0 until arr.length())if(j!=i)next.put(arr.getJSONObject(j))
                prefs.edit().putString("diy_presets",next.toString()).apply();renderDiyPresets()
            });diyPresetList.addView(row)
        }
    }

    private fun startDiy(kind:String) {
        stopDiy()
        if(remotes.values.none{it.selected&&it.connected&&it.ch!=null}){diyStatus.text="Сначала подключи контроллер.";return}
        diyRunning=true;diyStarted=System.currentTimeMillis()
        val step=diyPeriod*100L
        val interval=when(kind){"fade","breathe"->maxOf(35L,160L-diySteps*4L);"rainbow"->50L;"strobe"->maxOf(180L,step/2L);else->step}
        diyStatus.text="Работает: $kind. Отправка RGB по BLE."
        val task=object:Runnable{
            override fun run(){
                if(!diyRunning)return
                val colors=diyColors.toList();if(colors.isEmpty())return
                val elapsed=System.currentTimeMillis()-diyStarted
                val index=((elapsed/step)%colors.size).toInt();val phase=(elapsed%step).toFloat()/step
                val color=when(kind){
                    "jump"->colors[index]
                    "strobe"->if((elapsed/interval)%2L==0L)colors[((elapsed/interval)%colors.size).toInt()] else Color.BLACK
                    "fade"->mixDiyColor(colors[index],colors[(index+1)%colors.size],phase)
                    "breathe"->mixDiyColor(Color.BLACK,colors[0],((1.0-kotlin.math.cos(phase*Math.PI*2))/2.0).toFloat())
                    "breathe-cycle"->mixDiyColor(Color.BLACK,colors[index],((1.0-kotlin.math.cos(phase*Math.PI*2))/2.0).toFloat())
                    "rainbow"->Color.HSVToColor(floatArrayOf(((elapsed%(diyPeriod*1000L))*360f/(diyPeriod*1000L)).coerceIn(0f,359.9f),1f,1f))
                    else->mixDiyColor(Color.BLACK,colors[index],((1.0-kotlin.math.cos(phase*Math.PI*2))/2.0).toFloat())
                }
                broadcast(colorPacket(Color.red(color)*brightness/100,Color.green(color)*brightness/100,Color.blue(color)*brightness/100))
                handler.postDelayed(this,interval)
            }
        };diyRunnable=task;task.run()
    }

    private fun mixDiyColor(a:Int,b:Int,t:Float):Int{
        fun ch(x:Int,y:Int)=(x+(y-x)*t).toInt().coerceIn(0,255)
        return Color.rgb(ch(Color.red(a),Color.red(b)),ch(Color.green(a),Color.green(b)),ch(Color.blue(a),Color.blue(b)))
    }
    private fun stopDiy(){diyRunning=false;diyRunnable?.let{handler.removeCallbacks(it)};diyRunnable=null;if(::diyStatus.isInitialized)diyStatus.text="Остановлено."}

    private fun dp(v:Int)= (v*resources.displayMetrics.density+0.5f).toInt()
    private fun margin(w:Int,h:Int,left:Int,top:Int,right:Int,bottom:Int)=LinearLayout.LayoutParams(w,h).apply {
        setMargins(dp(left),dp(top),dp(right),dp(bottom))
    }
    private fun rounded(color:Int,radius:Int)=GradientDrawable().apply {
        setColor(color); cornerRadius=dp(radius).toFloat()
    }
    private fun card()=LinearLayout(this).apply {
        orientation=LinearLayout.VERTICAL
        background=rounded(panel,20)
        setPadding(dp(16),dp(16),dp(16),dp(16))
    }
    private fun text(s:String,size:Int,color:Int,bold:Boolean=false)=TextView(this).apply {
        text=s; textSize=size.toFloat(); setTextColor(color)
        if(bold) typeface=Typeface.create("sans-serif-medium",Typeface.NORMAL)
        setPadding(0,dp(4),0,dp(4))
    }
    private fun sectionTitle(title:String,subtitle:String):View {
        val box=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(0,dp(4),0,dp(10)) }
        box.addView(text(title,19,Color.WHITE,true))
        box.addView(text(subtitle,12,muted))
        return box
    }
    private fun button(label:String,primary:Boolean,action:()->Unit)=Button(this).apply {
        text=label; textSize=13f; isAllCaps=false
        setTextColor(Color.WHITE)
        background=rounded(if(primary) accent else Color.rgb(42,52,72),14)
        minHeight=dp(42); minimumHeight=dp(42)
        setPadding(dp(12),0,dp(12),0)
        stateListAnimator=null
        setOnClickListener { action() }
    }
    private fun say(s:String) {
        runOnUiThread {
            if(::log.isInitialized) log.text="$s\n"+log.text.take(1200)
        }
    }

    private fun askPermissions() {
        val p = if (Build.VERSION.SDK_INT>=31) arrayOf(Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT,Manifest.permission.RECORD_AUDIO) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION,Manifest.permission.RECORD_AUDIO)
        val missing=p.filter { checkSelfPermission(it)!=PackageManager.PERMISSION_GRANTED }
        if(missing.isNotEmpty()) requestPermissions(missing.toTypedArray(),10)
    }
    private fun permitted()=Build.VERSION.SDK_INT<31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)==PackageManager.PERMISSION_GRANTED

    private fun scan() {
        if(!permitted() || (Build.VERSION.SDK_INT>=31 && checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)!=PackageManager.PERMISSION_GRANTED)) { askPermissions(); return }
        if(!adapter.isEnabled) { say("Включи Bluetooth"); return }
        val scanner=adapter.bluetoothLeScanner ?: return
        val cb=object:ScanCallback() {
            override fun onScanResult(type:Int,result:ScanResult) {
                val d=result.device
                val name=try { d.name ?: result.scanRecord?.deviceName ?: "" } catch(_:Exception){""}
                if(name.contains("LED",true)||name.contains("DMX",true)) runOnUiThread { add(d); connect(d) }
            }
            override fun onScanFailed(code:Int) { say("Ошибка сканирования: $code") }
        }
        scanCallback=cb
        try {
            scanner.startScan(cb); say("Идёт поиск контроллеров · 12 секунд")
            handler.postDelayed({ try { scanner.stopScan(cb) } catch(_:Exception){} },12000)
        } catch(e:Exception) { say("Сканирование: ${e.message}") }
    }
    private fun add(d:BluetoothDevice) {
        if(!remotes.containsKey(d.address)) remotes[d.address]=Remote(d)
        render()
    }
    private fun rename(r:Remote) {
        val input=EditText(this).apply {
            setSingleLine(true)
            hint="Например, Подсветка кухни"
            setText(r.customName)
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("Имя устройства")
            .setMessage("Задай удобное имя — оно сохранится на этом телефоне.")
            .setView(input)
            .setPositiveButton("Сохранить") { _,_ ->
                r.customName=input.text.toString().trim()
                render()
                say("Имя устройства обновлено: ${r.displayName}")
            }
            .setNeutralButton("Сбросить") { _,_ -> r.customName=""; render() }
            .setNegativeButton("Отмена",null)
            .show()
    }
    private fun render() {
        if(!::list.isInitialized) return
        list.removeAllViews()
        remotes.values.forEach { r ->
            val row=LinearLayout(this).apply {
                orientation=LinearLayout.VERTICAL
                background=rounded(panel,17)
                setPadding(dp(12),dp(10),dp(12),dp(10))
            }
            val top=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER_VERTICAL }
            top.addView(CheckBox(this).apply {
                isChecked=r.selected
                buttonTintList=android.content.res.ColorStateList.valueOf(accent)
                setOnCheckedChangeListener { _,v->r.selected=v }
            })
            val names=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
            names.addView(text(r.displayName,14,Color.WHITE,true))
            names.addView(text("${r.device.address}  ·  ${if(r.connected) "Подключён" else "Не подключён"}",10,if(r.connected) green else muted))
            top.addView(names,LinearLayout.LayoutParams(0,-2,1f))
            top.addView(button("✎",false) { rename(r) })
            row.addView(top)
            row.addView(text("Каналы",11,muted),margin(-1,-2,0,3,0,0))
            val orders = arrayOf("RGB","RBG","GRB","GBR","BRG","BGR")
            val orderSpinner = Spinner(this).apply {
                adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, orders)
                setSelection(orders.indexOf(r.channelOrder).let { if(it < 0) 0 else it })
                onItemSelectedListener = object: android.widget.AdapterView.OnItemSelectedListener {
                    override fun onNothingSelected(parent:android.widget.AdapterView<*>?) {}
                    override fun onItemSelected(parent:android.widget.AdapterView<*>?,view:View?,position:Int,id:Long) {
                        val selectedOrder=orders[position]
                        if(r.channelOrder!=selectedOrder) {
                            r.channelOrder=selectedOrder
                            if(r.connected && r.ch!=null && r.selected) {
                                pending.add(r to applyChannelOrder(colorPacket(rgb[0]*brightness/100,rgb[1]*brightness/100,rgb[2]*brightness/100),selectedOrder))
                                handler.post { sendNext() }
                            }
                            say("Для " + r.displayName + " установлен порядок " + selectedOrder + " · текущий цвет применён")
                        }
                    }
                }
            }
            row.addView(orderSpinner,margin(-1,dp(38),0,0,0,0))
            if(r.connected) {
                row.addView(button("Освободить контроллер",false) { release(r) },margin(-1,dp(38),0,4,0,0))
            } else {
                row.addView(button("Подключить",true) { connect(r.device) },margin(-1,dp(38),0,6,0,0))
            }
            list.addView(row,margin(-1,-2,0,0,0,9))
        }
        if(::status.isInitialized) status.text="Устройств: ${remotes.size}     •     На связи: ${remotes.values.count{it.connected}}"
    }
    private fun connect(d:BluetoothDevice) {
        if(!permitted()) { askPermissions(); return }
        val r=remotes[d.address] ?: Remote(d).also { remotes[d.address]=it }
        if(r.connected) return
        try {
            r.gatt?.close()
            r.gatt=d.connectGatt(this,false,object:BluetoothGattCallback() {
                override fun onConnectionStateChange(g:BluetoothGatt,s:Int,state:Int) {
                    if(state==BluetoothProfile.STATE_CONNECTED) {
                        r.connected=true
                        g.discoverServices()
                    } else {
                        r.connected=false
                        r.ch=null
                        try { g.close() } catch (_:Exception) {}
                        if(r.gatt===g) r.gatt=null
                        runOnUiThread { render() }
                    }
                }
                override fun onServicesDiscovered(g:BluetoothGatt,s:Int) {
                    r.ch=g.getService(serviceId)?.getCharacteristic(charId)
                    say(if(r.ch!=null) "Подключён ${r.displayName}, FFE1 готова" else "FFE0/FFE1 не найдены")
                    runOnUiThread{render()}
                }
                override fun onCharacteristicWrite(g:BluetoothGatt,c:BluetoothGattCharacteristic,s:Int) { handler.post { busy=false; sendNext() } }
                @Suppress("DEPRECATION")
                override fun onCharacteristicRead(g:BluetoothGatt,c:BluetoothGattCharacteristic,value:ByteArray,s:Int) {
                    handleColorRead(r,value,s)
                }
                @Suppress("DEPRECATION")
                override fun onCharacteristicRead(g:BluetoothGatt,c:BluetoothGattCharacteristic,s:Int) {
                    handleColorRead(r,c.value ?: byteArrayOf(),s)
                }
            },BluetoothDevice.TRANSPORT_LE)
            render()
        } catch(e:Exception) { say("Подключение: ${e.message}") }
    }
    private fun release(r:Remote) {
        val g=r.gatt
        if(g==null) {
            r.connected=false
            r.ch=null
            render()
            return
        }
        try {
            if(r.connected) g.disconnect() else {
                g.close()
                if(r.gatt===g) r.gatt=null
                r.ch=null
                render()
            }
        } catch(e:Exception) {
            try { g.close() } catch (_:Exception) {}
            r.connected=false
            r.ch=null
            r.gatt=null
            render()
            say("Ошибка закрытия BLE: ${e.message}")
        }
    }

    private fun readOrCopyColor(r:Remote) {
        val g=r.gatt
        val ch=r.ch
        if(g!=null && ch!=null && ch.properties and BluetoothGattCharacteristic.PROPERTY_READ!=0) {
            try {
                @Suppress("DEPRECATION")
                val started=g.readCharacteristic(ch)
                if(started) {
                    say("Запрошено чтение цвета с ${r.displayName}")
                    return
                }
            } catch(e:Exception) {
                say("Не удалось запросить чтение: ${e.message}")
            }
        } else {
            say("FFE1 не объявляет поддержку чтения. Доступен только последний цвет, отправленный этим телефоном.")
        }
        val color=r.lastSentColor
        if(color==null) {
            say("На этом телефоне ещё нет сохранённого отправленного цвета для ${r.displayName}.")
            return
        }
        setRgb(Color.red(color),Color.green(color),Color.blue(color),false)
        say("Скопирован последний отправленный цвет для ${r.displayName}; это не подтверждённое чтение с контроллера.")
    }

    private fun handleColorRead(r:Remote,value:ByteArray,statusCode:Int) {
        runOnUiThread {
            if(statusCode!=BluetoothGatt.GATT_SUCCESS) {
                say("Контроллер не отдал значение цвета (BLE status $statusCode).")
                return@runOnUiThread
            }
            if(value.size>=9 && value[0]==0x7B.toByte() && value[2]==0x07.toByte()) {
                val physical=mapOf('R' to (value[3].toInt() and 0xFF),'G' to (value[4].toInt() and 0xFF),'B' to (value[5].toInt() and 0xFF))
                val order=r.channelOrder
                val logical=IntArray(3) { i -> physical[order[i]] ?: 0 }
                setRgb(logical[0],logical[1],logical[2],false)
                r.lastSentColor=Color.rgb(logical[0],logical[1],logical[2])
                say("Цвет прочитан из FFE1: ${r.displayName}")
            } else {
                say("FFE1 доступна для чтения, но вернула неизвестный формат (${value.size} байт). Цвет не изменён.")
            }
        }
    }

    // Original LED LAMP / LEDDMX-03 music pulse: setMusicBrightness().
    // Opcode 0x01 flag byte 0x01 triggers the controller's music-reactive walk.
    private fun voiceControlModePacket(mode:Int):ByteArray =
        byteArrayOf(0x7B,0xFF.toByte(),0x0B,mode.coerceIn(0,3).toByte(),0x00,0xFF.toByte(),0xFF.toByte(),0xFF.toByte(),0xBF.toByte())

    private fun musicControlModePacket(mode:Int):ByteArray =
        byteArrayOf(0x7B,0xFF.toByte(),0x0B,mode.coerceIn(0,3).toByte(),0x01,0xFF.toByte(),0xFF.toByte(),0xFF.toByte(),0xBF.toByte())

    private fun voiceSensitivityPacket(value:Int):ByteArray =
        byteArrayOf(0x7B,0xFF.toByte(),0x0C,value.coerceIn(0,100).toByte(),0x00,0xFF.toByte(),0xFF.toByte(),0xFF.toByte(),0xBF.toByte())

    private fun selectPhoneMusicMode(music:Boolean,state:TextView,tabs:LinearLayout) {
        phoneMusicMode=music
        state.text=if(music) "Music: анализ системного аудио телефона" else "Voice: встроенный микрофон контроллера"
        for(i in 0 until tabs.childCount) {
            val b=tabs.getChildAt(i) as TextView
            b.alpha=if((i==1)==music) 1f else 0.55f
        }
        if(music) {
            broadcast(musicControlModePacket(selectedMusicMode-1))
            if(!audioStarted) say("Для Music потребуется одно системное разрешение на захват всего экрана.")
        } else {
            if(audioStarted) stopAudioCapture()
            broadcast(voiceControlModePacket(selectedMusicMode-1))
            broadcast(voiceSensitivityPacket(voiceSensitivity))
        }
    }

    private fun musicLevelPacket(level:Int):ByteArray {
        val value=level.coerceIn(0,100)
        val scaled=value*32/100
        return byteArrayOf(0x7B,0xFF.toByte(),0x01,scaled.toByte(),value.toByte(),0x01,0xFF.toByte(),0xFF.toByte(),0xBF.toByte())
    }

    private fun colorPacket(r:Int,g:Int,b:Int)=byteArrayOf(0x7B,0xFF.toByte(),0x07,r.toByte(),g.toByte(),b.toByte(),0xFF.toByte(),0xFF.toByte(),0xBF.toByte())
    private fun applyChannelOrder(packet:ByteArray,order:String):ByteArray {
        if(packet.size<9 || packet[2]!=0x07.toByte()) return packet
        val logical=mapOf('R' to packet[3], 'G' to packet[4], 'B' to packet[5])
        val out=packet.copyOf()
        out[3]=logical[order[0]] ?: packet[3]
        out[4]=logical[order[1]] ?: packet[4]
        out[5]=logical[order[2]] ?: packet[5]
        return out
    }
    private fun modePacket(id:Int)=byteArrayOf(0x7B,0xFF.toByte(),0x03,id.toByte(),0xFF.toByte(),0xFF.toByte(),0xFF.toByte(),0xFF.toByte(),0xBF.toByte())
    private fun broadcast(packet:ByteArray) {
        val isMusicPulse=packet.size>2 && packet[2]==0x01.toByte()
        val targets=remotes.values.filter{it.selected&&it.connected&&it.ch!=null}
        if(targets.isEmpty()){
            if(!isMusicPulse) say("Нет выбранных подключённых контроллеров")
            return
        }
        targets.forEach { target ->
            if(packet.size>2 && (packet[2]==0x07.toByte() || packet[2]==0x01.toByte())) {
                val command=packet[2]
                val it=pending.iterator()
                while(it.hasNext()) {
                    val queued=it.next()
                    if(queued.first===target && queued.second.size>2 && queued.second[2]==command) it.remove()
                }
            }
            if(packet.size>=9 && packet[2]==0x07.toByte()) {
                target.lastSentColor=Color.rgb(packet[3].toInt() and 0xFF,packet[4].toInt() and 0xFF,packet[5].toInt() and 0xFF)
            }
            // Music pulse is a controller-level command; RGB channel order does not apply.
            pending.add(target to (if(packet.size>2 && packet[2]==0x01.toByte()) packet.copyOf() else applyChannelOrder(packet,target.channelOrder).copyOf()))
        }
        handler.post { sendNext() }
        if(!isMusicPulse) say("Команда поставлена в очередь для устройств: ${targets.size}")
    }
    @Suppress("DEPRECATION")
    private fun sendNext() {
        if(busy) return
        val next = try { pending.pollFirst() } catch (_:Exception) { null } ?: return
        val r = next.first
        val data = next.second
        val g=r.gatt ?: run { handler.post { sendNext() }; return }
        val c=r.ch ?: run { handler.post { sendNext() }; return }
        try {
            c.value=data
            c.writeType=if(c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE!=0) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            busy=true
            if(!g.writeCharacteristic(c)){busy=false;say("BLE write отклонён");sendNext()}
            if(c.writeType==BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE){busy=false;handler.postDelayed({sendNext()},60)}
        } catch(e:Exception){busy=false;say("Ошибка записи: ${e.message}");sendNext()}
    }
}
