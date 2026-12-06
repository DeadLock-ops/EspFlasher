package com.example.espflasher

import com.hoho.android.usbserial.driver.UsbSerialPort
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** Минимальная реализация протокола ROM-загрузчика ESP32 (как в esptool, без stub). */
class EspLoader(private val port: UsbSerialPort, private val log: (String) -> Unit) {

    private val buf = ByteArray(4096)
    private val cur = ByteArrayOutputStream()
    private val pending = java.util.ArrayDeque<ByteArray>()
    private var inFrame = false
    private var escape = false

    private fun le32(vararg v: Int): ByteArray {
        val b = ByteBuffer.allocate(4 * v.size).order(ByteOrder.LITTLE_ENDIAN)
        v.forEach { b.putInt(it) }
        return b.array()
    }

    private fun slipWrite(payload: ByteArray) {
        val o = ByteArrayOutputStream()
        o.write(0xC0)
        for (x in payload) {
            when (x.toInt() and 0xFF) {
                0xC0 -> { o.write(0xDB); o.write(0xDC) }
                0xDB -> { o.write(0xDB); o.write(0xDD) }
                else -> o.write(x.toInt())
            }
        }
        o.write(0xC0)
        port.write(o.toByteArray(), 3000)
    }

    private fun pump(timeoutMs: Int) {
        val n = port.read(buf, timeoutMs)
        for (i in 0 until n) {
            val b = buf[i].toInt() and 0xFF
            if (b == 0xC0) {
                if (inFrame && cur.size() > 0) {
                    pending.add(cur.toByteArray()); cur.reset(); inFrame = false
                } else {
                    cur.reset(); inFrame = true
                }
                escape = false
            } else if (inFrame) {
                if (escape) {
                    cur.write(if (b == 0xDD) 0xDB else if (b == 0xDC) 0xC0 else b)
                    escape = false
                } else if (b == 0xDB) escape = true
                else cur.write(b)
            }
        }
    }

    private fun resetState() {
        cur.reset(); pending.clear(); inFrame = false; escape = false
    }

    /** Возвращает тело ответа (данные + 2 байта статуса). */
    private fun command(op: Int, data: ByteArray, chk: Int = 0, timeoutMs: Int = 3000): ByteArray {
        val bb = ByteBuffer.allocate(8 + data.size).order(ByteOrder.LITTLE_ENDIAN)
        bb.put(0); bb.put(op.toByte()); bb.putShort(data.size.toShort()); bb.putInt(chk); bb.put(data)
        slipWrite(bb.array())
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val f = pending.poll()
            if (f == null) { pump(50); continue }
            if (f.size < 10 || f[0].toInt() != 1 || (f[1].toInt() and 0xFF) != op) continue
            val body = f.copyOfRange(8, f.size)
            val status = body[body.size - 2].toInt() and 0xFF
            val err = body[body.size - 1].toInt() and 0xFF
            if (status != 0) throw IOException("Ошибка загрузчика 0x%02X (команда 0x%02X)".format(err, op))
            return body
        }
        throw IOException("Таймаут команды 0x%02X".format(op))
    }

    private fun enterBootloader() {
        port.setDTR(false); port.setRTS(true)   // EN = low
        Thread.sleep(100)
        port.setDTR(true); port.setRTS(false)   // IO0 = low, EN = high
        Thread.sleep(50)
        port.setDTR(false)                      // IO0 = high
    }

    private fun hardReset() {
        port.setDTR(false); port.setRTS(true)
        Thread.sleep(100)
        port.setRTS(false)
    }

    fun connect() {
        val syncData = byteArrayOf(0x07, 0x07, 0x12, 0x20) + ByteArray(32) { 0x55 }
        for (attempt in 1..8) {
            log("Попытка $attempt…")
            try { enterBootloader() } catch (e: Exception) { log("DTR/RTS недоступны: ${e.message}") }
            runCatching { port.purgeHwBuffers(true, true) }
            resetState()
            for (i in 0 until 5) {
                try {
                    command(0x08, syncData, 0, 300)
                    Thread.sleep(100)
                    repeat(3) { runCatching { pump(30) } }
                    resetState()
                    return
                } catch (_: IOException) { }
            }
        }
        throw IOException("Плата не отвечает. Зажмите BOOT, нажмите EN (reset), отпустите EN, затем BOOT и повторите.")
    }

    fun flash(data: ByteArray, offset: Int, progress: (Int) -> Unit) {
        val block = 0x400
        val blocks = (data.size + block - 1) / block

        command(0x0D, ByteArray(8))                                   // SPI_ATTACH
        command(0x0B, le32(0, 0x400000, 0x10000, 0x1000, 0x100, 0xFFFF)) // SPI_SET_PARAMS (4 МБ)

        log("Стирание…")
        val beginTimeout = (10_000L + data.size / 1024L * 30L).toInt()
        command(0x02, le32(data.size, blocks, block, offset), 0, beginTimeout)

        log("Запись…")
        for (seq in 0 until blocks) {
            val start = seq * block
            val end = minOf(start + block, data.size)
            val chunk = ByteArray(block) { 0xFF.toByte() }
            System.arraycopy(data, start, chunk, 0, end - start)
            var cs = 0xEF
            for (b in chunk) cs = cs xor (b.toInt() and 0xFF)
            command(0x03, le32(block, seq, 0, 0) + chunk, cs, 5000)
            progress((seq + 1) * 100 / blocks)
        }

        log("Проверка MD5…")
        val r = command(0x13, le32(offset, data.size, 0, 0), 0, 30_000)
        // ROM отдаёт 32 ASCII-символа hex, stub - 16 сырых байт; дальше идут байты статуса
        val head = r.copyOfRange(0, minOf(32, r.size))
        val isHexText = head.size == 32 && head.all {
            val c = it.toInt().toChar(); c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'
        }
        val got = if (isHexText) String(head, Charsets.US_ASCII)
        else r.copyOfRange(0, minOf(16, r.size)).joinToString("") { "%02x".format(it) }
        val want = MessageDigest.getInstance("MD5").digest(data).joinToString("") { "%02x".format(it) }
        if (!got.equals(want, ignoreCase = true)) throw IOException("MD5 не совпал: $got ≠ $want")

        runCatching { command(0x04, le32(1), 0, 1000) }               // FLASH_END (без перезагрузки)
        hardReset()
    }
}
