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
    private lateinit var rgbPreview: View
    private lateinit var prefs: android.content.SharedPreferences
    private val rgb = intArrayOf(255,255,255)
    private val handler = Handler(Looper.getMainLooper())
    private var scanCallback: ScanCallback? = null
    private var busy = false
    private val pending = ArrayDeque<Pair<Remote, ByteArray>>()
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
        body.addView(button("Отключить все устройства", false) {
            remotes.values.forEach { it.gatt?.disconnect() }
            say("Запрошено отключение всех контроллеров")
        }, margin(-1,dp(46),0,8,0,20))

        body.addView(sectionTitle("Цвет и яркость", "Настрой RGB и отправь цвет выбранным устройствам"))
        val colorCard = card()
        rgbPreview = View(this).apply { background = rounded(Color.WHITE, 16) }
        colorCard.addView(rgbPreview, LinearLayout.LayoutParams(-1,dp(62)))
        val labels = arrayOf("Красный","Зелёный","Синий")
        for (i in 0..2) {
            val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            line.addView(text(labels[i], 13, muted), LinearLayout.LayoutParams(dp(82),-2))
            val seek = SeekBar(this).apply {
                max=255; progress=255
                setOnSeekBarChangeListener(object: SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s:SeekBar?,v:Int,user:Boolean) {
                        rgb[i]=v
                        rgbPreview.background = rounded(Color.rgb(rgb[0],rgb[1],rgb[2]),16)
                    }
                    override fun onStartTrackingTouch(s:SeekBar?) {}
                    override fun onStopTrackingTouch(s:SeekBar?) {}
                })
            }
            line.addView(seek, LinearLayout.LayoutParams(0,dp(38),1f))
            colorCard.addView(line, margin(-1,-2,0,8,0,0))
        }
        colorCard.addView(button("Применить цвет", true) {
            broadcast(colorPacket(rgb[0],rgb[1],rgb[2]))
        }, margin(-1,dp(48),0,12,0,0))
        body.addView(colorCard, margin(-1,-2,0,0,0,20))

        body.addView(sectionTitle("Встроенные эффекты", "23 режима, встроенных в контроллер"))
        val names = arrayOf("Цветовой переход","Прыжки цвета","Градиент","Вспышки","Дыхание")
        val effects = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (id in 135..157) {
            val name = if (id-135 < names.size) names[id-135] else "Световой режим"
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(panel, 15)
                setPadding(dp(14),dp(4),dp(10),dp(4))
            }
            val dot = View(this).apply { background = rounded(accent, 30) }
            item.addView(dot, LinearLayout.LayoutParams(dp(9),dp(9)))
            val label = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            label.addView(text(name,14,Color.WHITE,true))
            label.addView(text("РЕЖИМ  $id",10,muted))
            item.addView(label, LinearLayout.LayoutParams(0,-2,1f).apply { leftMargin=dp(12) })
            item.addView(button("Включить", false) { broadcast(modePacket(id)) })
            effects.addView(item, margin(-1,-2,0,0,0,8))
        }
        body.addView(effects)

        body.addView(sectionTitle("Дополнительно", "DIY, скорость и яркость эффектов"))
        val note = card()
        note.addView(text("Эти параметры используют отдельную команду контроллера. Формат и диапазоны пока не подтверждены для DMX-03, поэтому приложение не отправляет экспериментальные пакеты.",13,Color.rgb(232,190,126)))
        body.addView(note, margin(-1,-2,0,0,0,20))

        body.addView(sectionTitle("Журнал соединения", "Последние события BLE"))
        val logCard = card()
        log = text("Приложение готово.",12,muted)
        logCard.addView(log)
        body.addView(logCard)
        askPermissions()
    }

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
        val p = if (Build.VERSION.SDK_INT>=31) arrayOf(Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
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
            row.addView(button(if(r.connected) "Подключено" else "Подключить",r.connected) { connect(r.device) },margin(-1,dp(40),0,8,0,0))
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
                    if(state==BluetoothProfile.STATE_CONNECTED) { r.connected=true; g.discoverServices() }
                    else { r.connected=false; r.ch=null; runOnUiThread{render()} }
                }
                override fun onServicesDiscovered(g:BluetoothGatt,s:Int) {
                    r.ch=g.getService(serviceId)?.getCharacteristic(charId)
                    say(if(r.ch!=null) "Подключён ${r.displayName}, FFE1 готова" else "FFE0/FFE1 не найдены")
                    runOnUiThread{render()}
                }
                override fun onCharacteristicWrite(g:BluetoothGatt,c:BluetoothGattCharacteristic,s:Int) { busy=false; sendNext() }
            },BluetoothDevice.TRANSPORT_LE)
            render()
        } catch(e:Exception) { say("Подключение: ${e.message}") }
    }
    private fun colorPacket(r:Int,g:Int,b:Int)=byteArrayOf(0x7B,0xFF.toByte(),0x07,r.toByte(),g.toByte(),b.toByte(),0xFF.toByte(),0xFF.toByte(),0xBF.toByte())
    private fun modePacket(id:Int)=byteArrayOf(0x7B,0xFF.toByte(),0x03,id.toByte(),0xFF.toByte(),0xFF.toByte(),0xFF.toByte(),0xFF.toByte(),0xBF.toByte())
    private fun broadcast(packet:ByteArray) {
        val targets=remotes.values.filter{it.selected&&it.connected&&it.ch!=null}
        if(targets.isEmpty()){say("Нет выбранных подключённых контроллеров");return}
        targets.forEach{pending.add(it to packet.copyOf())}
        sendNext()
        say("Команда поставлена в очередь для устройств: ${targets.size}")
    }
    @Suppress("DEPRECATION")
    private fun sendNext() {
        if(busy||pending.isEmpty()) return
        val (r,data)=pending.removeFirst()
        val g=r.gatt ?: return sendNext()
        val c=r.ch ?: return sendNext()
        try {
            c.value=data
            c.writeType=if(c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE!=0) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            busy=true
            if(!g.writeCharacteristic(c)){busy=false;say("BLE write отклонён");sendNext()}
            if(c.writeType==BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE){busy=false;handler.postDelayed({sendNext()},60)}
        } catch(e:Exception){busy=false;say("Ошибка записи: ${e.message}");sendNext()}
    }
}
