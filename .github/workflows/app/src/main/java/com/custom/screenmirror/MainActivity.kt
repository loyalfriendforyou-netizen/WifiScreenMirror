package com.custom.screenmirror

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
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
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var roomInput: EditText
    private lateinit var imageView: ImageView
    private lateinit var menuLayout: LinearLayout
    private var mqttClient: Mqtt3AsyncClient? = null

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val code = getRoomCode()
            val serviceIntent = Intent(this, ScreenShareService::class.java).apply {
                putExtra("RESULT_CODE", result.resultCode)
                putExtra("DATA", result.data)
                putExtra("ROOM_CODE", code)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            statusText.text = "Трансляция через интернет идет!\nКод комнаты: $code"
        } else {
            statusText.text = "Доступ к экрану отклонен"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        imageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
            setOnClickListener {
                disconnectViewer()
            }
        }
        root.addView(imageView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        menuLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
            setBackgroundColor(Color.parseColor("#121212"))
        }

        val title = TextView(this).apply {
            text = "Интернет Экран"
            textSize = 26f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 32)
        }

        roomInput = EditText(this).apply {
            hint = "Придумайте код комнаты (например: dom77)"
            setText("dom77")
            setHintTextColor(Color.GRAY)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }

        val btnStartShare = Button(this).apply {
            text = "1. Транслировать мой экран"
            setOnClickListener {
                val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                projectionLauncher.launch(mpManager.createScreenCaptureIntent())
            }
        }

        val btnStopShare = Button(this).apply {
            text = "Остановить трансляцию"
            setOnClickListener {
                startService(Intent(this@MainActivity, ScreenShareService::class.java).apply { action = "STOP" })
                statusText.text = "Трансляция остановлена"
            }
        }

        val btnConnect = Button(this).apply {
            text = "2. Смотреть экран"
            setOnClickListener {
                connectToRoom(getRoomCode())
            }
        }

        statusText = TextView(this).apply {
            text = "Введите одинаковый код на обоих устройствах"
            textSize = 15f
            setTextColor(Color.parseColor("#80CBC4"))
            gravity = Gravity.CENTER
            setPadding(0, 32, 0, 0)
        }

        menuLayout.addView(title)
        menuLayout.addView(roomInput)
        menuLayout.addView(btnStartShare)
        menuLayout.addView(btnStopShare)
        menuLayout.addView(btnConnect)
        menuLayout.addView(statusText)

        root.addView(menuLayout)
        setContentView(root)
    }

    private fun getRoomCode(): String {
        val text = roomInput.text.toString().trim()
        return if (text.isEmpty()) "dom77" else text
    }

    private fun connectToRoom(roomCode: String) {
        statusText.text = "Подключение к облаку (комната: $roomCode)..."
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
                        statusText.text = "Ошибка сети: ${throwable.localizedMessage}"
                    }
                } else {
                    mqttClient?.subscribeWith()
                        ?.topicFilter("custom_screen_mirror/$roomCode/frame")
                        ?.qos(MqttQos.AT_MOST_ONCE)
                        ?.callback { publish ->
                            val bytes = publish.payloadAsBytes
                            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            if (bmp != null) {
                                runOnUiThread {
                                    if (imageView.visibility != View.VISIBLE) {
                                        menuLayout.visibility = View.GONE
                                        imageView.visibility = View.VISIBLE
                                    }
                                    imageView.setImageBitmap(bmp)
                                }
                            }
                        }
                        ?.send()

                    runOnUiThread {
                        statusText.text = "Подключено! Ожидание кадров из комнаты '$roomCode'..."
                    }
                }
            }
        } catch (e: Exception) {
            statusText.text = "Ошибка: ${e.message}"
        }
    }

    private fun disconnectViewer() {
        try { mqttClient?.disconnect() } catch (_: Exception) {}
        imageView.visibility = View.GONE
        menuLayout.visibility = View.VISIBLE
        statusText.text = "Просмотр завершен"
    }

    override fun onDestroy() {
        super.onDestroy()
        try { mqttClient?.disconnect() } catch (_: Exception) {}
    }
}
