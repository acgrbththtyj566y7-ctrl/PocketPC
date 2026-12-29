package com.pocketpc.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Socket
import kotlin.concurrent.thread

class VncDisplayView(context: Context) : View(context) {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val bitmapLock = Any()
    private val connectionLock = Any()
    @Volatile private var connecting = false
    @Volatile private var closeRequested = false
    @Volatile private var frame: Bitmap? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var output: DataOutputStream? = null
    @Volatile private var frameWidth = 800
    @Volatile private var frameHeight = 600
    @Volatile private var connected = false
    @Volatile private var lastError: String? = null
    private var pointerMask = 0

    init {
        setBackgroundColor(Color.BLACK)
        isFocusable = true
        isFocusableInTouchMode = true
    }

    fun connect() {
        synchronized(connectionLock) {
            if (connected || connecting) return
            connecting = true
            closeRequested = false
        }
        thread(name = "PocketPC-VNC") {
            var failure: String? = null
            try {
                for (attempt in 0 until 40) {
                    if (closeRequested) break
                    try {
                        val s = Socket("127.0.0.1", 5900)
                        socket = s
                        if (closeRequested) {
                            s.close()
                            break
                        }
                        s.tcpNoDelay = true
                        runProtocol(s)
                        return@thread
                    } catch (e: Exception) {
                        failure = e.message
                        connected = false
                        output = null
                        try { socket?.close() } catch (_: Exception) { }
                        socket = null
                        if (closeRequested) break
                        if (attempt < 39) Thread.sleep(500)
                    }
                }
                if (!closeRequested) lastError = failure ?: "VNC server did not start"
            } finally {
                connected = false
                output = null
                try { socket?.close() } catch (_: Exception) { }
                socket = null
                synchronized(connectionLock) { connecting = false }
                postInvalidate()
            }
        }
    }

    private fun runProtocol(s: Socket) {
        val input = DataInputStream(BufferedInputStream(s.getInputStream()))
        val out = DataOutputStream(BufferedOutputStream(s.getOutputStream()))
        val version = ByteArray(12)
        input.readFully(version)
        out.write("RFB 003.008\n".toByteArray(Charsets.US_ASCII))
        out.flush()

        val securityCount = input.readUnsignedByte()
        if (securityCount == 0) {
            val n = input.readInt()
            throw IOException("VNC rejected connection ($n)")
        }
        val securityTypes = ByteArray(securityCount)
        input.readFully(securityTypes)
        if (!securityTypes.contains(1.toByte())) throw IOException("VNC requires unsupported authentication")
        out.writeByte(1)
        out.flush()
        val securityResult = input.readInt()
        if (securityResult != 0) throw IOException("VNC security negotiation failed")

        out.writeByte(1) // shared session
        out.flush()
        frameWidth = input.readUnsignedShort()
        frameHeight = input.readUnsignedShort()
        val serverPixelFormat = ByteArray(16)
        input.readFully(serverPixelFormat)
        val nameLength = input.readInt().coerceIn(0, 1024 * 1024)
        val name = ByteArray(nameLength)
        input.readFully(name)

        // Request 32-bit little-endian true-colour pixels (RGB shifts 16/8/0).
        out.writeByte(0); out.write(byteArrayOf(0, 0, 0))
        out.writeByte(32); out.writeByte(24); out.writeByte(0); out.writeByte(1)
        writeU16(out, 255); writeU16(out, 255); writeU16(out, 255)
        out.writeByte(16); out.writeByte(8); out.writeByte(0)
        out.write(byteArrayOf(0, 0, 0))
        // Raw encoding only.
        out.writeByte(2); out.writeByte(0); writeU16(out, 1); out.writeInt(0)
        requestFrame(out, false)
        out.flush()
        output = out
        connected = true
        lastError = null
        postInvalidate()

        while (!s.isClosed) {
            when (input.readUnsignedByte()) {
                0 -> {
                    input.readUnsignedByte()
                    val rectangles = input.readUnsignedShort()
                    repeat(rectangles) {
                        val x = input.readUnsignedShort()
                        val y = input.readUnsignedShort()
                        val w = input.readUnsignedShort()
                        val h = input.readUnsignedShort()
                        val encoding = input.readInt()
                        if (encoding != 0) throw IOException("Unsupported VNC encoding: $encoding")
                        val raw = ByteArray(w * h * 4)
                        input.readFully(raw)
                        val pixels = IntArray(w * h)
                        var p = 0
                        for (i in pixels.indices) {
                            val b = raw[p++].toInt() and 0xff
                            val g = raw[p++].toInt() and 0xff
                            val r = raw[p++].toInt() and 0xff
                            p++
                            pixels[i] = (0xff shl 24) or (r shl 16) or (g shl 8) or b
                        }
                        synchronized(bitmapLock) {
                            var bmp = frame
                            if (bmp == null || bmp.width != frameWidth || bmp.height != frameHeight) {
                                bmp = Bitmap.createBitmap(frameWidth, frameHeight, Bitmap.Config.ARGB_8888)
                                frame = bmp
                            }
                            bmp?.setPixels(pixels, 0, w, x, y, w, h)
                        }
                    }
                    synchronized(out) {
                        requestFrame(out, true)
                        out.flush()
                    }
                    postInvalidate()
                }
                2 -> Unit // bell
                3 -> {
                    input.readUnsignedByte()
                    input.readUnsignedShort()
                    val length = input.readInt().coerceIn(0, 1024 * 1024)
                    val skip = ByteArray(length)
                    input.readFully(skip)
                }
                else -> throw IOException("Unknown VNC server message")
            }
        }
    }

