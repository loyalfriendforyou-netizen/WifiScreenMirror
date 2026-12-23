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
import java.util.concurrent.atomic.AtomicBoolean

class ScreenShareService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var mqttClient: Mqtt3AsyncClient? = null
    private var handlerThread: HandlerThread? = null

    private var lastFrameTime = 0L
    @Volatile
    private var isConnected = false
    private val isSendingFrame = AtomicBoolean(false)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") {
            stopSelf()
            return START_NOT_STICKY
        }

        val roomCode = intent?.getStringExtra("ROOM_CODE") ?: "dom77"
        val qualityMode = intent?.getIntExtra("QUALITY_MODE", 1) ?: 1

        val modeName = when (qualityMode) {
            0 -> "Эконом"
            2 -> "HD"
            else -> "Стандарт"
        }

        createNotificationChannel()
        val notification = NotificationCompat.Builder(this, "mirror_channel")
            .setContentTitle("Трансляция WebP ($modeName)")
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

        val targetWidth: Int
        val frameIntervalMs: Long
        val webpQuality: Int

        when (qualityMode) {
            0 -> { // Эконом (максимальная скорость на слабом 4G)
                targetWidth = 360
                frameIntervalMs = 70L
                webpQuality = 40
            }
            2 -> { // HD (высокая чёткость)
                targetWidth = 640
                frameIntervalMs = 45L
                webpQuality = 65
            }
            else -> { // Стандарт (баланс скорости и резкости)
                targetWidth = 480
                frameIntervalMs = 55L
                webpQuality = 50
            }
        }

        val metrics = resources.displayMetrics
        val aspectRatio = metrics.heightPixels.toFloat() / metrics.widthPixels.toFloat()
        val width = targetWidth
        val height = (width * aspectRatio).toInt()
        val density = metrics.densityDpi

        handlerThread = HandlerThread("ScreenCaptureThread").apply { start() }
        val bgHandler = Handler(handlerThread!!.looper)
        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader?.setOnImageAvailableListener({ reader ->
            val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
            val now = System.currentTimeMillis()

            // Пропускаем кадр, если не прошёл интервал, нет сети или предыдущий кадр ещё уходит в сеть
            if (now - lastFrameTime < frameIntervalMs || !isConnected || !isSendingFrame.compareAndSet(false, true)) {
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
                val compressFormat = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    @Suppress("DEPRECATION")
                    Bitmap.CompressFormat.WEBP
                }
                croppedBitmap.compress(compressFormat, webpQuality, out)
                croppedBitmap.recycle()

                val future = mqttClient?.publishWith()
                    ?.topic(topic)
                    ?.qos(MqttQos.AT_MOST_ONCE)
                    ?.payload(out.toByteArray())
                    ?.send()

                if (future != null) {
                    future.whenComplete { _, _ ->
                        isSendingFrame.set(false)
                    }
                } else {
                    isSendingFrame.set(false)
                }
            } catch (_: Exception) {
                isSendingFrame.set(false)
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
        isSendingFrame.set(false)
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { imageReader?.close() } catch (_: Exception) {}
        try { mediaProjection?.stop() } catch (_: Exception) {}
        try { mqttClient?.disconnect() } catch (_: Exception) {}
        handlerThread?.quitSafely()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
