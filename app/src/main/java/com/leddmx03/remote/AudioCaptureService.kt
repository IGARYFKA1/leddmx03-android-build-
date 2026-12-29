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
import android.os.IBinder
import kotlin.math.ln
import kotlin.math.sqrt

class AudioCaptureService : Service() {
    companion object {
        const val ACTION_LEVEL="com.leddmx03.remote.AUDIO_LEVEL"
        const val EXTRA_RESULT_CODE="result_code"
        const val EXTRA_RESULT_DATA="result_data"
        private const val CHANNEL="audio_capture"
    }
    @Volatile private var running=false
    private var record:AudioRecord?=null
    private var projection:MediaProjection?=null
    private var worker:Thread?=null

    override fun onBind(intent:Intent?):IBinder?=null

    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        if(running)return START_NOT_STICKY
        if(intent==null)return START_NOT_STICKY
        createNotificationChannel()
        val notification=if(Build.VERSION.SDK_INT>=26) Notification.Builder(this,CHANNEL)
            .setContentTitle("LEDDMX-03 · Светомузыка")
            .setContentText("Анализ системного звука активен")
            .setSmallIcon(android.R.drawable.ic_media_play).build()
        else @Suppress("DEPRECATION") Notification.Builder(this)
            .setContentTitle("LEDDMX-03 · Светомузыка")
            .setContentText("Анализ системного звука активен")
            .setSmallIcon(android.R.drawable.ic_media_play).build()
        if(Build.VERSION.SDK_INT>=29) startForeground(41,notification,android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(41,notification)
        try {
            val code=intent.getIntExtra(EXTRA_RESULT_CODE,0)
            @Suppress("DEPRECATION")
            val data=intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA) ?: throw IllegalArgumentException("Нет разрешения MediaProjection")
            val manager=getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection=manager.getMediaProjection(code,data)
            projection?.registerCallback(object:MediaProjection.Callback() {
                override fun onStop() { stopSelf() }
            },android.os.Handler(mainLooper))
            startCapture()
        } catch(e:Exception) {
            sendBroadcast(Intent(ACTION_LEVEL).setPackage(packageName).putExtra("error",e.message ?: "Audio capture failed"))
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startCapture() {
        val p=projection ?: throw IllegalStateException("MediaProjection недоступен")
        val rate=44100
        val format=AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
        val config=AudioPlaybackCaptureConfiguration.Builder(p)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val min=AudioRecord.getMinBufferSize(rate,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT)
        val size=maxOf(min,4096)
        val audio=AudioRecord.Builder().setAudioFormat(format)
            .setBufferSizeInBytes(size)
            .setAudioPlaybackCaptureConfig(config).build()
        if(audio.state!=AudioRecord.STATE_INITIALIZED) {
            audio.release()
            throw IllegalStateException("Android не разрешил захват системного воспроизведения")
        }
        record=audio
        running=true
        audio.startRecording()
        worker=Thread {
            val samples=ShortArray(1024)
            while(running) {
                val n=audio.read(samples,0,samples.size)
                if(n>0) {
                    val bass=band(samples,n,70,250,rate)
                    val mid=band(samples,n,300,1800,rate)
                    val treble=band(samples,n,2200,8000,rate)
                    sendBroadcast(Intent(ACTION_LEVEL).setPackage(packageName)
                        .putExtra("bass",bass).putExtra("mid",mid).putExtra("treble",treble))
                } else if(n<0) {
                    sendBroadcast(Intent(ACTION_LEVEL).setPackage(packageName).putExtra("error","Ошибка чтения аудио: $n"))
                    break
                }
            }
        }.apply { name="LEDDMX-audio-analysis"; start() }
    }

    private fun band(data:ShortArray,n:Int,low:Int,high:Int,rate:Int):Float {
        val frequencies=intArrayOf(low,(low+high)/2,high)
        var energy=0.0
        for(freq in frequencies) {
            val omega=2.0*Math.PI*freq/rate
            val coeff=2.0*kotlin.math.cos(omega)
            var q1=0.0;var q2=0.0
            for(i in 0 until n) {
                val q0=data[i]/32768.0+coeff*q1-q2
                q2=q1;q1=q0
            }
            energy+=(q1*q1+q2*q2-coeff*q1*q2)/(n*n)
        }
        val amplitude=sqrt(kotlin.math.abs(energy)/frequencies.size)
        return ((ln(1.0+amplitude*180.0)/ln(181.0))*1.8).toFloat().coerceIn(0f,1f)
    }

    private fun createNotificationChannel() {
        if(Build.VERSION.SDK_INT>=26) {
            val manager=getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL,"Светомузыка",NotificationManager.IMPORTANCE_LOW))
        }
    }

    override fun onDestroy() {
        running=false
        try { record?.stop() } catch (_:Exception) {}
        try { worker?.join(300) } catch (_:Exception) {}
        try { record?.release() } catch (_:Exception) {}
        record=null;worker=null
        try { projection?.stop() } catch (_:Exception) {}
        projection=null
        super.onDestroy()
    }
}