    private fun requestFrame(out: DataOutputStream, incremental: Boolean) {
        out.writeByte(3)
        out.writeByte(if (incremental) 1 else 0)
        writeU16(out, 0); writeU16(out, 0)
        writeU16(out, frameWidth); writeU16(out, frameHeight)
    }

    private fun writeU16(out: DataOutputStream, value: Int) {
        out.writeByte((value ushr 8) and 0xff)
        out.writeByte(value and 0xff)
    }

    private fun sendPointer(mask: Int, x: Int, y: Int) {
        val out = output ?: return
        synchronized(out) {
            runCatching {
                out.writeByte(5); out.writeByte(mask)
                writeU16(out, x.coerceIn(0, frameWidth - 1))
                writeU16(out, y.coerceIn(0, frameHeight - 1))
                out.flush()
            }
        }
    }

    fun sendKey(keySym: Int, down: Boolean) {
        val out = output ?: return
        synchronized(out) {
            runCatching {
                out.writeByte(4); out.writeByte(if (down) 1 else 0)
                out.writeShort(0); out.writeInt(keySym); out.flush()
            }
        }
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if ((event.source and android.view.InputDevice.SOURCE_MOUSE) == android.view.InputDevice.SOURCE_MOUSE) {
            val mask = when (event.actionMasked) {
                MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> {
                    var value = 0
                    if (event.buttonState and MotionEvent.BUTTON_PRIMARY != 0) value = value or 1
                    if (event.buttonState and MotionEvent.BUTTON_SECONDARY != 0) value = value or 4
                    if (event.buttonState and MotionEvent.BUTTON_TERTIARY != 0) value = value or 2
                    value
                }
                else -> pointerMask
            }
            pointerMask = mask
            val bmp = frame
            val fw = bmp?.width ?: frameWidth
            val fh = bmp?.height ?: frameHeight
            val scale = minOf(width.toFloat() / fw, height.toFloat() / fh)
            val ox = (width - fw * scale) / 2f
            val oy = (height - fh * scale) / 2f
            val px = ((event.x - ox) / scale).toInt()
            val py = ((event.y - oy) / scale).toInt()
            sendPointer(mask, px, py)
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = synchronized(bitmapLock) { frame }
        if (bmp != null) {
            val scale = minOf(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
            val w = bmp.width * scale
            val h = bmp.height * scale
            val left = (width - w) / 2f
            val top = (height - h) / 2f
            canvas.drawBitmap(bmp, null, android.graphics.RectF(left, top, left + w, top + h), paint)
        } else {
            val message = lastError ?: if (connected) "در حال دریافت تصویر…" else "منتظر اتصال نمایشگر ماشین مجازی…"
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 16f; textAlign = Paint.Align.CENTER }
            canvas.drawText(message, width / 2f, height / 2f, p)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val bmp = frame
        val fw = if (bmp != null) bmp.width else frameWidth
        val fh = if (bmp != null) bmp.height else frameHeight
        val scale = minOf(width.toFloat() / fw, height.toFloat() / fh)
        val offsetX = (width - fw * scale) / 2f
        val offsetY = (height - fh * scale) / 2f
        val x = ((event.x - offsetX) / scale).toInt()
        val y = ((event.y - offsetY) / scale).toInt()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { requestFocus(); pointerMask = 1; sendPointer(pointerMask, x, y) }
            MotionEvent.ACTION_MOVE -> sendPointer(pointerMask, x, y)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { pointerMask = 0; sendPointer(0, x, y) }
        }
        return true
    }

    fun close() {
        closeRequested = true
        connected = false
        try { socket?.close() } catch (_: Exception) { }
        socket = null
        output = null
        postInvalidate()
    }
}
