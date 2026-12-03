package dev.hakios.vm.image

/**
 * 由 tools/embed-image.py 自动生成，**不要手改**。
 *
 * 换镜像时重新跑一次脚本，ID 变了 App 会判定本机镜像过期并自动重新解压。
 */
object ImageInfo {
    /** 容器内容指纹，用于判断本机已经解压出来的镜像是否过期。 */
    const val ID = "5b94faad07a5e71f"

    /** 原始 system.apfs 字节数。 */
    const val RAW_SIZE = 2476720128L

    /** 分卷所在的 assets 目录。 */
    const val DIR = "system"

    /** 分卷文件名前缀，完整名字是 system.apfs.hki.000、system.apfs.hki.001 … */
    const val BASE = "system.apfs.hki"

    /** 分卷数量。 */
    const val VOLUMES = 3

    /** 每个块解出的原始字节数。 */
    const val BLOCK_SIZE = 4194304

    /** 全部分卷加起来的大小。 */
    const val CONTAINER_SIZE = 2390991582L
}
