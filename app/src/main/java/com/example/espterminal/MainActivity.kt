package com.example.espterminal

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Typeface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.*
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

class MainActivity : Activity(), SerialInputOutputManager.Listener {
    companion object {
        const val ACTION_PERM = "com.example.espterminal.USB_PERMISSION"
        const val MAX_LOG = 100_000
    }

    private lateinit var baudSpin: Spinner
    private lateinit var endingSpin: Spinner
    private lateinit var connectBtn: Button
    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private lateinit var input: EditText

    private var port: UsbSerialPort? = null
    private var io: SerialInputOutputManager? = null

    private val baudRates = intArrayOf(9600, 19200, 38400, 57600, 115200, 230400, 460800, 921600)
    private var currentBaud = 115200
    private val endingLabels = listOf("Без окончания", "LF  \\n", "CR  \\r", "CRLF  \\r\\n")
    private val endingBytes = listOf("", "\n", "\r", "\r\n")

    // буфер вывода: пишется из потока чтения, сбрасывается в UI раз в ~50 мс
    private val ui = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val pending = StringBuilder()
    private var flushScheduled = false
    private val sb = StringBuilder()
    private val ansi = Regex("\u001B\\[[0-9;?]*[A-Za-z]")

    private val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    private var leftover = ByteArray(0)

