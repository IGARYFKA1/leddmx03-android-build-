package com.leddmx03.remote

import android.Manifest
import android.app.Activity
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.*
import android.view.Gravity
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
    private lateinit var rgbPreview: android.view.View
    private val rgb = intArrayOf(255,255,255)
    private val handler = Handler(Looper.getMainLooper())
    private var scanCallback: ScanCallback? = null
    private var busy = false
    private val pending = ArrayDeque<Pair<Remote, ByteArray>>()

    private inner class Remote(val device: BluetoothDevice) {
        var gatt: BluetoothGatt? = null
        var ch: BluetoothGattCharacteristic? = null
        var connected = false
        var selected = true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(18,24,18,16); setBackgroundColor(Color.rgb(15,22,32)) }
        val scroll = ScrollView(this)
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(-1,0,1f))
        setContentView(root)
        body.addView(text("LEDDMX-03 Remote",24,Color.WHITE))
        status = text("Bluetooth готов",14,Color.LTGRAY); body.addView(status)
        body.addView(button("Найти контроллеры") { scan() })
        body.addView(text("Контроллеры — отметь нужные для группы",18,Color.WHITE))
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }; body.addView(list)
        body.addView(text("Цвет RGB",18,Color.WHITE))
        rgbPreview = android.view.View(this).apply { setBackgroundColor(Color.WHITE) }
        body.addView(rgbPreview,LinearLayout.LayoutParams(-1,32))
        val labels = arrayOf("Красный","Зелёный","Синий")
        for (i in 0..2) {
            body.addView(text(labels[i],13,Color.LTGRAY))
            body.addView(SeekBar(this).apply {
                max=255; progress=255
                setOnSeekBarChangeListener(object: SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s:SeekBar?,v:Int,user:Boolean) { rgb[i]=v; rgbPreview.setBackgroundColor(Color.rgb(rgb[0],rgb[1],rgb[2])) }
                    override fun onStartTrackingTouch(s:SeekBar?) {}
                    override fun onStopTrackingTouch(s:SeekBar?) {}
                })
            })
        }
        body.addView(button("Отправить цвет выбранным") { broadcast(colorPacket(rgb[0],rgb[1],rgb[2])) })
        body.addView(text("Встроенные эффекты DMX-03",18,Color.WHITE))
        val names = arrayOf("Цветовой переход","Прыжки цвета","Градиент","Вспышки","Дыхание")
        for (id in 135..157) {
            val name = if (id-135 < names.size) names[id-135] else "Эффект $id"
            body.addView(button("$name · ID $id") { broadcast(modePacket(id)) })
        }
        body.addView(text("DIY / скорость / яркость эффектов",18,Color.WHITE))
        body.addView(text("В оригинальном приложении эти настройки используют отдельную команду 0x12 с шестью параметрами. Их назначение и диапазоны ещё не подтверждены на DMX-03, поэтому неподтверждённые пакеты не отправляются.",13,Color.rgb(240,190,130)))
        body.addView(text("Журнал",18,Color.WHITE))
        log = text("Готово.",12,Color.LTGRAY); body.addView(log)
        body.addView(button("Отключить все") { remotes.values.forEach { it.gatt?.disconnect() } })
        askPermissions()
    }

    private fun text(s:String,size:Int,color:Int)=TextView(this).apply { text=s; textSize=size.toFloat(); setTextColor(color); setPadding(0,9,0,9) }
    private fun button(s:String,action:()->Unit)=Button(this).apply { text=s; setOnClickListener { action() } }
    private fun say(s:String) { runOnUiThread { log.text="$s\n"+log.text.take(1200) } }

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
        try { scanner.startScan(cb); say("Идёт поиск 12 секунд…"); handler.postDelayed({ try { scanner.stopScan(cb) } catch(_:Exception){} },12000) } catch(e:Exception) { say("Сканирование: ${e.message}") }
    }
    private fun add(d:BluetoothDevice) {
        if(!remotes.containsKey(d.address)) remotes[d.address]=Remote(d)
        render()
    }
    private fun render() {
        list.removeAllViews()
        remotes.values.forEach { r ->
            val row=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER_VERTICAL }
            row.addView(CheckBox(this).apply { isChecked=r.selected; setOnCheckedChangeListener { _,v->r.selected=v } })
            row.addView(text("${try{r.device.name ?: "LED controller"}catch(_:Exception){"LED controller"}}\n${r.device.address} · ${if(r.connected) "подключён" else "не подключён"}",12,Color.WHITE),LinearLayout.LayoutParams(0,-2,1f))
            row.addView(button("Подкл.") { connect(r.device) })
            list.addView(row)
        }
        status.text="Найдено: ${remotes.size} · подключено: ${remotes.values.count{it.connected}}"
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
                    say(if(r.ch!=null) "Подключён ${d.address}, FFE1 готова" else "FFE0/FFE1 не найдены")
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
        targets.forEach{pending.add(it to packet.copyOf())}; sendNext(); say("Команда отправлена группе: ${targets.size}")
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
