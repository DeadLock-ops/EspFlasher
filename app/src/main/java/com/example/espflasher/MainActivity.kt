package com.example.espflasher

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.*
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber

class MainActivity : Activity() {
    companion object {
        const val ACTION_PERM = "com.example.espflasher.USB_PERMISSION"
        const val REQ_FILE = 1
    }

    private lateinit var fileLabel: TextView
    private lateinit var offsetEdit: EditText
    private lateinit var flashBtn: Button
    private lateinit var progress: ProgressBar
    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private var firmware: ByteArray? = null
    private var busy = false

    private val permReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action != ACTION_PERM) return
            if (i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) startFlash()
            else log("Нет разрешения на доступ к USB")
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val pick = Button(this).apply { text = "Выбрать .bin файл" }
        fileLabel = TextView(this).apply { text = "Файл не выбран" }
        offsetEdit = EditText(this).apply {
            setText("0x10000")
            hint = "Адрес записи"
        }
        val hint = TextView(this).apply {
            text = "Адрес: 0x0 — для merged.bin; 0x10000 — только приложение (Arduino)."
            textSize = 12f
        }
        flashBtn = Button(this).apply { text = "Прошить" }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        logView = TextView(this).apply { textSize = 13f }
        scroll = ScrollView(this).apply { addView(logView) }

        root.addView(pick); root.addView(fileLabel); root.addView(offsetEdit); root.addView(hint)
        root.addView(flashBtn); root.addView(progress)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        pick.setOnClickListener {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
            }
            startActivityForResult(i, REQ_FILE)
        }
        flashBtn.setOnClickListener { startFlash() }

        val filter = IntentFilter(ACTION_PERM)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(permReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(permReceiver, filter)
    }

    override fun onDestroy() {
        unregisterReceiver(permReceiver)
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_FILE || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            firmware = contentResolver.openInputStream(uri)?.use { it.readBytes() }
            fileLabel.text = "${uri.lastPathSegment} — ${firmware?.size ?: 0} байт"
        } catch (e: Exception) {
            log("Не удалось прочитать файл: ${e.message}")
        }
    }

    private fun log(s: String) {
        runOnUiThread {
            logView.append(s + "\n")
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun startFlash() {
        if (busy) return
        val fw = firmware ?: return log("Сначала выберите .bin файл")
        val offset = try {
            java.lang.Long.decode(offsetEdit.text.toString().trim()).toInt()
        } catch (e: Exception) { return log("Неверный адрес") }

        val mgr = getSystemService(USB_SERVICE) as UsbManager
        val driver = UsbSerialProber.getDefaultProber().findAllDrivers(mgr).firstOrNull()
            ?: return log("USB-устройство не найдено. Подключите плату через OTG-кабель.")
        if (!mgr.hasPermission(driver.device)) {
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_PERM).setPackage(packageName), flags)
            mgr.requestPermission(driver.device, pi)
            return
        }

        busy = true
        flashBtn.isEnabled = false
        progress.progress = 0
        Thread {
            var port: UsbSerialPort? = null
            try {
                val conn = mgr.openDevice(driver.device) ?: throw java.io.IOException("Не удалось открыть устройство")
                val p = driver.ports[0]
                port = p
                p.open(conn)
                p.setParameters(115200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
                val esp = EspLoader(p, ::log)
                log("Подключение к загрузчику…")
                esp.connect()
                log("Загрузчик отвечает. ${fw.size} байт → 0x${offset.toString(16)}")
                esp.flash(fw, offset) { v -> runOnUiThread { progress.progress = v } }
                log("Готово, плата перезагружена.")
            } catch (e: Exception) {
                log("Ошибка: ${e.message}")
            } finally {
                try { port?.close() } catch (_: Exception) { }
                runOnUiThread { busy = false; flashBtn.isEnabled = true }
            }
        }.start()
    }
}
