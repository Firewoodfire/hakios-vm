package dev.hakios.vm

import android.app.ActivityManager
import android.os.Build
import android.os.Bundle
import android.os.StatFs
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import dev.hakios.vm.image.ImageInfo
import dev.hakios.vm.qemu.AccelProbe
import dev.hakios.vm.qemu.QemuLauncher
import dev.hakios.vm.qemu.SocCapabilities
import dev.hakios.vm.ui.AppSettings
import dev.hakios.vm.ui.ColorQuality
import dev.hakios.vm.ui.ScaleMode
import dev.hakios.vm.ui.ScreenGeometry
import dev.hakios.vm.ui.SettingsCategory
import dev.hakios.vm.ui.UiAppearance
import androidx.appcompat.widget.SwitchCompat
import android.widget.ImageButton
import java.io.File

/**
 * 全部设置的独立页面。
 *
 * 以前是一个 AlertDialog：内容一多，弹窗高度被系统压住，底部的内存/处理器
 * 滑条根本够不到 —— 用户说的「设置显示不全」就是这个。做成 Activity 之后
 * 可以整页滚动、分组、加说明，也不再受对话框最大高度的限制。
 *
 * 所有改动都**立即写盘**，不需要「保存」按钮：改完返回主界面就生效
 * （内存/处理器/网络要下次开机）。
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var column: LinearLayout
    private lateinit var pageScroll: ScrollView
    private var activeCategory = SettingsCategory.PERFORMANCE
    private var currentCategory = SettingsCategory.PERFORMANCE
    private val categoryViews = SettingsCategory.entries.associateWith { mutableListOf<View>() }
    private val categoryButtons = mutableMapOf<SettingsCategory, TextView>()
    private fun uiColor(id: Int) = UiAppearance.color(this, id)

    /** 控件往哪儿加：正文列，或者某张卡片里。 */
    private lateinit var container: LinearLayout

    private lateinit var canvasSpinner: Spinner
    private lateinit var canvasHint: TextView
    private lateinit var scaleLabel: TextView
    private lateinit var offsetLabel: TextView
    private lateinit var ramLabel: TextView
    private lateinit var cpuLabel: TextView

    private val scaleOptions = listOf(
        Triple(ScaleMode.SMART, "智能适配", "按比例自动选：接近就铺满，差得多就完整显示。"),
        Triple(ScaleMode.FILL, "铺满屏幕", "等比放大到铺满，会裁掉少量边缘。"),
        Triple(ScaleMode.FIT, "完整显示", "等比缩放，比例不一致时上下或左右留黑边。"),
    )

    private val colorOptions = listOf(
        Triple(ColorQuality.HIGH, "高画质 · 32 位", "画面细腻，传输量最大。"),
        Triple(ColorQuality.ECO, "省资源 · 16 位", "原始像素传输减半，渐变色带略明显。"),
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        val rootView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_stage)
        }

        // ---- 顶部标题栏（固定在滚动区外面，长页面也能随时返回）----
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(16), dp(8))
        }
        val back = ImageButton(this).apply {
            setImageResource(R.drawable.ic_back)
            background = getDrawable(R.drawable.bg_btn_ghost)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            contentDescription = "返回"
            setOnClickListener { finish() }
        }
        val title = TextView(this).apply {
            text = "设置"
            textSize = 28f
            typeface = Fonts.bold(this@SettingsActivity)
            setTextColor(uiColor(R.color.app_text))
            setPadding(dp(14), 0, 0, 0)
        }
        header.addView(back, LinearLayout.LayoutParams(dp(48), dp(48)))
        header.addView(title)

        val divider = View(this).apply { setBackgroundColor(0x14FFFFFF) }

        // ---- 可滚动的正文 ----
        column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(6), dp(18), dp(28))
        }
        container = column
        val scroll = ScrollView(this).apply {
            pageScroll = this
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(column)
        }

        rootView.addView(
            header,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        rootView.addView(
            divider,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)),
        )
        // 宽度必须是 MATCH_PARENT：写成 0 再配 weight 只有「高度」会被分配，
        // 宽度还是 0 —— 整页就是一片空白（1.2.12 的设置页打不开内容就是这个 bug）。
        rootView.addView(
            scroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0).apply { weight = 1f },
        )

        // 系统栏 / 刘海的内边距：不处理的话标题会钻进状态栏、底部被手势条压住。
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val cut = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            header.setPadding(
                dp(8) + bars.left,
                maxOf(bars.top, cut.top, dp(8)),
                dp(16) + bars.right,
                dp(8),
            )
            column.setPadding(
                dp(18) + bars.left,
                dp(6),
                dp(18) + bars.right,
                maxOf(bars.bottom, cut.bottom) + dp(28),
            )
            insets
        }

        setContentView(rootView)
        UiAppearance.systemBars(this)
        buildUi()
    }

    // ------------------------------------------------------------ 页面结构

    private fun buildUi() {
        buildCategoryNavigation()
        val g = AppSettings.geometry(this)

        // ================= 画面 =================
        section("画面")
        card {
            label("适配方式")
            // RadioGroup 的互斥只对**直接子控件**生效，所以 RadioButton 不能包在带说明的容器里
            val scaleGroup = RadioGroup(this@SettingsActivity).apply {
                orientation = RadioGroup.VERTICAL
                setPadding(0, dp(2), 0, dp(2))
            }
            val currentMode = AppSettings.scaleMode(this@SettingsActivity)
            scaleOptions.forEach { (mode, name, _) ->
                scaleGroup.addView(RadioButton(this@SettingsActivity).apply {
                    id = View.generateViewId()
                    text = name
                    textSize = 14f
                    isChecked = currentMode == mode
                    setTextColor(uiColor(R.color.app_text))
                    setPadding(0, dp(4), 0, 0)
                })
            }
            scaleGroup.setOnCheckedChangeListener { group, id ->
                val index = group.indexOfChild(group.findViewById<View>(id))
                val (mode, name, _) = scaleOptions.getOrNull(index) ?: return@setOnCheckedChangeListener
                AppSettings.setScaleMode(this@SettingsActivity, mode)
                VmState.note("画面适配改为「$name」")
            }
            container.addView(scaleGroup)
            caption(scaleOptions.joinToString("\n") { "· ${it.second}：${it.third}" })

            label("色彩与传输")
            val colorGroup = RadioGroup(this@SettingsActivity).apply {
                orientation = RadioGroup.VERTICAL
                setPadding(0, dp(2), 0, dp(2))
            }
            val currentQuality = AppSettings.colorQuality(this@SettingsActivity)
            colorOptions.forEach { (quality, name, _) ->
                colorGroup.addView(RadioButton(this@SettingsActivity).apply {
                    id = View.generateViewId()
                    text = name
                    textSize = 14f
                    isChecked = currentQuality == quality
                    setTextColor(uiColor(R.color.app_text))
                    setPadding(0, dp(4), 0, 0)
                })
            }
            colorGroup.setOnCheckedChangeListener { group, id ->
                val index = group.indexOfChild(group.findViewById<View>(id))
                val (quality, name, _) = colorOptions.getOrNull(index) ?: return@setOnCheckedChangeListener
                AppSettings.setColorQuality(this@SettingsActivity, quality)
                VmState.note("画质改为「$name」，返回后重新连接画面")
            }
            container.addView(colorGroup)
            caption(colorOptions.joinToString("\n") { "· ${it.second}：${it.third}" } +
                "\n16 位只改变手机与 QEMU 之间的传输精度，不改 iOS 内部分辨率。")

            label("显示分辨率（画布）")
            caption(
                "iOS 自己固定 1125×2436，QEMU 没有能改它的参数；这里改的是显示画布——" +
                    "把画面按你选的宽高比放进来。换画布会真实改变画面占比、黑边位置和触摸范围。"
            )
            canvasSpinner = Spinner(this@SettingsActivity).apply {
                adapter = ArrayAdapter(
                    this@SettingsActivity,
                    android.R.layout.simple_spinner_item,
                    AppSettings.CANVAS_PRESETS.map { it.first } + "自定义…",
                ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
                setSelection(findPresetIndex(g))
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(parent: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                        if (pos >= AppSettings.CANVAS_PRESETS.size) {
                            askCustomCanvas()
                            return
                        }
                        val (name, size) = AppSettings.CANVAS_PRESETS[pos]
                        AppSettings.setGeometry(
                            this@SettingsActivity,
                            AppSettings.geometry(this@SettingsActivity).copy(
                                canvasW = size.first,
                                canvasH = size.second,
                            ),
                        )
                        canvasHint.text = canvasHintFor(size.first, size.second)
                        if (pos == 0) {
                            VmState.note("画面改回跟随 guest 原生比例")
                        } else {
                            VmState.note("画布改为 $name")
                        }
                    }

                    override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                }
            }
            container.addView(canvasSpinner)
            canvasHint = caption(canvasHintFor(g.canvasW, g.canvasH))

            label("画面缩放")
            scaleLabel = TextView(this@SettingsActivity).apply {
                text = "${g.scalePercent}%"
                textSize = 13f
                setTextColor(uiColor(R.color.app_accent))
                setPadding(0, 0, 0, dp(2))
            }
            container.addView(scaleLabel)
            container.addView(SeekBar(this@SettingsActivity).apply {
                max = 150          // 50% .. 200%
                progress = g.scalePercent - 50
                setOnSeekBarChangeListener(simpleListener { v ->
                    val percent = v + 50
                    scaleLabel.text = "$percent%"
                    AppSettings.setGeometry(
                        this@SettingsActivity,
                        AppSettings.geometry(this@SettingsActivity).copy(scalePercent = percent),
                    )
                })
            })
            caption("在适配结果之上再缩放。100% 是推荐值；超过 100% 放大会被画布裁掉边缘。")

            label("画面偏移")
            offsetLabel = TextView(this@SettingsActivity).apply {
                text = offsetText(g.offsetXPercent, g.offsetYPercent)
                textSize = 13f
                setTextColor(uiColor(R.color.app_accent))
                setPadding(0, 0, 0, dp(2))
            }
            container.addView(offsetLabel)
            container.addView(row("左右", SeekBar(this@SettingsActivity).apply {
                max = 60           // -30 .. 30
                progress = g.offsetXPercent + 30
                setOnSeekBarChangeListener(simpleListener { v ->
                    AppSettings.setGeometry(
                        this@SettingsActivity,
                        AppSettings.geometry(this@SettingsActivity).copy(offsetXPercent = v - 30),
                    )
                    offsetLabel.text = offsetText(
                        AppSettings.geometry(this@SettingsActivity).offsetXPercent,
                        AppSettings.geometry(this@SettingsActivity).offsetYPercent,
                    )
                })
            }))
            container.addView(row("上下", SeekBar(this@SettingsActivity).apply {
                max = 60
                progress = g.offsetYPercent + 30
                setOnSeekBarChangeListener(simpleListener { v ->
                    AppSettings.setGeometry(
                        this@SettingsActivity,
                        AppSettings.geometry(this@SettingsActivity).copy(offsetYPercent = v - 30),
                    )
                    offsetLabel.text = offsetText(
                        AppSettings.geometry(this@SettingsActivity).offsetXPercent,
                        AppSettings.geometry(this@SettingsActivity).offsetYPercent,
                    )
                })
            }))
            caption("偏移用来把画面推离刘海或手势条，范围 ±30%，超出部分由画布裁掉。")

            switchRow("显示触摸圆圈", AppSettings.touchFeedback(this@SettingsActivity)) {
                AppSettings.prefs(this@SettingsActivity).edit()
                    .putBoolean(AppSettings.KEY_TOUCH_FEEDBACK, it).apply()
            }
            switchRow("显示顶部状态信息", AppSettings.statusPill(this@SettingsActivity)) {
                AppSettings.prefs(this@SettingsActivity).edit()
                    .putBoolean(AppSettings.KEY_STATUS_PILL, it).apply()
            }
            switchRow("隐藏系统栏（沉浸全屏）", AppSettings.immersive(this@SettingsActivity)) {
                AppSettings.prefs(this@SettingsActivity).edit()
                    .putBoolean(AppSettings.KEY_IMMERSIVE, it).apply()
                Toast.makeText(
                    this@SettingsActivity,
                    if (it) "返回后进入沉浸全屏" else "返回后显示状态栏",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }

        // ================= 触控 =================
        section("触控")
        card {
            switchRow("多点触控（十指）", AppSettings.multiTouch(this@SettingsActivity)) {
                AppSettings.prefs(this@SettingsActivity).edit()
                    .putBoolean(AppSettings.KEY_MULTI_TOUCH, it).apply()
            }
            caption("包里的内核已按 Linux 多点协议 B 解析 ABS_MT_SLOT。真机上触摸异常时关掉即可退回单指路径。")

            switchRow("接管音量键与返回键", AppSettings.captureKeys(this@SettingsActivity)) {
                AppSettings.prefs(this@SettingsActivity).edit()
                    .putBoolean(AppSettings.KEY_CAPTURE, it).apply()
            }
            caption("打开后：音量键转给 iOS，返回键 = Home，长按返回 = 收起/展开悬浮球。")
        }

        // ================= 网络 =================
        section("网络 · 下次启动生效")
        card {
            switchRow("让 iOS 内可以上网（实验）", AppSettings.network(this@SettingsActivity)) {
                AppSettings.prefs(this@SettingsActivity).edit()
                    .putBoolean(AppSettings.KEY_NETWORK, it).apply()
                Toast.makeText(
                    this@SettingsActivity,
                    if (it) "已开启：下次启动会给虚拟机加一块 virtio 网卡" else "已关闭",
                    Toast.LENGTH_SHORT,
                ).show()
            }
            caption(
                "用 QEMU 自带的 user-mode NAT（libslirp）：guest 拿 10.0.2.15，DNS 走 10.0.2.3，" +
                    "不需要 root，也不会把手机的网络直接桥进去。\n" +
                    "实验性：镜像里的内核必须认 virtio-net，认不出的话 iOS 里不会出现网络，" +
                    "也不影响启动。开启后需要重新启动虚拟机才生效。"
            )
        }

        // ================= 运行控制 =================
        section("运行控制")
        card {
            val running = VmService.running
            val state = TextView(this@SettingsActivity).apply {
                text = if (running) "虚拟机正在运行" else "虚拟机未运行"
                textSize = 13f
                setTextColor(uiColor(if (running) R.color.app_success else R.color.app_text_secondary))
                setPadding(0, dp(10), 0, dp(4))
            }
            container.addView(state)

            val row = LinearLayout(this@SettingsActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(4), 0, dp(6))
            }
            fun ghost(text: String, onClick: () -> Unit): Button = Button(this@SettingsActivity).apply {
                this.text = text
                isAllCaps = false
                textSize = 13f
                setTextColor(uiColor(R.color.app_text))
                background = getDrawable(R.drawable.bg_btn_ghost)
                stateListAnimator = null
                isEnabled = running
                alpha = if (running) 1f else 0.4f
                setOnClickListener { onClick() }
            }
            row.addView(ghost("暂停") {
                VmService.pause(this@SettingsActivity)
                Toast.makeText(this@SettingsActivity, "已请求暂停", Toast.LENGTH_SHORT).show()
            }, LinearLayout.LayoutParams(0, dp(42), 1f))
            row.addView(ghost("继续") {
                VmService.resume(this@SettingsActivity)
                Toast.makeText(this@SettingsActivity, "已请求继续", Toast.LENGTH_SHORT).show()
            }, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginStart = dp(10) })
            container.addView(row)
            caption(
                "暂停 = 冻结 QEMU 进程（SIGSTOP），CPU 占用立刻归零，画面停在最后一帧；" +
                    "继续从原地恢复，不用重新引导。退出 App 或停止虚拟机后这个状态会清掉。"
            )
        }

        // ================= 性能 =================
        section("性能 · 下次启动生效")
        val gunyahResources = dev.hakios.vm.qemu.GunyahBoot.supported()
        val ramChoices = AppSettings.ramChoices(this)
        card {
            switchRow("启动前自动清理后台内存", AppSettings.autoCleanMemory(this@SettingsActivity)) {
                AppSettings.setAutoCleanMemory(this@SettingsActivity, it)
            }
            caption("默认关闭。开启后通过已授权 Root，仅请求回收普通应用的缓存后台进程；" +
                "不强制停止前台、服务或系统应用，不动 HakiOS、DSHA、桌面和输入法。" +
                "不会清除应用数据，但应用再次打开可能需要重新加载。清理后仍检查内存，不保证足够。")
            ramLabel = TextView(this@SettingsActivity).apply {
                text = AppSettings.ramLabel(AppSettings.ramMb(this@SettingsActivity), gunyahResources)
                textSize = 14f
                setTextColor(uiColor(R.color.app_text))
            }
            container.addView(ramLabel)
            container.addView(SeekBar(this@SettingsActivity).apply {
                max = ramChoices.size - 1
                progress = ramChoices.indexOf(
                    AppSettings.nearestRam(AppSettings.ramMb(this@SettingsActivity), gunyahResources)
                ).coerceAtLeast(0)
                setOnSeekBarChangeListener(simpleListener { v ->
                    val mb = ramChoices[v.coerceIn(0, ramChoices.size - 1)]
                    ramLabel.text = AppSettings.ramLabel(mb, gunyahResources)
                    AppSettings.setRamMb(this@SettingsActivity, mb)
                })
            })
            caption(if (gunyahResources) {
                "Gunyah 已恢复 5–24 GiB、1–${AppSettings.MAX_CPUS} 核选择，启动参数跟随设置；" +
                    "更多内存/多核尚未实测。内存闸门随配置提高，不足时不会启动或自动降档。" +
                    "设置资源不会修复私有 RAM 中的设备 DMA 描述符问题。"
            } else {
                "高内存档为实验配置，客机可用窗口不等于 QEMU 分配值；换内存档不重新解压镜像。"
            })

            cpuLabel = TextView(this@SettingsActivity).apply {
                text = "处理器  ${AppSettings.cpus(this@SettingsActivity)} 核"
                textSize = 14f
                setTextColor(uiColor(R.color.app_text))
                setPadding(0, dp(6), 0, 0)
            }
            container.addView(cpuLabel)
            container.addView(SeekBar(this@SettingsActivity).apply {
                max = (AppSettings.MAX_CPUS - 1).coerceAtLeast(0)
                isEnabled = AppSettings.MAX_CPUS > 1
                progress = (AppSettings.cpus(this@SettingsActivity) - 1).coerceIn(0, max)
                setOnSeekBarChangeListener(simpleListener { v ->
                    val selected = (v + 1).coerceIn(1, AppSettings.MAX_CPUS)
                    cpuLabel.text = "处理器  $selected 核"
                    AppSettings.setCpus(this@SettingsActivity, selected)
                })
            })
            caption(if (gunyahResources) "QEMU 的 -smp 与客机 cpus 参数同步，核心上限跟随宿主；多核是否能正常上线需实测。"
                else "TCG 下每个 vCPU 都是宿主一条线程，核数超过宿主实际核数只会互相抢。")

            label("翻译缓存（TB）")
            val tbGroup = RadioGroup(this@SettingsActivity).apply {
                orientation = RadioGroup.VERTICAL
                setPadding(0, dp(2), 0, dp(2))
            }
            val currentTb = AppSettings.tbMb(this@SettingsActivity)
            AppSettings.TB_CHOICES.forEach { mb ->
                tbGroup.addView(RadioButton(this@SettingsActivity).apply {
                    id = View.generateViewId()
                    text = "$mb MB"
                    textSize = 14f
                    isChecked = currentTb == mb
                    setTextColor(uiColor(R.color.app_text))
                    setPadding(0, dp(3), 0, 0)
                })
            }
            tbGroup.setOnCheckedChangeListener { group, id ->
                val index = group.indexOfChild(group.findViewById<View>(id))
                val mb = AppSettings.TB_CHOICES.getOrNull(index) ?: return@setOnCheckedChangeListener
                AppSettings.prefs(this@SettingsActivity).edit()
                    .putInt(AppSettings.KEY_TB_MB, mb).apply()
                VmState.note("翻译缓存改为 $mb MB，下次开机生效")
            }
            container.addView(tbGroup)
            caption(
                "TCG 会把 guest 指令翻译成宿主指令，同一条指令第二次执行就不用再翻译。" +
                    "缓存越大越不容易被冲掉；256 MB 是旧默认值，iOS 这种大二进制建议 512 MB，" +
                    "12 GB 以上的机器可以试 1024 MB。下次开机生效。"
            )
        }

        // ================= 关于 =================
        section("关于")
        card {
            infoRow("版本", versionName())
            infoRow("芯片", socLine())
            infoRow("系统镜像", "${ImageInfo.RAW_SIZE / 1024 / 1024} MB · 镜像内置，不可更换")
            infoRow("镜像占用", imageUsageLine())
            infoRow("本机内存", "${AppSettings.totalRamMb(this@SettingsActivity) / 1024} GB · ${hostCores()} 核")
            infoRow("加速", accelLine())
        }

        val resetBtn = Button(this@SettingsActivity).apply {
            text = "恢复默认设置"
            isAllCaps = false
            textSize = 13f
            setTextColor(uiColor(R.color.app_danger))
            background = getDrawable(R.drawable.bg_btn_ghost)
            stateListAnimator = null
            setOnClickListener {
                AlertDialog.Builder(this@SettingsActivity)
                    .setTitle("恢复默认设置？")
                    .setMessage("画面、触控、网络与性能设置会回到初始值（悬浮球位置保留）。正在运行时，画面设置立即生效，其余下次开机生效。")
                    .setPositiveButton("恢复") { _, _ ->
                        AppSettings.reset(this@SettingsActivity)
                        Toast.makeText(this@SettingsActivity, "已恢复默认设置", Toast.LENGTH_SHORT).show()
                        finish()
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
        container = column
        column.addView(resetBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(44),
        ).apply { topMargin = dp(18) })

        categoryViews.getValue(SettingsCategory.ABOUT).add(resetBtn)
        caption("所有改动立即保存。返回主界面时画面类设置立刻应用；内存、处理器与网络在下次开机时使用。")
        UiAppearance.widgets(column, this)
        applyFonts(column, this)
        showCategory()
    }

    // ------------------------------------------------------------ 画布

    private fun findPresetIndex(g: ScreenGeometry): Int {
        if (!g.hasCanvas) return 0
        val hit = AppSettings.CANVAS_PRESETS.indexOfFirst {
            it.second.first == g.canvasW && it.second.second == g.canvasH
        }
        return if (hit >= 0) hit else AppSettings.CANVAS_PRESETS.size  // 自定义
    }

    private fun canvasHintFor(w: Int, h: Int): String = when {
        w <= 0 || h <= 0 -> "当前跟随画面比例，用适配方式决定铺满还是留黑边。"
        else -> "当前画布 ${w} × ${h}（比例 ${"%.2f".format(w.toFloat() / h)}:1）。" +
            "画面按这个比例缩放居中，比画布宽/高的部分会被裁掉。"
    }

    /** 自定义画布：直接填宽高，比只能选预设灵活。 */
    private fun askCustomCanvas() {
        if (isFinishing) return
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(20), dp(14), dp(20), 0)
            gravity = Gravity.CENTER_VERTICAL
        }
        val current = AppSettings.geometry(this)
        val wInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "宽"
            setText(if (current.hasCanvas) current.canvasW.toString() else "1125")
            textSize = 14f
        }
        val hInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "高"
            setText(if (current.hasCanvas) current.canvasH.toString() else "2436")
            textSize = 14f
        }
        box.addView(wInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        box.addView(TextView(this).apply {
            text = " × "
            textSize = 14f
            gravity = Gravity.CENTER
        })
        box.addView(hInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        AlertDialog.Builder(this)
            .setTitle("自定义显示分辨率")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("应用") { _, _ ->
                val w = wInput.text.toString().trim().toIntOrNull() ?: 0
                val h = hInput.text.toString().trim().toIntOrNull() ?: 0
                if (w !in 240..7680 || h !in 240..7680) {
                    Toast.makeText(this, "宽高需在 240 ~ 7680 之间", Toast.LENGTH_SHORT).show()
                } else {
                    AppSettings.setGeometry(this, AppSettings.geometry(this).copy(canvasW = w, canvasH = h))
                    canvasHint.text = canvasHintFor(w, h)
                    canvasSpinner.setSelection(findPresetIndex(AppSettings.geometry(this)))
                }
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                canvasSpinner.setSelection(findPresetIndex(AppSettings.geometry(this)))
            }
            .show()
    }

    // ------------------------------------------------------------ 小组件

    private fun buildCategoryNavigation() {
        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = getDrawable(R.drawable.bg_inset)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        SettingsCategory.entries.forEach { category ->
            val tab = TextView(this).apply {
                text = category.label
                textSize = 14f
                gravity = Gravity.CENTER
                minimumHeight = dp(48)
                background = getDrawable(R.drawable.bg_tab)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    activeCategory = category
                    showCategory()
                    pageScroll.smoothScrollTo(0, 0)
                }
            }
            tabs.addView(tab, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            categoryButtons[category] = tab
        }
        column.addView(tabs)
    }

    private fun showCategory() {
        categoryViews.forEach { (category, views) ->
            views.forEach { it.visibility = if (category == activeCategory) View.VISIBLE else View.GONE }
        }
        categoryButtons.forEach { (category, tab) ->
            tab.isSelected = category == activeCategory
            tab.setTextColor(uiColor(if (tab.isSelected) R.color.app_accent else R.color.app_text_secondary))
            tab.typeface = if (tab.isSelected) Fonts.bold(this) else Fonts.regular(this)
        }
    }

    /** Section headers and cards are filtered by category; callbacks stay intact. */
    private fun section(text: String): TextView {
        container = column
        currentCategory = SettingsCategory.forSection(text)
        return TextView(this).apply {
            this.text = text
            textSize = 14f
            typeface = Fonts.bold(this@SettingsActivity)
            setTextColor(uiColor(R.color.app_text_secondary))
            setPadding(dp(4), dp(22), 0, dp(8))
            ViewCompat.setAccessibilityHeading(this, true)
            column.addView(this)
            categoryViews.getValue(currentCategory).add(this)
        }
    }

    /** 一张卡片：内部控件都加到卡片里，视觉上把一组设置框起来。 */
    private fun card(block: LinearLayout.() -> Unit) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(18), dp(12), dp(18), dp(16))
        }
        column.addView(box, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(6) })
        categoryViews.getValue(currentCategory).add(box)
        container = box
        box.block()
        container = column
    }

    private fun label(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 14f
        setTextColor(uiColor(R.color.app_text))
        setPadding(0, dp(12), 0, dp(3))
        container.addView(this)
    }

    private fun caption(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(uiColor(R.color.app_text_secondary))
        setLineSpacing(dp(3).toFloat(), 1f)
        setPadding(0, dp(8), 0, dp(10))
        container.addView(this)
        if (container === column) categoryViews.getValue(currentCategory).add(this)
    }

    private fun row(title: String, child: View): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(TextView(this@SettingsActivity).apply {
            text = title
            textSize = 12f
            setTextColor(uiColor(R.color.app_text_secondary))
        }, LinearLayout.LayoutParams(dp(40), ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(child, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }

    private fun infoRow(name: String, value: String) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(9), 0, dp(9))
        }
        row.addView(TextView(this).apply {
            text = name
            textSize = 13f
            setTextColor(uiColor(R.color.app_text_secondary))
            alpha = 0.7f
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(TextView(this).apply {
            text = value
            textSize = 13f
            setTextColor(uiColor(R.color.app_text))
            gravity = Gravity.END
        })
        container.addView(row)
    }

    private fun switchRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
        container.addView(SwitchCompat(this).apply {
            text = title
            textSize = 15f
            isChecked = checked
            minHeight = dp(56)
            setTextColor(uiColor(R.color.app_text))
            setPadding(0, dp(8), 0, dp(8))
            switchPadding = dp(14)
            switchMinWidth = dp(50)
            showText = false
            splitTrack = false
            thumbDrawable = getDrawable(R.drawable.switch_thumb)
            trackDrawable = getDrawable(R.drawable.switch_track)
            thumbTintList = null
            trackTintList = null
            setOnCheckedChangeListener { _, on -> onChange(on) }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun simpleListener(onChange: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) = onChange(value)
        override fun onStartTrackingTouch(bar: SeekBar?) = Unit
        override fun onStopTrackingTouch(bar: SeekBar?) = Unit
    }

    private fun offsetText(x: Int, y: Int): String = "水平 $x% · 垂直 $y%"

    /** 芯片一行：`SM8750 · 骁龙 8 Elite · 支持 Gunyah`。 */
    private fun socLine(): String {
        val soc = SocCapabilities.detect() ?: return "未知"
        val hv = when {
            soc.gunyah -> " · 支持 Gunyah"
            soc.geniezone -> " · 支持 GenieZone"
            else -> ""
        }
        return "${soc.id} · ${soc.name}$hv"
    }

    /** 加速一行：和主界面同一套判断，避免两处说法不一致。 */
    private fun accelLine(): String = AccelProbe.probe().label

    /** 镜像真实占用 / 可用空间。ram.img 是稀疏文件，占的往往比标称小。 */
    private fun imageUsageLine(): String = try {
        val f = File(filesDir, "ram.img")
        val used = if (f.exists()) f.length() else 0L
        val stat = StatFs(filesDir.absolutePath)
        val free = stat.availableBytes
        "%.1f GB / 剩余 %.1f GB".format(used / 1e9, free / 1e9)
    } catch (e: Exception) {
        "未知"
    }

    private fun hostCores(): Int = Runtime.getRuntime().availableProcessors()

    private fun versionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "未知"
    } catch (e: Exception) {
        "未知"
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
