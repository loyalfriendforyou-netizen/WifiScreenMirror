package com.custom.screenmirror

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.hivemq.client.mqtt.MqttClient
import com.hivemq.client.mqtt.datatypes.MqttQos
import com.hivemq.client.mqtt.mqtt3.Mqtt3AsyncClient
import java.nio.ByteBuffer
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var statusDot: View
    private lateinit var roomInput: EditText
    private lateinit var surfaceView: SurfaceView
    private lateinit var viewerContainer: FrameLayout
    private lateinit var menuScroll: ScrollView

    private var mqttClient: Mqtt3AsyncClient? = null
    private var videoDecoder: MediaCodec? = null
    private var isSurfaceReady = false
    private var currentVideoWidth = 0
    private var currentVideoHeight = 0
    private val decoderLock = Any()

    // Контроль целостности потока H.264
    private var lastReceivedSeq = -1
    private var waitForKeyFrame = true

    private var selectedQuality = 1 // 0 = Эконом, 1 = Стандарт, 2 = HD
    private val qualityButtons = mutableListOf<TextView>()

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val code = getRoomCode()
            val serviceIntent = Intent(this, ScreenShareService::class.java).apply {
                putExtra("RESULT_CODE", result.resultCode)
                putExtra("DATA", result.data)
                putExtra("ROOM_CODE", code)
                putExtra("QUALITY_MODE", selectedQuality)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            val modeName = listOf("Эконом", "Стандарт", "HD")[selectedQuality]
            updateStatus("Трансляция H.264 ($modeName)\nКомната: $code", "#2EA043")
        } else {
            updateStatus("Доступ к экрану отклонен", "#F85149")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Color.parseColor("#0D1117")
        window.navigationBarColor = Color.parseColor("#0D1117")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0D1117"))
        }

        viewerContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }

        surfaceView = SurfaceView(this).apply {
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    isSurfaceReady = true
                }
                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    isSurfaceReady = false
                    releaseDecoder()
                }
            })
        }

        val surfaceParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
            Gravity.CENTER
        )
        viewerContainer.addView(surfaceView, surfaceParams)

        val btnExitViewer = TextView(this).apply {
            text = "✕ Выйти"
            textSize = 14f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = createRoundedBg("#CC21262D", 20f, "#484F58")
            setOnClickListener { disconnectViewer() }
        }
        val exitParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            setMargins(dp(16), dp(36), dp(16), dp(16))
        }
        viewerContainer.addView(btnExitViewer, exitParams)
        root.addView(viewerContainer)
        menuScroll = ScrollView(this).apply {
            isFillViewport = true
        }

        val mainContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(28))
        }

        val headerTitle = TextView(this).apply {
            text = "ScreenMirror"
            textSize = 28f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        }
        val headerSub = TextView(this).apply {
            text = "Прямая трансляция H.264 через интернет"
            textSize = 14f
            setTextColor(Color.parseColor("#8B949E"))
            setPadding(0, dp(4), 0, dp(20))
        }
        mainContainer.addView(headerTitle)
        mainContainer.addView(headerSub)

        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = createRoundedBg("#161B22", 14f, "#30363D")
        }
        statusDot = View(this).apply {
            background = createRoundedBg("#58A6FF", 10f, null)
        }
        statusCard.addView(statusDot, LinearLayout.LayoutParams(dp(10), dp(10)).apply {
            marginEnd = dp(12)
        })
        statusText = TextView(this).apply {
            text = "Готов к работе"
            textSize = 14f
            setTextColor(Color.parseColor("#C9D1D9"))
        }
        statusCard.addView(statusText)
        mainContainer.addView(statusCard, marginBottom(16))

        val roomCard = createCard()
        roomCard.addView(createSectionLabel("КОД КОМНАТЫ (ПАРОЛЬ)"))
        roomInput = EditText(this).apply {
            hint = "Например: dimon555"
            setText("dom77")
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#6E7681"))
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = createRoundedBg("#0D1117", 12f, "#30363D")
        }
        roomCard.addView(roomInput)
        val roomHint = TextView(this).apply {
            text = "Введите одинаковый код на обоих устройствах"
            textSize = 12f
            setTextColor(Color.parseColor("#8B949E"))
            setPadding(0, dp(8), 0, 0)
        }
        roomCard.addView(roomHint)
        mainContainer.addView(roomCard, marginBottom(16))

        val shareCard = createCard()
        shareCard.addView(createSectionLabel("ПЕРЕДАТЬ ЭКРАН С ЭТОГО ТЕЛЕФОНА"))

        val qualityRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = createRoundedBg("#0D1117", 12f, "#30363D")
        }

        val modes = listOf("Эконом", "Стандарт", "HD")
        qualityButtons.clear()
        modes.forEachIndexed { index, label ->
            val tab = TextView(this).apply {
                text = label
                textSize = 14f
                gravity = Gravity.CENTER
                setPadding(0, dp(10), 0, dp(10))
                setOnClickListener {
                    selectedQuality = index
                    refreshQualityTabs()
                }
            }
            qualityButtons.add(tab)
            qualityRow.addView(tab, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        refreshQualityTabs()
        shareCard.addView(qualityRow, marginBottom(14))

        val btnStartShare = createStyledButton("▶  Начать трансляцию", "#238636", Color.WHITE).apply {
            setOnClickListener {
                val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                projectionLauncher.launch(mpManager.createScreenCaptureIntent())
            }
        }
        shareCard.addView(btnStartShare, marginBottom(10))

        val btnStopShare = createStyledButton("■  Остановить передачу", "#21262D", Color.parseColor("#F85149")).apply {
            setOnClickListener {
                startService(Intent(this@MainActivity, ScreenShareService::class.java).apply { action = "STOP" })
                updateStatus("Трансляция остановлена", "#8B949E")
            }
        }
        shareCard.addView(btnStopShare)
        mainContainer.addView(shareCard, marginBottom(16))

        val viewCard = createCard()
        viewCard.addView(createSectionLabel("СМОТРЕТЬ ДРУГОЙ ЭКРАН"))
        val btnConnect = createStyledButton("👁  Подключиться к комнате", "#1F6FEB", Color.WHITE).apply {
            setOnClickListener {
                connectToRoom(getRoomCode())
            }
        }
        viewCard.addView(btnConnect)
        mainContainer.addView(viewCard)

        menuScroll.addView(mainContainer)
        root.addView(menuScroll)
        setContentView(root)
    }
    private fun refreshQualityTabs() {
        qualityButtons.forEachIndexed { index, textView ->
            if (index == selectedQuality) {
                textView.background = createRoundedBg("#21262D", 9f, "#58A6FF")
                textView.setTextColor(Color.WHITE)
                textView.typeface = Typeface.DEFAULT_BOLD
            } else {
                textView.background = null
                textView.setTextColor(Color.parseColor("#8B949E"))
                textView.typeface = Typeface.DEFAULT
            }
        }
    }

    private fun updateStatus(message: String, dotColorHex: String) {
        statusText.text = message
        statusDot.background = createRoundedBg(dotColorHex, 10f, null)
    }

    private fun createCard(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            background = createRoundedBg("#161B22", 16f, "#30363D")
        }
    }

    private fun createSectionLabel(title: String): TextView {
        return TextView(this).apply {
            text = title
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f
            setTextColor(Color.parseColor("#8B949E"))
            setPadding(0, 0, 0, dp(10))
        }
    }

    private fun createStyledButton(label: String, bgHex: String, textColor: Int): TextView {
        return TextView(this).apply {
            text = label
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textColor)
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = createRoundedBg(bgHex, 12f, null)
        }
    }

    private fun createRoundedBg(fillHex: String, radiusDp: Float, strokeHex: String?): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp.toInt()).toFloat()
            setColor(Color.parseColor(fillHex))
            if (strokeHex != null) {
                setStroke(dp(1), Color.parseColor(strokeHex))
            }
        }
    }

    private fun marginBottom(dpVal: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = dp(dpVal)
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun getRoomCode(): String {
        val text = roomInput.text.toString().trim()
        return if (text.isEmpty()) "dom77" else text
    }

    private fun connectToRoom(roomCode: String) {
        updateStatus("Подключение к комнате '$roomCode'...", "#D29922")
        menuScroll.visibility = View.GONE
        viewerContainer.visibility = View.VISIBLE
        lastReceivedSeq = -1
        waitForKeyFrame = true

        try {
            mqttClient?.disconnect()
            mqttClient = MqttClient.builder()
                .useMqttVersion3()
                .identifier("viewer_${UUID.randomUUID()}")
                .serverHost("broker." + "emqx.io")
                .serverPort(1883)
                .buildAsync()

            mqttClient?.connect()?.whenComplete { _, throwable ->
                if (throwable != null) {
                    runOnUiThread {
                        disconnectViewer()
                        updateStatus("Ошибка сети: ${throwable.localizedMessage}", "#F85149")
                    }
                } else {
                    mqttClient?.subscribeWith()
                        ?.topicFilter("custom_screen_mirror/$roomCode/h264")
                        ?.qos(MqttQos.AT_MOST_ONCE)
                        ?.callback { publish ->
                            handleIncomingH264(publish.payloadAsBytes)
                        }
                        ?.send()

                    runOnUiThread {
                        updateStatus("Подключено! Ожидание потока H.264...", "#2EA043")
                    }
                }
            }
        } catch (e: Exception) {
            disconnectViewer()
            updateStatus("Ошибка: ${e.message}", "#F85149")
        }
    }

    private fun handleIncomingH264(packet: ByteArray) {
        if (packet.size < 6 || !isSurfaceReady) return

        val packetType = packet[0].toInt() and 0xFF
        val headerBuf = ByteBuffer.wrap(packet, 1, 4)
        val seq = headerBuf.int

        if (packetType == 0x01 && packet.size > 11) {
            // Ключевой кадр (I-frame) с конфигурацией SPS/PPS
            val metaBuf = ByteBuffer.wrap(packet, 5, 6)
            val w = metaBuf.short.toInt() and 0xFFFF
            val h = metaBuf.short.toInt() and 0xFFFF
            val configLen = metaBuf.short.toInt() and 0xFFFF

            if (w <= 0 || h <= 0 || packet.size < 11 + configLen) return

            if (w != currentVideoWidth || h != currentVideoHeight || videoDecoder == null) {
                initDecoder(w, h)
            }

            val configBytes = ByteArray(configLen)
            System.arraycopy(packet, 11, configBytes, 0, configLen)

            val frameLen = packet.size - (11 + configLen)
            if (frameLen <= 0) return
            val frameBytes = ByteArray(frameLen)
            System.arraycopy(packet, 11 + configLen, frameBytes, 0, frameLen)

            // Раздельная подача SPS/PPS и ключевого кадра
            feedDecoder(configBytes, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
            feedDecoder(frameBytes, MediaCodec.BUFFER_FLAG_KEY_FRAME)

            lastReceivedSeq = seq
            waitForKeyFrame = false
        } else if (packetType == 0x00) {
            // Обычный P-кадр: проверяем непрерывность последовательности
            if (videoDecoder == null || waitForKeyFrame) return

            if (seq != lastReceivedSeq + 1) {
                // Обнаружен пропуск или нарушение порядка пакетов — ждём следующий чистый I-кадр, чтобы не мазать картинку
                waitForKeyFrame = true
                return
            }

            val frameLen = packet.size - 5
            if (frameLen <= 0) return
            val frameBytes = ByteArray(frameLen)
            System.arraycopy(packet, 5, frameBytes, 0, frameLen)

            feedDecoder(frameBytes, 0)
            lastReceivedSeq = seq
        }
    }

    private fun initDecoder(width: Int, height: Int) {
        synchronized(decoderLock) {
            releaseDecoderInternal()
            try {
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        setInteger(MediaFormat.KEY_LATENCY, 1)
                    }
                }
                videoDecoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                    configure(format, surfaceView.holder.surface, null, 0)
                    start()
                }
                currentVideoWidth = width
                currentVideoHeight = height

                runOnUiThread {
                    val containerW = viewerContainer.width
                    val containerH = viewerContainer.height
                    if (containerW > 0 && containerH > 0) {
                        val scale = minOf(containerW.toFloat() / width, containerH.toFloat() / height)
                        val params = surfaceView.layoutParams
                        params.width = (width * scale).toInt()
                        params.height = (height * scale).toInt()
                        surfaceView.layoutParams = params
                    }
                }
            } catch (_: Exception) {
                videoDecoder = null
            }
        }
    }

    private fun feedDecoder(data: ByteArray, flags: Int) {
        synchronized(decoderLock) {
            val decoder = videoDecoder ?: return
            try {
                val inIndex = decoder.dequeueInputBuffer(10_000)
                if (inIndex >= 0) {
                    val inputBuffer = decoder.getInputBuffer(inIndex)
                    inputBuffer?.clear()
                    inputBuffer?.put(data)
                    decoder.queueInputBuffer(inIndex, 0, data.size, System.nanoTime() / 1000, flags)
                }

                val bufferInfo = MediaCodec.BufferInfo()
                var outIndex = decoder.dequeueOutputBuffer(bufferInfo, 0)
                while (outIndex >= 0) {
                    decoder.releaseOutputBuffer(outIndex, true)
                    outIndex = decoder.dequeueOutputBuffer(bufferInfo, 0)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun releaseDecoder() {
        synchronized(decoderLock) {
            releaseDecoderInternal()
        }
    }

    private fun releaseDecoderInternal() {
        try {
            videoDecoder?.stop()
            videoDecoder?.release()
        } catch (_: Exception) {}
        videoDecoder = null
        currentVideoWidth = 0
        currentVideoHeight = 0
        waitForKeyFrame = true
        lastReceivedSeq = -1
    }

    private fun disconnectViewer() {
        try { mqttClient?.disconnect() } catch (_: Exception) {}
        releaseDecoder()
        viewerContainer.visibility = View.GONE
        menuScroll.visibility = View.VISIBLE
        updateStatus("Просмотр завершен", "#8B949E")
    }

    override fun onDestroy() {
        super.onDestroy()
        try { mqttClient?.disconnect() } catch (_: Exception) {}
releaseDecoder()
}
}
