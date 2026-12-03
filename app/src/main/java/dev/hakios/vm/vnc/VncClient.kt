package dev.hakios.vm.vnc

import android.graphics.Bitmap
import android.util.Log
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import dev.hakios.vm.ui.ColorQuality

/**
 * 极简 RFB 3.8 客户端，只做「把 QEMU 的画面取回来」这一件事。
 *
 * 为什么不用现成的 VNC 库：Android 上成熟实现要么体积大，要么带 JNI 依赖；
 * 而我们只需要 Raw / CopyRect / DesktopSize 三种编码——QEMU 的 VNC 服务端完全支持，
 * 且 Raw 编码不需要任何解压逻辑，是这条链路里最不容易出错的选择。
 *
 * 触摸不走 VNC 的 PointerEvent，而是走 QMP 的 input-send-event：
 * virtio-tablet 是绝对定位设备，QMP 能做真正的多点触控，VNC 协议只有单指针。
 */
class VncClient(
    private val host: String = "127.0.0.1",
    private val port: Int = 5900,
    private val quality: ColorQuality = ColorQuality.HIGH,
    private val listener: Listener,
) {

    interface Listener {
        /** 每次收到新的帧缓冲内容后回调，bitmap 会被复用，请勿持有。 */
        fun onFramebuffer(bitmap: Bitmap, width: Int, height: Int)

        /** 握手完成、帧缓冲尺寸已知。 */
        fun onReady(width: Int, height: Int)

        /** 连接失败或已断开。 */
        fun onError(message: String)
    }

    private companion object {
        const val TAG = "VncClient"
        const val ENC_RAW = 0
        const val ENC_COPY_RECT = 1
        const val ENC_DESKTOP_SIZE = -223
    }

    /** 配置类错误：重试也不会有结果，握手时直接抛出，由 [run] 停止重连。 */
    private class Fatal(message: String) : Exception(message)

    @Volatile
    private var running = true

    private var socket: Socket? = null
    private var input: DataInputStream? = null
    private var output: OutputStream? = null

    private var fbWidth = 0
    private var fbHeight = 0
    private var bitmap: Bitmap? = null
    private var pixels: IntArray = IntArray(0)

    /**
     * 阻塞式运行：连接 → 握手 → 无限读帧。断线后按退避重连，直到 [disconnect]。
     * 必须在后台线程调用。
     */
    fun run() {
        var attempt = 0
        while (running) {
            try {
                open()
                attempt = 0
                readLoop()
            } catch (e: Exception) {
                if (!running) break
                closeQuietly()
                if (e is Fatal) {
                    Log.e(TAG, "fatal: ${e.message}")
                    listener.onError(e.message ?: "连接失败")
                    running = false
                    break
                }
                attempt++
                Log.w(TAG, "connection lost (attempt $attempt): ${e.message}")
                listener.onError(e.message ?: e.javaClass.simpleName)
                try {
                    // 退避封顶 3 秒，永不放弃。旧实现在第 30 次后直接返回，
                    // 而界面侧的 vncConnected 一旦置真就不会再发起连接 ——
                    // 结果是 QEMU 被系统冻结几十秒之后永久黑屏，只能停/启虚拟机。
                    Thread.sleep(minOf(300L * attempt, 3000L))
                } catch (ie: InterruptedException) {
                    return
                }
            }
        }
    }

    fun disconnect() {
        running = false
        closeQuietly()
    }

    // ---------------------------------------------------------------- 握手

    private fun open() {
        val s = Socket()
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(host, port), 2500)
        socket = s

        val din = DataInputStream(s.getInputStream().buffered())
        val out = s.getOutputStream()
        input = din
        output = out

        // 1. 版本协商：服务端先说 "RFB 003.008\n"
        val serverVersion = ByteArray(12)
        din.readFully(serverVersion)
        val version = String(serverVersion, Charsets.US_ASCII)
        require(version.startsWith("RFB ")) { "not an RFB server: $version" }

        // 我们固定用 3.8，QEMU 支持
        out.write("RFB 003.008\n".toByteArray(Charsets.US_ASCII))
        out.flush()

        // 2. 安全类型
        val typeCount = din.readUnsignedByte()
        require(typeCount > 0) { "server offered no security type" }
        val types = IntArray(typeCount) { din.readUnsignedByte() }
        if (!types.contains(1)) {
            // 只给 2（VNC 口令，DES 认证）说明 QEMU 侧开了 password=on。
            // 这是配置问题，重连一万次也不会成功，要直接告诉用户，而不是刷"重试中"。
            throw Fatal(
                if (types.contains(2)) "QEMU 要求 VNC 密码，当前版本不支持口令认证"
                else "服务端不接受无认证连接（安全类型 ${types.joinToString()}）"
            )
        }
        out.write(1) // None
        out.flush()

        // 3. SecurityResult（3.8 里选 None 也会发）
        val result = din.readInt()
        if (result != 0) {
            val reasonLen = runCatching { din.readInt() }.getOrDefault(0)
            val reason = if (reasonLen in 1..4096) {
                val buf = ByteArray(reasonLen)
                din.readFully(buf)
                String(buf, Charsets.UTF_8)
            } else "unknown"
            error("security handshake failed: $reason")
        }

        // 4. ClientInit：shared = 1，允许多个客户端
        out.write(1)
        out.flush()

        // 5. ServerInit
        val w = din.readUnsignedShort()
        val h = din.readUnsignedShort()
        // 跳过服务端默认像素格式，我们马上要覆盖它
        val serverPf = ByteArray(16)
        din.readFully(serverPf)
        val nameLen = din.readInt()
        if (nameLen in 1..65535) {
            val buf = ByteArray(nameLen)
            din.readFully(buf)
            Log.i(TAG, "server name: ${String(buf, Charsets.UTF_8)}")
        }

        fbWidth = w
        fbHeight = h
        allocate(w, h)

        // 6. 请求 true-colour。HIGH=32bpp；ECO=RGB565，传输量减半。
        sendPixelFormat()
        sendEncoding()

        // 7. 全量请求一次
        requestUpdate(incremental = false)

        listener.onReady(w, h)
        Log.i(TAG, "handshake done: ${w}x$h")
    }

    private fun allocate(w: Int, h: Int) {
        // 同尺寸（每次重连都会走到这里）必须复用，否则重连几次就是几十 MB 垃圾。
        // 尺寸变了不主动 recycle：UI 线程可能正在 draw 旧的那张，交给 GC 更安全。
        if (w == fbWidth && h == fbHeight && bitmap != null && pixels.size == w * h) return
        fbWidth = w
        fbHeight = h
        pixels = IntArray(w * h)
        bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    }

    private fun sendPixelFormat() {
        val out = output ?: return
        val msg = ByteArray(20)
        msg[0] = 0 // message-type: SetPixelFormat
        // msg[1..3] padding
        msg[4] = quality.bitsPerPixel.toByte()
        msg[5] = if (quality == ColorQuality.ECO) 16 else 24
        msg[6] = 0 // big-endian-flag = 0，小端
        msg[7] = 1 // true-colour-flag
        if (quality == ColorQuality.ECO) {
            putShort(msg, 8, 31)  // red-max
            putShort(msg, 10, 63) // green-max
            putShort(msg, 12, 31) // blue-max
            msg[14] = 11
            msg[15] = 5
            msg[16] = 0
        } else {
            putShort(msg, 8, 255)
            putShort(msg, 10, 255)
            putShort(msg, 12, 255)
            msg[14] = 16
            msg[15] = 8
            msg[16] = 0
        }
        out.write(msg)
        out.flush()
    }

    private fun sendEncoding() {
        val out = output ?: return
        val encodings = intArrayOf(ENC_RAW, ENC_COPY_RECT, ENC_DESKTOP_SIZE)
        val msg = ByteArray(4 + encodings.size * 4)
        msg[0] = 2 // SetEncodings
        putShort(msg, 2, encodings.size)
        encodings.forEachIndexed { i, e ->
            val o = 4 + i * 4
            msg[o] = (e ushr 24).toByte()
            msg[o + 1] = (e ushr 16).toByte()
            msg[o + 2] = (e ushr 8).toByte()
            msg[o + 3] = e.toByte()
        }
        out.write(msg)
        out.flush()
    }

    private fun requestUpdate(incremental: Boolean) {
        val out = output ?: return
        val msg = ByteArray(10)
        msg[0] = 3 // FramebufferUpdateRequest
        msg[1] = if (incremental) 1 else 0
        putShort(msg, 2, 0)
        putShort(msg, 4, 0)
        putShort(msg, 6, fbWidth)
        putShort(msg, 8, fbHeight)
        out.write(msg)
        out.flush()
    }

    // ---------------------------------------------------------------- 读帧

    private fun readLoop() {
        val din = input ?: return
        while (running) {
            val type = din.readUnsignedByte()
            when (type) {
                0 -> handleFramebufferUpdate(din)
                1 -> handleColourMap(din)
                2 -> {} // Bell
                3 -> handleCutText(din)
                else -> {
                    Log.w(TAG, "unknown server message $type, dropping connection")
                    error("unknown server message $type")
                }
            }
        }
    }

    private fun handleFramebufferUpdate(din: DataInputStream) {
        din.readUnsignedByte() // padding
        val rects = din.readUnsignedShort()
        var dirty = false
        // DesktopSize 只做记录，等这一帧的 rect 全部读完再换缓冲：
        // 同一帧里剩下的 rect 是按旧尺寸算的，提前换会直接把下标算错。
        var pendingW = 0
        var pendingH = 0

        for (r in 0 until rects) {
            val x = din.readUnsignedShort()
            val y = din.readUnsignedShort()
            val w = din.readUnsignedShort()
            val h = din.readUnsignedShort()
            val enc = din.readInt()

            when (enc) {
                ENC_RAW -> {
                    readRawRect(din, x, y, w, h)
                    dirty = true
                }

                ENC_COPY_RECT -> {
                    val sx = din.readUnsignedShort()
                    val sy = din.readUnsignedShort()
                    copyRect(sx, sy, x, y, w, h)
                    dirty = true
                }

                ENC_DESKTOP_SIZE -> {
                    // 分辨率变了（QEMU 的 ramfb 在 loader 切换模式时会触发）
                    // 实测：QEMU 初始给 1136x2048，随后改成 1125x2048，不处理会错位。
                    // 注意不能在这里 return：同一条消息后面可能还有别的 rect，
                    // 提前退出会把字节流读错位，下一帧开始就把像素当成消息类型。
                    if (w != fbWidth || h != fbHeight) {
                        Log.i(TAG, "desktop resize ${fbWidth}x$fbHeight -> ${w}x$h")
                        pendingW = w
                        pendingH = h
                    }
                }

                else -> {
                    error("server used an encoding we did not ask for: $enc")
                }
            }
        }

        if (pendingW > 0) {
            allocate(pendingW, pendingH)
            listener.onReady(pendingW, pendingH)
            // 尺寸变了必须重来一份全量，旧的增量请求已经没有意义
            requestUpdate(incremental = false)
            return
        }

        if (dirty) {
            val bmp = bitmap ?: return
            bmp.setPixels(pixels, 0, fbWidth, 0, 0, fbWidth, fbHeight)
            listener.onFramebuffer(bmp, fbWidth, fbHeight)
        }

        // 继续要下一帧（增量）
        requestUpdate(incremental = true)
    }

    /** Raw 编码按协商格式解码：HIGH 为 32 位 XRGB，ECO 为 16 位 RGB565。 */
    private fun readRawRect(din: DataInputStream, x: Int, y: Int, w: Int, h: Int) {
        if (x + w > fbWidth || y + h > fbHeight) {
            error("rect ${w}x$h at $x,$y exceeds framebuffer ${fbWidth}x$fbHeight")
        }
        val bytesPerPixel = quality.bitsPerPixel / 8
        val buf = ByteArray(w * bytesPerPixel)
        val px = pixels

        for (row in 0 until h) {
            din.readFully(buf)
            val di = (y + row) * fbWidth + x
            if (quality == ColorQuality.ECO) {
                PixelDecoder.rgb565(buf, 0, px, di, w)
            } else {
                PixelDecoder.xrgb8888(buf, 0, px, di, w)
            }
        }
    }

    private fun copyRect(sx0: Int, sy0: Int, x0: Int, y0: Int, w0: Int, h0: Int) {
        val px = pixels
        val sx = sx0.coerceIn(0, fbWidth)
        val x = x0.coerceIn(0, fbWidth)
        val sy = sy0.coerceIn(0, fbHeight)
        val y = y0.coerceIn(0, fbHeight)
        // 宽高按源/目标各自剩余空间夹紧。QEMU 正常不会越界，
        // 但一旦越界 arraycopy 会写穿 IntArray 造成花屏甚至崩溃。
        val w = minOf(w0, fbWidth - sx, fbWidth - x)
        val h = minOf(h0, fbHeight - sy, fbHeight - y)
        if (w <= 0 || h <= 0) return

        // 逐行复制，中间垫一行避免同行内重叠时自己覆盖自己
        val row = IntArray(w)
        // 往下挪的时候必须倒着抄：正着抄会把还没读到的源行先覆盖掉，
        // 表现是拖动时画面出现「拖影」或整块变花。
        val reverse = y > sy
        for (k in 0 until h) {
            val i = if (reverse) h - 1 - k else k
            System.arraycopy(px, (sy + i) * fbWidth + sx, row, 0, w)
            System.arraycopy(row, 0, px, (y + i) * fbWidth + x, w)
        }
    }

    private fun handleColourMap(din: DataInputStream) {
        // 我们请求 true-colour，正常情况下不会收到；收到就跳过
        din.readUnsignedByte()
        din.readUnsignedShort()
        val count = din.readUnsignedShort()
        val skip = ByteArray(count * 6)
        din.readFully(skip)
    }

    private fun handleCutText(din: DataInputStream) {
        // 协议：3 字节 padding + 4 字节长度 + 正文。
        // 旧实现读了 3 字节就接着读长度，把 padding 的最后一个字节当成长度高字节，
        // 于是长度和正文全部错位 —— 之后整个字节流都读歪，画面直接花掉。
        repeat(3) { din.readByte() }
        val len = din.readInt()
        if (len < 0 || len > 64 * 1024 * 1024) error("cut-text length out of range: $len")
        // 必须把正文整段吃掉，少一个字节后面所有消息都会错位
        var left = len
        while (left > 0) {
            val n = din.skipBytes(left)
            if (n <= 0) {
                din.readFully(ByteArray(left))
                return
            }
            left -= n
        }
    }

    // ---------------------------------------------------------------- 工具

    private fun putShort(buf: ByteArray, off: Int, v: Int) {
        buf[off] = (v ushr 8).toByte()
        buf[off + 1] = v.toByte()
    }

    private fun closeQuietly() {
        runCatching { socket?.close() }
        socket = null
        input = null
        output = null
    }
}
