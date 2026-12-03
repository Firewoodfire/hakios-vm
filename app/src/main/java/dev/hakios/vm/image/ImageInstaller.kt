package dev.hakios.vm.image

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.IOException

/**
 * 把 APK 里的镜像展开到 `ram.img` 的固定偏移处。
 *
 * ## 以前是什么样
 *
 * 镜像 2.4 GB，塞不进 APK，只能让用户先用 adb 推一遍，或者在 App 里点「选择镜像文件」
 * 再复制一份 —— 磁盘上要额外占 2.4 GB，用户还得自己找文件。
 *
 * ## 现在
 *
 * 容器在 APK 里占 2.23 GiB，首次启动时边解压边写进稀疏的 ram.img，**不产生任何临时文件**。
 * 之后每次启动只比对一次戳记，几乎零成本。
 *
 * ## 为什么能省掉这一份磁盘
 *
 * `system.apfs` 的归宿本来就是 guest 物理内存 3 GB 偏移处（见 QemuLauncher.ramImage 的注释），
 * QEMU 通过 mem-path 把它当 RAM 用。所以解压写到 ram.img 里，等于直接写到终点。
 */
class ImageInstaller(private val context: Context) {

    companion object {
        const val TAG = "ImageInstaller"
        private const val STAMP = "ram.stamp"
    }

    sealed class Result {
        /** 已经就绪，没动过磁盘。 */
        object Ready : Result()

        /** 解压完成，tookMs 是耗时。 */
        data class Extracted(val tookMs: Long) : Result()

        /** 失败。shortOfSpace 为 true 时文案要强调空间。 */
        data class Failed(val message: String, val shortOfSpace: Boolean = false) : Result()
    }

    fun stampFile(): File = File(context.filesDir, "qemu/$STAMP")

    /**
     * 长度不够时，能不能靠「扩文件」解决。
     *
     * 判据：镜像那一整段（offset … offset + RAW_SIZE）都已经落在文件里了，
     * 说明上次写完了。再往后扩只是追加空洞，不会动到已写入的块。
     * 没写完就扩，等于承认上次是半截的，那种情况必须老老实实重解。
     */
    private fun canGrow(dst: File, offset: Long): Boolean =
        dst.length() >= offset + ImageInfo.RAW_SIZE


