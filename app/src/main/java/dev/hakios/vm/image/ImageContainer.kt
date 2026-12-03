package dev.hakios.vm.image

import android.content.res.AssetManager
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.zip.CRC32
import java.util.zip.Inflater

/**
 * APK 里的 `system.apfs`：分块压缩 + 分卷 + 纯顺序读取。
 *
 * ## 为什么不直接塞原文件
 *
 * 镜像 2362 MiB。原样进 APK 就是 2.4 GB 安装包，加上解压要的空间，多数手机装不下。
 * 实测这部分数据按 4 MiB 分块做 deflate 能压到 1.04×，也就是 APK 里 2.23 GiB。
 * 压不动是正常的 —— APFS 镜像里大部分是已经压缩过的 IPA 内容与稀疏区域。
 *
 * 试过 xz 与 zstd：LZMA 只多压 3~7 个百分点，代价是解压慢五倍、还要在手机上塞一个
 * 1 MB 的解码器。deflate 是 JDK 自带，解压最快，所以选它。
 *
 * ## 为什么分块
 *
 * 启动时镜像要写到 guest 物理内存的**固定偏移**（0xFC000000 - 0x40000000 = 3016 MiB 处）。
 * 一条 gzip 流只能从头顺解到那个位置，前面 3 GB 全白解。分块后每块的长度写在索引里，
 * 读到哪块解哪块，顺序走一趟就完成。
 *
 * ## 为什么分卷
 *
 * AGP 打包 asset 对单个文件用 32 位长度数组，超过 2 GiB 直接
 * `Required array size too large`（踩过）。切成 900 MiB 一卷，App 侧用
 * [SequenceInputStream] 串成一条流即可，格式完全不用变。
 *
 * ## 文件格式（小端）
 *
 * ```
 * 0   4  magic "HAKI"
 * 4   4  version = 1
 * 8   8  raw_size      原始镜像字节数
 * 16  4  block_size    每块原始字节数（4 MiB）
 * 20  4  block_count
 * 24  8  index_offset  索引区偏移（= 48）
 * 32  8  index_tokens  索引区字节数
 * 40  8  data_offset   第一个压缩块的偏移
 * ```
 *
 * 索引是 `block_count` 组相邻的变长整数：
 * `varint(compressed_len) varint(delta)`，第一组的 delta 是原始长度，其余是
 * 「比 block_size 少多少」。
 */