    private val permReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action != ACTION_PERM) return
            if (i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) connect()
            else status("Нет разрешения на доступ к USB")
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun smallButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        textSize = 11f
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        setSingleLine(true)
        setOnClickListener { onClick() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }

        // строка 1: скорость + подключение
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        baudSpin = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                baudRates.map { "$it бод" }
            )
            setSelection(baudRates.indexOf(115200))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    val b = baudRates[pos]
                    if (b == currentBaud) return
                    currentBaud = b
                    val pt = port
                    if (pt != null) {
                        try {
                            pt.setParameters(b, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
                            status("Скорость: $b бод")
                        } catch (e: Exception) { status("Ошибка: ${e.message}") }
                    }
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
        connectBtn = Button(this).apply {
            text = "Подключить"
            setOnClickListener { if (port == null) connect() else disconnect("Отключено") }
        }
        row1.addView(baudSpin, LinearLayout.LayoutParams(0, -2, 1f))
        row1.addView(connectBtn, LinearLayout.LayoutParams(0, -2, 1f))

        // строка 2: быстрые действия
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val lp = { LinearLayout.LayoutParams(0, -2, 1f) }
        row2.addView(smallButton("Reset") { resetBoard() }, lp())
        row2.addView(smallButton("Ctrl+C") { sendRaw(byteArrayOf(0x03)) }, lp())
        row2.addView(smallButton("Ctrl+D") { sendRaw(byteArrayOf(0x04)) }, lp())
        row2.addView(smallButton("Очистить") { sb.setLength(0); logView.text = "" }, lp())
        row2.addView(smallButton("Копир.") { copyLog() }, lp())

        // лог
        logView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextIsSelectable(true)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        scroll = ScrollView(this).apply { addView(logView) }

        // строка ввода
        val row3 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        input = EditText(this).apply {
            hint = "Команда"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, id, _ ->
                if (id == EditorInfo.IME_ACTION_SEND) { send(); true } else false
            }
        }
        endingSpin = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity, android.R.layout.simple_spinner_dropdown_item, endingLabels
            )
            setSelection(1)
        }
        val sendBtn = Button(this).apply { text = "▶"; setOnClickListener { send() } }
        row3.addView(input, LinearLayout.LayoutParams(0, -2, 2f))
        row3.addView(endingSpin, LinearLayout.LayoutParams(0, -2, 1.3f))
        row3.addView(sendBtn, LinearLayout.LayoutParams(-2, -2))

        root.addView(row1)
        root.addView(row2)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(row3)
        setContentView(root)

        val filter = IntentFilter(ACTION_PERM)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(permReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(permReceiver, filter)
    }

    override fun onDestroy() {
        disconnect(null)
        unregisterReceiver(permReceiver)
        super.onDestroy()
    }

    // ---------- вывод ----------

    private fun appendText(s: String) {
        if (s.isEmpty()) return
        synchronized(lock) {
            pending.append(s)
            if (!flushScheduled) { flushScheduled = true; ui.postDelayed(flush, 50) }
        }
    }

    private fun status(msg: String) = appendText("\n[$msg]\n")

    private val flush = Runnable {
        val s = synchronized(lock) {
            val t = pending.toString(); pending.setLength(0); flushScheduled = false; t
        }
        if (s.contains('\b')) {
            for (ch in s) {
                if (ch == '\b') { if (sb.isNotEmpty()) sb.setLength(sb.length - 1) } else sb.append(ch)
            }
        } else sb.append(s)
        if (sb.length > MAX_LOG) sb.delete(0, sb.length - MAX_LOG * 8 / 10)
        logView.text = sb.toString()
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun decode(data: ByteArray): String {
        val all = leftover + data
        val inb = ByteBuffer.wrap(all)
        val out = CharBuffer.allocate(all.size + 2)
        decoder.reset()
        decoder.decode(inb, out, false)
        leftover = ByteArray(inb.remaining()).also { inb.get(it) }
        out.flip()
        return out.toString()
    }

    private fun copyLog() {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("log", sb.toString()))
        Toast.makeText(this, "Лог скопирован", Toast.LENGTH_SHORT).show()
    }

    // ---------- SerialInputOutputManager.Listener (поток чтения) ----------

    override fun onNewData(data: ByteArray) {
        appendText(ansi.replace(decode(data), "").replace("\r", ""))
    }

    override fun onRunError(e: Exception) {
        runOnUiThread { disconnect("Соединение потеряно: ${e.message}") }
    }

    // ---------- подключение ----------

    private fun connect() {
        val mgr = getSystemService(USB_SERVICE) as UsbManager
        val driver = UsbSerialProber.getDefaultProber().findAllDrivers(mgr).firstOrNull()
            ?: return status("USB-устройство не найдено. Подключите плату через OTG-кабель.")
        if (!mgr.hasPermission(driver.device)) {
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_PERM).setPackage(packageName), flags)
            mgr.requestPermission(driver.device, pi)
            return
        }
        val conn = mgr.openDevice(driver.device) ?: return status("Не удалось открыть устройство")
        val p = driver.ports[0]
        try {
            p.open(conn)
            p.setParameters(currentBaud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            runCatching { p.setDTR(false); p.setRTS(false) }
            leftover = ByteArray(0)
            port = p
            io = SerialInputOutputManager(p, this).also { it.start() }
            connectBtn.text = "Отключить"
            status("Подключено, $currentBaud бод. Плата могла перезагрузиться при открытии порта.")
        } catch (e: Exception) {
            status("Ошибка: ${e.message}")
            runCatching { p.close() }
            port = null
        }
    }

    private fun disconnect(msg: String?) {
        io?.stop(); io = null
        runCatching { port?.close() }
        port = null
        connectBtn.text = "Подключить"
        if (msg != null) status(msg)
    }

    // ---------- отправка ----------

    private fun sendRaw(bytes: ByteArray) {
        val m = io ?: return status("Не подключено")
        m.writeAsync(bytes)
    }

    private fun send() {
        val text = input.text.toString() + endingBytes[endingSpin.selectedItemPosition]
        if (text.isEmpty()) return
        if (io == null) return status("Не подключено")
        sendRaw(text.toByteArray(Charsets.UTF_8))
        input.setText("")
    }

    private fun resetBoard() {
        val p = port ?: return status("Не подключено")
        Thread {
            try {
                p.setDTR(false); p.setRTS(true)   // EN = low
                Thread.sleep(100)
                p.setRTS(false)                   // EN = high, плата перезагружается
            } catch (e: Exception) { status("Reset не удался: ${e.message}") }
        }.start()
    }
}
