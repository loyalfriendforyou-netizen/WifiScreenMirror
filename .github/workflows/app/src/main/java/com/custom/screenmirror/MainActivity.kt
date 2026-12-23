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
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URI
import java.nio.ByteBuffer

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var ipInput: EditText
    private lateinit var imageView: ImageView
    private lateinit var menuLayout: LinearLayout
    private var wsClient: WebSocketClient? = null

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, ScreenShareService::class.java).apply {
                putExtra("RESULT_CODE", result.resultCode)
                putExtra("DATA", result.data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            statusText.text = "Трансляция запущена!\nВведите на втором телефоне IP:\n${getLocalIpAddress()}"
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
                // Нажатие по экрану возвращает меню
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
            text = "Wi-Fi Экран"
            textSize = 26f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 40)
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

        statusText = TextView(this).apply {
            text = "Ваш текущий IP: ${getLocalIpAddress()}"
            textSize = 16f
            setTextColor(Color.parseColor("#80CBC4"))
            gravity = Gravity.CENTER
            setPadding(0, 32, 0, 48)
        }

        ipInput = EditText(this).apply {
            hint = "IP-адрес передающего (например 192.168.1.45)"
            setHintTextColor(Color.GRAY)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }

        val btnConnect = Button(this).apply {
            text = "2. Смотреть экран"
            setOnClickListener {
                val targetIp = ipInput.text.toString().trim()
                if (targetIp.isNotEmpty()) connectToHost(targetIp)
            }
        }

        menuLayout.addView(title)
        menuLayout.addView(btnStartShare)
        menuLayout.addView(btnStopShare)
        menuLayout.addView(statusText)
        menuLayout.addView(ipInput)
        menuLayout.addView(btnConnect)

        root.addView(menuLayout)
        setContentView(root)
    }

    private fun connectToHost(ip: String) {
        statusText.text = "Подключение к $ip..."
        try {
            wsClient?.close()
            wsClient = object : WebSocketClient(URI("ws://$ip:8080")) {
                override fun onOpen(handshakedata: ServerHandshake?) {
                    runOnUiThread {
                        menuLayout.visibility = View.GONE
                        imageView.visibility = View.VISIBLE
                    }
                }

                override fun onMessage(bytes: ByteBuffer?) {
                    bytes ?: return
                    val arr = ByteArray(bytes.remaining())
                    bytes.get(arr)
                    val bmp = BitmapFactory.decodeByteArray(arr, 0, arr.size)
                    if (bmp != null) {
                        runOnUiThread { imageView.setImageBitmap(bmp) }
                    }
                }

                override fun onMessage(message: String?) {}

                override fun onClose(code: Int, reason: String?, remote: Boolean) {
                    runOnUiThread {
                        disconnectViewer()
                        statusText.text = "Соединение закрыто"
                    }
                }

                override fun onError(ex: Exception?) {
                    runOnUiThread {
                        disconnectViewer()
                        statusText.text = "Ошибка: ${ex?.localizedMessage}"
                    }
                }
            }
            wsClient?.connect()
        } catch (e: Exception) {
            statusText.text = "Неверный адрес: ${e.message}"
        }
    }

    private fun disconnectViewer() {
        try { wsClient?.close() } catch (_: Exception) {}
        imageView.visibility = View.GONE
        menuLayout.visibility = View.VISIBLE
    }

    private fun getLocalIpAddress(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            for (intf in interfaces) {
                for (addr in intf.inetAddresses) {
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        return addr.hostAddress ?: ""
                    }
                }
            }
        } catch (_: Exception) {}
        return "Не найден (проверьте Wi-Fi)"
    }

    override fun onDestroy() {
        super.onDestroy()
        try { wsClient?.close() } catch (_: Exception) {}
    }
}
