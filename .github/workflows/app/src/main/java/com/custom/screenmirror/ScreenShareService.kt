package com.custom.screenmirror

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.view.Surface
import androidx.core.app.NotificationCompat
import com.hivemq.client.mqtt.MqttClient
import com.hivemq.client.mqtt.datatypes.MqttQos
import com.hivemq.client.mqtt.mqtt3.Mqtt3AsyncClient
import java.nio.ByteBuffer
import java.util.UUID

class ScreenShareService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var mediaCodec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var mqttClient: Mqtt3AsyncClient? = null
    private var handlerThread: HandlerThread? = null

    @Volatile
    private var isConnected = false
    @Volatile
    private var isRunning = false
    private var spsPpsConfig: ByteArray? = null
    private var sequenceNumber = 0
    private var lastSyncTime = 0L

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
            .setContentTitle("H.264 Трансляция ($modeName)")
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
            startMqttAndH264(resultCode, data, roomCode, qualityMode)
        } else {
            stopSelf()
        }

        return START_NOT_STICKY
    }

    private fun startMqttAndH264(resultCode: Int, data: Intent, roomCode: String, qualityMode: Int) {
        val topic = "custom_screen_mirror/$roomCode/h264"
        sequenceNumber = 0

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
        val bitrate: Int
        val fps: Int

        when (qualityMode) {
            0 -> { // Эконом
                targetWidth = 360
                bitrate = 350_000
                fps = 15
            }
            2 -> { // HD
                targetWidth = 640
                bitrate = 900_000
                fps = 24
            }
            else -> { // Стандарт
                targetWidth = 480
                bitrate = 550_000
                fps = 20
            }
        }

        val metrics = resources.displayMetrics
        val aspectRatio = metrics.heightPixels.toFloat() / metrics.widthPixels.toFloat()
        val width = (targetWidth / 16) * 16
        val height = (((width * aspectRatio).toInt()) / 16) * 16
        val density = metrics.densityDpi

        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    setInteger(MediaFormat.KEY_LATENCY, 0)
                }
            }

            mediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                inputSurface = createInputSurface()
                start()
            }

            virtualDisplay = mediaProjection?.createVirtualDisplay(
                "H264MirrorDisplay",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                inputSurface,
                null,
                null
            )

            isRunning = true
            handlerThread = HandlerThread("H264EncodeThread").apply { start() }
            Handler(handlerThread!!.looper).post {
                encodeLoop(topic, width, height)
            }
        } catch (e: Exception) {
            stopSelf()
        }
    }
    private fun encodeLoop(topic: String, width: Int, height: Int) {
        val bufferInfo = MediaCodec.BufferInfo()

        while (isRunning) {
            val codec = mediaCodec ?: break

            // Принудительно запрашиваем свежий I-кадр каждые 800 мс для быстрого восстановления при скролле
            val now = System.currentTimeMillis()
            if (now - lastSyncTime >= 800L) {
                lastSyncTime = now
                try {
                    val params = Bundle().apply {
                        putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                    }
                    codec.setParameters(params)
                } catch (_: Exception) {}
            }

            try {
                val outputBufferId = codec.dequeueOutputBuffer(bufferInfo, 20_000)
                if (outputBufferId >= 0) {
                    val encodedData = codec.getOutputBuffer(outputBufferId)
                    if (encodedData != null && bufferInfo.size > 0) {
                        encodedData.position(bufferInfo.offset)
                        encodedData.limit(bufferInfo.offset + bufferInfo.size)

                        val outBytes = ByteArray(bufferInfo.size)
                        encodedData.get(outBytes)

                        val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val isKeyFrame = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                        if (isConfig) {
                            spsPpsConfig = outBytes
                        } else if (isConnected) {
                            val seq = ++sequenceNumber
                            val payloadToSend = if (isKeyFrame && spsPpsConfig != null) {
                                packKeyFrame(seq, width, height, spsPpsConfig!!, outBytes)
                            } else {
                                packPFrame(seq, outBytes)
                            }

                            mqttClient?.publishWith()
                                ?.topic(topic)
                                ?.qos(MqttQos.AT_MOST_ONCE)
                                ?.payload(payloadToSend)
                                ?.send()
                        }
                    }
                    codec.releaseOutputBuffer(outputBufferId, false)
                }
            } catch (_: Exception) {
                if (!isRunning) break
            }
        }
    }

    // Ключевой кадр: [0x01] [seq: 4B] [w: 2B] [h: 2B] [configLen: 2B] [SPS/PPS] [IDR Frame]
    private fun packKeyFrame(seq: Int, w: Int, h: Int, config: ByteArray, frame: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(1 + 4 + 2 + 2 + 2 + config.size + frame.size)
        buf.put(0x01.toByte())
        buf.putInt(seq)
        buf.putShort(w.toShort())
        buf.putShort(h.toShort())
        buf.putShort(config.size.toShort())
        buf.put(config)
        buf.put(frame)
        return buf.array()
    }

    // P-кадр: [0x00] [seq: 4B] [P-Frame]
    private fun packPFrame(seq: Int, frame: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(1 + 4 + frame.size)
        buf.put(0x00.toByte())
        buf.putInt(seq)
        buf.put(frame)
        return buf.array()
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
        isRunning = false
        isConnected = false
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { mediaCodec?.stop(); mediaCodec?.release() } catch (_: Exception) {}
        try { inputSurface?.release() } catch (_: Exception) {}
        try { mediaProjection?.stop() } catch (_: Exception) {}
        try { mqttClient?.disconnect() } catch (_: Exception) {}
        handlerThread?.quitSafely()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
