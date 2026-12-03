plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.hakios.vm"
    compileSdk = 34
    buildFeatures { buildConfig = true }

    defaultConfig {
        applicationId = "dev.hakios.vm"
        minSdk = 26
        targetSdk = 34
        versionCode = 40
        versionName = "1.2.28-gunyah"

        // 只发 arm64：QEMU 宿主与 guest 同为 aarch64，省掉一层翻译开销。
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    // QEMU 可执行文件以 lib*.so 的形式放在 jniLibs 里：
    // Android 会把它解压到 nativeLibraryDir（可执行分区），从而绕过 Android 10+
    // 对 app 私有目录 exec 的限制。这是 Termux 之外的通行做法。
    packaging {
        jniLibs {
            useLegacyPackaging = true

            // 绝对不能让 AGP 去 strip 这批库。
            //
            // 1.2.2 及之前的包，`stripDebugDebugSymbols` 把它们尾巴上的调试节删掉、
            // 文件内容整体前移，却**没有同步修改 program header 的 p_vaddr**。
            // 结果 32 个库（含 libqemu-system-aarch64.so）出现 p_vaddr 与 p_offset
            // 不同余（例如 libqemu 的 .interp 段：offset 0x1d84340 / vaddr 0x1dd0000，
            // 差 0xBCC0，不是页的整数倍）。
            //
            // bionic 加载这种段时算出非页对齐的 mmap 偏移 → MAP_FAILED → 错误路径上
            // 踩空 → SIGSEGV。崩在 main 之前，连一句 "CANNOT LINK" 都来不及打印，
            // debuggerd 也来不及接管，于是表现为真机上那句：
            //     probe: 探针退出码 139（没有任何输出）
            // 跟内存档位、root、Gunyah 加速统统无关 —— 包本身就是坏的，在任何
            // Android 设备上都起不来。
            //
            // 代价是多占几 MB，换一个能跑的包，值。
            keepDebugSymbols.addAll(listOf("**/*.so"))
        }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all { it.systemProperty("robolectric.logging", "stdout") }
        }
    }

    androidResources {
        // hki：系统镜像容器，内部每个块已经 deflate 过，再压一遍收益接近 0，
        //      却要在打包时多花十几分钟、安装时多花一倍时间。
        // gzp：固件的 gzip 形态（64 MB pflash → 1.2 MB）。不能叫 .gz，
        //      aapt2 见到 .gz 会自动解压并去掉后缀，128 MB 原始固件就进包了（实测）。
        // bin / efi：payload 与 loader，运行时直接读，不压缩省一次解压。
        // rom：option ROM 桩，1 KB，压不压都无所谓，放这里图个干净。
        noCompress += listOf("hki", "gzp", "bin", "efi", "fd", "rom")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("androidx.lifecycle:lifecycle-service:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.13")
    // 注：Robolectric 在 aarch64 Linux 上会因缺 conscrypt 的 linux-aarch_64 原生库而
    // UnsatisfiedLinkError（conscrypt-openjdk-uber 里也没有这个 ABI）。
    // 所以 UI 类测试只能在 x86_64 主机/真机上跑；纯逻辑测试（显示几何、参数、SoC 表）不受影响。
}

// ---------------------------------------------------------------------------
// 源码仓库故意不带运行时二进制（见仓库根目录 BUILD.md）。
// 缺件时不要让开发者靠「装上去点启动」才发现，这里在编译前直接说清楚。
// 只告警不中断：纯逻辑单元测试不需要这些文件，CI 也要能跑。
// ---------------------------------------------------------------------------
// 提示一律用 ASCII：Gradle 的控制台编码跟随 locale，非 UTF-8 环境下中文会变成问号。
val runtimeAssets = listOf(
    "src/main/jniLibs/arm64-v8a/libqemu-system-aarch64.so" to "QEMU executable",
    "src/main/assets/firmware/AAVMF_CODE.fd.gzp" to "AAVMF firmware",
    "src/main/assets/firmware/AAVMF_VARS.fd.gzp" to "AAVMF vars template",
    "src/main/assets/hakios/loader.efi" to "loader.efi",
    "src/main/assets/hakios/payload.bin" to "kernel payload",
)

val checkRuntimeAssets by tasks.registering {
    description = "Report runtime binaries that the source repository does not ship"
    group = "help"
    doLast {
        val missing = runtimeAssets.filter { (path, _) -> !file(path).exists() }
        if (missing.isEmpty()) {
            logger.lifecycle("Runtime binaries: all present.")
            return@doLast
        }
        logger.warn(
            "\n============================================================\n" +
                "Runtime binaries missing: ${missing.size}. The APK will build and install,\n" +
                "but starting the VM will stop at \"incomplete runtime files\":\n" +
                missing.joinToString("\n") { (path, name) -> "  - $name  ($path)" } +
                "\n\nSee BUILD.md, or run tools/check-assets.sh for the full checklist.\n" +
                "Unit tests do not need these files.\n" +
                "============================================================\n"
        )
    }
}

tasks.named("preBuild") { dependsOn(checkRuntimeAssets) }