class ImageContainer private constructor(
    val rawSize: Long,
    val blockSize: Int,
    val blockCount: Int,
    private val compLen: IntArray,
    private val rawLen: IntArray,
    private val dataOffset: Long,
) {

    companion object {
        private const val MAGIC = "HAKI"
        private const val VERSION = 1
        private const val HEADER = 48

        /**
         * 打开 assets 里的容器。
         *
         * 索引很小（600 个块 → 约 3 KB），在这里一次性读完解析掉；
         * 返回时流正好停在第一个数据块之前。
         */
        fun open(assets: AssetManager): ImageContainer {
            val names = volumeNames(assets)
            require(names.size == ImageInfo.VOLUMES) {
                "镜像分卷数量不对：找到 ${names.size} 个，应该是 ${ImageInfo.VOLUMES} 个"
            }
            return open(names) { name -> assets.open("${ImageInfo.DIR}/$name") }
        }

        /**
         * 与 AssetManager 解耦的版本，方便在 JVM 上直接拿 zip 验证读取逻辑。
         */
        internal fun open(names: List<String>, opener: (String) -> InputStream): ImageContainer {
            require(names.isNotEmpty()) { "没有找到镜像分卷（assets/${ImageInfo.DIR}/）" }

            val stream = openVolumes(names, opener)
            val header = ByteArray(HEADER)
            readFully(stream, header, HEADER)

            require(String(header, 0, 4, Charsets.US_ASCII) == MAGIC) {
                "镜像容器标识不对，APK 可能损坏"
            }
            val version = le32(header, 4)
            require(version == VERSION.toLong()) { "镜像容器版本 $version，本 App 只认 $VERSION" }

            val rawSize = le64(header, 8)
            val blockSize = le32(header, 16).toInt()
            val blockCount = le32(header, 20).toInt()
            val indexOffset = le64(header, 24)
            val tokens = le64(header, 32).toInt()
            val dataOffset = le64(header, 40)

            // 头后面紧跟着索引，正常情况下 indexOffset == HEADER
            if (indexOffset > HEADER.toLong()) {
                skipFully(stream, indexOffset - HEADER.toLong())
            }
            val buf = ByteArray(tokens)
            readFully(stream, buf, tokens)

            val compLen = IntArray(blockCount)
            val rawLen = IntArray(blockCount)
            var p = 0
            fun varint(): Int {
                var shift = 0
                var result = 0
                while (true) {
                    val b = buf[p++].toInt() and 0xFF
                    result = result or ((b and 0x7F) shl shift)
                    if (b and 0x80 == 0) return result
                    shift += 7
                }
            }
            for (i in 0 until blockCount) {
                compLen[i] = varint()
                val delta = varint()
                rawLen[i] = if (i == 0) delta else blockSize - delta
            }

            // 索引之后若还有空隙，跳过去
            skipFully(stream, dataOffset - indexOffset - tokens)

            return ImageContainer(rawSize, blockSize, blockCount, compLen, rawLen, dataOffset)
                .also { it.stream = stream }
        }

        /**
         * 分卷名字是可预测的（BASE.000 … BASE.00N），所以不依赖 AssetManager.list()。
         *
         * 这一点很重要：分卷是构建后由 tools/pack-image.sh 直接追加进 zip 的，
         * zip 里没有 `assets/system/` 这个目录 entry，某些 ROM 的 AssetManager
         * 对「没有目录项的前缀」list 出来是空的。按名字拼就绕开了这个不确定性。
         */
        private fun volumeNames(assets: AssetManager): List<String> {
            // 先问 AssetManager 要目录列表（分卷是 aapt 打包进去时最可靠的路子）
            val listed = runCatching {
                assets.list(ImageInfo.DIR)
                    ?.filter { it.startsWith(ImageInfo.BASE + ".") }
                    ?.sorted()
                    .orEmpty()
            }.getOrDefault(emptyList())
            if (listed.isNotEmpty()) return listed

            // 再按可预测的名字逐个探测（分卷是构建后由 pack-image.sh 直接写进 zip 的，
            // 有些 ROM 的 AssetManager 对「没有目录项的前缀」list 出来是空的）
            val out = ArrayList<String>(ImageInfo.VOLUMES)
            for (i in 0 until ImageInfo.VOLUMES) {
                val name = "%s.%03d".format(ImageInfo.BASE, i)
                val present = runCatching {
                    assets.open("${ImageInfo.DIR}/$name").close()
                    true
                }.getOrDefault(false)
                if (present) out += name else break
            }
            return out
        }

        /**
         * 把所有分卷串成一条流。
         *
         * 自定义 Enumeration 而不是直接传 list：分卷缺失时要立刻报错，
         * 而不是让 SequenceInputStream 悄悄提前结束、最后表现成「镜像解压不完整」。
         */
        private fun openVolumes(names: List<String>, opener: (String) -> InputStream): InputStream {
            var i = 0
            val it = object : java.util.Enumeration<InputStream> {
                override fun hasMoreElements() = i < names.size
                override fun nextElement(): InputStream {
                    val s = opener(names[i])
                    i++
                    return s
                }
            }
            return java.io.SequenceInputStream(it)
        }

        internal fun le32(b: ByteArray, o: Int): Long =
            (b[o].toLong() and 0xFF) or
                ((b[o + 1].toLong() and 0xFF) shl 8) or
                ((b[o + 2].toLong() and 0xFF) shl 16) or
                ((b[o + 3].toLong() and 0xFF) shl 24)

        internal fun le64(b: ByteArray, o: Int): Long =
            le32(b, o) or (le32(b, o + 4) shl 32)

        private fun readFully(s: InputStream, buf: ByteArray, len: Int) {
            var off = 0
            while (off < len) {
                val n = s.read(buf, off, len - off)
                if (n < 0) throw IOException("镜像容器读取提前结束（$off / $len）")
                off += n
            }
        }

        private fun skipFully(s: InputStream, count: Long) {
            var left = count
            while (left > 0) {
                val n = s.skip(left)
                if (n <= 0) {
                    // skip 在部分流上会返回 0，改用单字节读兜底
                    if (s.read() < 0) throw IOException("镜像容器跳过数据失败")
                    left -= 1
                } else {
                    left -= n
                }
            }
        }
    }

    /** 头部解析完、流已定位到数据区；[extractTo] 与 [verify] 各只能调用一次。 */
    private var stream: InputStream? = null

    /**
     * 顺序解出全部块并写到 `dst` 的 `offset` 处。dst 不存在会被创建。
     *
     * 这是首次启动最重的一步：2.3 GiB 的解压 + 写入，实测中端机上 1~3 分钟。
     *
     * @return 是否完整写出
     */
    fun extractTo(dst: File, offset: Long, onProgress: ((Long, Long) -> Unit)? = null): Boolean {
        val src = stream ?: throw IllegalStateException("这个容器已经用过了，请重新 open()")
        stream = null

        dst.parentFile?.mkdirs()
        var written = 0L
        val maxComp = compLen.max()
        val cbuf = ByteArray(maxComp)
        val inflater = Inflater(false)

        src.use { input ->
            RandomAccessFile(dst, "rw").use { out ->
                try {
                    for (i in 0 until blockCount) {
                        readFully(input, cbuf, compLen[i])
                        val plain = inflateBlock(inflater, cbuf, compLen[i], rawLen[i])
                        out.seek(offset + written)
                        out.write(plain, 0, rawLen[i])
                        written += rawLen[i]
                        if (i and 7 == 0 || i == blockCount - 1) {
                            onProgress?.invoke(written, rawSize)
                        }
                    }
                } finally {
                    inflater.end()
                }
            }
        }
        return written == rawSize
    }

    /** 解一遍并算 CRC32，用于确认解出来的内容和服务端一致。 */
    fun verify(): Long {
        val src = stream ?: throw IllegalStateException("容器已经用过了")
        stream = null
        val crc = CRC32()
        val cbuf = ByteArray(compLen.max())
        val inflater = Inflater(false)
        var n = 0L
        src.use { input ->
            try {
                for (i in 0 until blockCount) {
                    readFully(input, cbuf, compLen[i])
                    val plain = inflateBlock(inflater, cbuf, compLen[i], rawLen[i])
                    crc.update(plain, 0, rawLen[i])
                    n += rawLen[i]
                }
            } finally {
                inflater.end()
            }
        }
        check(n == rawSize) { "解出的长度不对：$n / $rawSize" }
        return crc.value
    }

    /**
     * 每块都新建 Inflater 太重（600 次），复用同一个实例。
     * 复用时要 reset()，否则上一块的字典状态会带进来。
     */
    private fun inflateBlock(inf: Inflater, src: ByteArray, len: Int, expected: Int): ByteArray {
        inf.reset()
        inf.setInput(src, 0, len)
        val out = ByteArray(expected)
        var off = 0
        while (off < expected) {
            val n = inf.inflate(out, off, expected - off)
            if (n == 0) {
                if (inf.finished() || inf.needsInput() || inf.needsDictionary()) break
            }
            off += n
        }
        if (off != expected) throw IOException("块解压不完整：$off / $expected")
        return out
    }

    fun summary(): String = String.format(
        "%.2f GiB · %d 块 × %d MiB · %d 卷",
        rawSize / 1024.0 / 1024 / 1024, blockCount, blockSize shr 20, ImageInfo.VOLUMES,
    )
}
