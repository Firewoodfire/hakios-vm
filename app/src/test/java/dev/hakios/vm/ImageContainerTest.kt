package dev.hakios.vm

import dev.hakios.vm.image.ImageContainer
import dev.hakios.vm.image.ImageInfo
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/**
 * 直接拿打包好的 APK 当输入，喂进真实的 ImageContainer。
 *
 * 这是整条链路上唯一能自动验证的部分：APK 里的分卷能不能按索引解出来、
 * 解完的 CRC 对不对。真机上跑 QEMU 那一步验证不了。
 */
class ImageContainerTest {

    // gradle 的测试工作目录是 app/，本地 IDE 里可能是根目录，两种都找一下
    private val apk = listOf(
        File("dist/HakiosVM-1.1.0.apk"),
        File("../dist/HakiosVM-1.1.0.apk"),
    ).firstOrNull { it.exists() } ?: File("dist/HakiosVM-1.1.0.apk")

    @Test
    fun verifyEmbeddedImage() {
        if (!apk.exists()) {
            println("没有 ${apk.path}，跳过")
            return
        }

        ZipFile(apk).use { zip ->
            val names = ImageInfo.let { info ->
                (0 until info.VOLUMES).map { "%s.%03d".format(info.BASE, it) }
            }.filter { zip.getEntry("assets/${ImageInfo.DIR}/$it") != null }

            assertEquals("APK 里的分卷数量不对", ImageInfo.VOLUMES, names.size)

            // AssetManager.open("system/x") 在 zip 里就是 "assets/system/x"，
            // 这里手工补上前缀，等价于运行时的路径解析
            val container = ImageContainer.open(names) { n ->
                zip.getInputStream(zip.getEntry("assets/${ImageInfo.DIR}/$n"))
            }

            println("容器：${container.summary()}")
            assertEquals("镜像大小不符", ImageInfo.RAW_SIZE, container.rawSize)

            val crc = container.verify()
            println("CRC32 = %08x".format(crc))
            // 与生成端（tools/embed-image.py 打印的 678b7274）比对
            assertEquals("解出来的内容和源镜像不一致", 0x678b7274L, crc)
            assertTrue(true)
        }
    }
}