    /**
     * 确保 ram.img 就位。
     *
     * @param dst  稀疏的 guest 内存镜像
     * @param offset 镜像在 guest 物理内存里的落点
     * @param need 文件总长度（要能同时装下 guest RAM 和这个偏移）
     * @param tag  其它影响内容的参数（镜像 ID、guest 内存大小）
     */
    fun ensure(
        dst: File,
        offset: Long,
        need: Long,
        tag: String,
        onProgress: (progress: Float, text: String) -> Unit,
    ): Result {
        // 戳记里只放「内容」相关的东西（镜像 ID、偏移），**不放文件长度**。
        // 长度只跟 guest RAM 有关，改内存大小不应该让 2.3 GB 的镜像重解一遍。
        val stamp = "$tag:$offset"

        // 1. 戳记对得上、并且文件够长，就直接过
        val sf = stampFile()
        if (dst.exists() && sf.exists() && sf.readText().trim() == stamp) {
            if (dst.length() == need) {
                Log.i(TAG, "ram.img 已就绪（${need / 1024 / 1024} MB）")
                return Result.Ready
            }
            if (dst.length() > need) {
                // 之前用更大的内存跑过，现在调小了：只把尾巴截掉，内容一个字节都不用动
                java.io.RandomAccessFile(dst, "rw").use { it.setLength(need) }
                Log.i(TAG, "ram.img 缩小到 ${need / 1024 / 1024} MB，镜像保留")
                return Result.Ready
            }
            if (canGrow(dst, offset)) {
                // 调大内存：镜像在前半段，扩长度只会追加空洞，不影响已有内容
                java.io.RandomAccessFile(dst, "rw").use { it.setLength(need) }
                Log.i(TAG, "ram.img 扩到 ${need / 1024 / 1024} MB，镜像保留")
                return Result.Ready
            }
        }

        // 2. 空间检查
        //
        // 两笔账，取大的那个：
        //   a) 解镜像：稀疏文件只在实际写到的位置占块，所以 ≈ 镜像大小 + 一点余量；
        //   b) 撑 ram.img 到 -m + 512 MB：这**不是**稀疏占用的全部 —— 文件系统的
        //      fallocate / ftruncate 虽然不写数据，但要能建出这么大的文件，
        //      而且镜像落点固定在 3 GB 偏移处，前面的空洞一旦被文件系统当成「必须落盘」
        //      就会真的吃掉空间。24 GB 档的 ram.img 是 24.5 GiB，比镜像大一个数量级。
        // 以前只算了 a)，于是「空间只剩 5 GB」时让用户去启 24 GB 档，
        // 结果在撑文件的瞬间失败，报的还是「日志里没有明确错误」。
        val free = dst.parentFile?.usableSpace ?: Long.MAX_VALUE
        val willReuse = dst.exists() && sf.exists() && sf.readText().trim() == stamp &&
            dst.length() >= need
        if (!willReuse) {
            val needForImage = ImageInfo.RAW_SIZE + 96L * 1024 * 1024
            // 只增加出来的那部分要空间，不是整档内存。
            val existing = if (dst.exists()) dst.length() else 0L
            val growth = maxOf(0L, need - existing)
            // ram.img 是 memory-backend-file 的 share=off 后端：guest 写内存走 MAP_PRIVATE
            // 的 COW，落到匿名页，文件本身只读不写。所以「把文件撑到 24 GB」只是 ftruncate，
            // 几乎不占盘。旧算法把整档内存算成必需空间，8 GB 手机被要求 20+ GB 空间，
            // 明明能跑的用户直接卡在「空间不够」上。
            val needDisk = maxOf(needForImage, minOf(growth, 512L * 1024 * 1024) + 128L * 1024 * 1024)
            if (free < needDisk) {
                return Result.Failed(
                    String.format(
                        "这一步需要约 %.1f GB 可用空间（主要是 2.3 GB 镜像本体要解开），现在只剩 %.1f GB。\n" +
                            "要么清理存储，要么把内存降一档再试。",
                        needDisk / 1e9, free / 1e9,
                    ),
                    shortOfSpace = true,
                )
            }
        }

        val t0 = SystemClock.elapsedRealtime()
        try {
            // 先占好长度：之后按块写到固定偏移，QEMU 才能把它当整块 RAM 映射
            java.io.RandomAccessFile(dst, "rw").use { it.setLength(need) }

            onProgress(0f, "读取安装包…")
            val container = ImageContainer.open(context.assets)
            Log.i(TAG, "容器：${container.summary()}")

            if (container.rawSize != ImageInfo.RAW_SIZE) {
                return Result.Failed(
                    "内置镜像大小不符（${container.rawSize} ≠ ${ImageInfo.RAW_SIZE}），APK 可能不完整",
                )
            }

            val ok = container.extractTo(dst, offset) { done, total ->
                onProgress(
                    (done.toFloat() / total).coerceIn(0f, 1f),
                    "展开系统镜像",
                )
            }
            if (!ok) {
                dst.delete()
                return Result.Failed("镜像解压不完整，请重试")
            }

            // 先确认镜像真的落盘，再写戳记。反过来的话，进程被杀/断电会留下
            // 「戳记在、数据缺一截」的 ram.img，下次启动直接按「已就绪」拿去引导。
            runCatching { java.io.RandomAccessFile(dst, "rw").use { it.fd.sync() } }
            writeStamp(sf, stamp)
            val ms = SystemClock.elapsedRealtime() - t0
            Log.i(TAG, "解压完成 ${ms}ms")
            onProgress(1f, "系统镜像就绪")
            return Result.Extracted(ms)
        } catch (e: Exception) {
            Log.e(TAG, "ensure 失败", e)
            sf.delete()
            dst.delete()
            return Result.Failed("解压内置镜像失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** 写戳记并 fsync：不 fsync 的 writeText 在断电后可能留下空文件。 */
    private fun writeStamp(file: File, text: String) {
        file.parentFile?.mkdirs()
        java.io.RandomAccessFile(file, "rwd").use {
            it.write(text.toByteArray())
            it.fd.sync()
        }
    }

    /** 让下一次启动重新解压（换镜像后调用）。 */
    fun invalidate() {
        stampFile().delete()
    }

    /** 这个 APK 是否真的带了镜像。 */
    fun hasEmbedded(): Boolean = try {
        context.assets.open("${ImageInfo.DIR}/${ImageInfo.BASE}.000").use { true }
    } catch (e: IOException) {
        false
    }

    fun embeddedDescription(): String =
        String.format("%.2f GiB", ImageInfo.RAW_SIZE / 1024.0 / 1024 / 1024)
}
