package com.custom.screenmirror

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import androidx.core.app.NotificationCompat
import com.hivemq.client.mqtt.MqttClient
import com.hivemq.client.mqtt.datatypes.MqttQos
import com.hivemq.client.mqtt.mqtt3.Mqtt3AsyncClient
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.UUID

class ScreenShareService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var mqttClient: Mqtt3AsyncClient? = null
    private var handlerThread: HandlerThread? = null
    private var lastFrameTime = 0L
    private var isConnected = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") {
            stopSelf()
            return START_NOT_STICKY
        }

        val roomCode = intent?.getStringExtra("ROOM_CODE") ?: "dom77"
        val qualityMode = intent?.getIntExtra("QUALITY_MODE", 1) ?: 1 // 0=Эконом, 1=Стандарт, 2=HD

        val modeName = when (qualityMode) {
            0 -> "Эконом"
            2 -> "HD"
            else -> "Стандарт"
        }

        createNotificationChannel()
        val notification = NotificationCompat.Builder(this, "mirror_channel")
            .setContentTitle("Трансляция экрана ($modeName)")
            .setContentText("Комната: $roomCode")
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, notification)
        }

        val resultCode = intent?.getIntExtra("RESULT_CODE", Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra("DATA", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra("DATA")
        }

        if (resultCode == Activity.RESULT_OK && data != null) {
            startMqttAndProjection(resultCode, data, roomCode, qualityMode)
        } else {
            stopSelf()
        }

        return START_NOT_STICKY
    }

    private fun startMqttAndProjection(resultCode: Int, data: Intent, roomCode: String, qualityMode: Int) {
        val topic = "custom_screen_mirror/$roomCode/frame"

        mqttClient = MqttClient.builder()
            .useMqttVersion3()
            .identifier("sender_${UUID.randomUUID()}")
            .serverHost("broker." + "emqx.io")
            .serverPort(1883)
            .buildAsync()

        mqttClient?.connect()?.whenComplete { _, throwable ->
            if (throwable == null) {
                isConnected = true
            }
        }

        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = mpManager.getMediaProjection(resultCode, data)

        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, Handler(Looper.getMainLooper()))

        // Настройки под выбранный режим качества
        val scaleDivisor: Float
        val frameIntervalMs: Long
        val jpegQuality: Int

        when (qualityMode) {
            0 -> { // Эконом
                scaleDivisor = 3.0f
                frameIntervalMs = 110L
                jpegQuality = 45
            }
            2 -> { // HD
                scaleDivisor = 1.5f
                frameIntervalMs = 50L
                jpegQuality = 75
            }
            else -> { // Стандарт
                scaleDivisor = 2.0f
                frameIntervalMs = 65L
                jpegQuality = 65
            }
        }

        val metrics = resources.displayMetrics
        val width = (metrics.widthPixels / scaleDivisor).toInt()
        val height = (metrics.heightPixels / scaleDivisor).toInt()
        val density = metrics.densityDpi

        handlerThread = HandlerThread("ScreenCaptureThread").apply { start() }
        val bgHandler = Handler(handlerThread!!.looper)

        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader?.setOnImageAvailableListener({ reader ->
            val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
            val now = System.currentTimeMillis()
            if (now - lastFrameTime < frameIntervalMs || !isConnected) {
                image.close()
                return@setOnImageAvailableListener
            }
            lastFrameTime = now

            try {
                val planes = image.planes
                val buffer: ByteBuffer = planes[0].buffer
                val pixelStride = planes[0].pixelStride
                val rowStride = planes[0].rowStride
                val rowPadding = rowStride - pixelStride * width

                val bitmap = Bitmap.createBitmap(
                    width + rowPadding / pixelStride,
                    height,
                    Bitmap.Config.ARGB_8888
                )
                bitmap.copyPixelsFromBuffer(buffer)
                val croppedBitmap = Bitmap.createBitmap(bitmap, 0, 0, width, height)
                bitmap.recycle()

                val out = ByteArrayOutputStream()
                croppedBitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
                croppedBitmap.recycle()

                mqttClient?.publishWith()
                    ?.topic(topic)
                    ?.qos(MqttQos.AT_MOST_ONCE)
                    ?.payload(out.toByteArray())
                    ?.send()
            } catch (_: Exception) {
            } finally {
                image.close()
            }
        }, bgHandler)

        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "InternetMirrorDisplay",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            bgHandler
        )
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                "mirror_channel",
                "Трансляция экрана",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isConnected = false
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
        try { mqttClient?.disconnect() } catch (_: Exception) {}
        handlerThread?.quitSafely()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
