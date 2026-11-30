package com.github.zyl6932.vcutlower.root

/**
 * 与 vcut_lower 内核模块打交道的全部路径与操作。
 *
 * 模块本身不为 App 做任何改动：状态读 /sys/module 参数和 boot.log，设置写回
 * /data/adb/vcut_lower/config.sh（开机由 service.sh 读取）。
 *
 * ★开关与实际功能必须一致（2026-10-21）：界面显示的是【正在运行的实际状态】（模块参数、电量计），
 *   不是 config.sh。每项改动要么当场生效，要么当场重新加载/重启，取消就什么都不写。
 */
object Vcut {
    const val MOD_DIR = "/data/adb/modules/vcut_lower"
    const val DATA = "/data/adb/vcut_lower"
    const val CFG = "$DATA/config.sh"
    const val PARAMS = "/sys/module/vcut_lower/parameters"
    const val BAT = "/sys/class/power_supply/battery"
    const val FGM = "/sys/devices/virtual/xm_power/fg_master"
    const val SFG = "/sys/devices/platform/soc/soc:strategy-fg"
    const val CHGIF = "/sys/devices/platform/soc/soc:mca_charge_interface"
    /** xaga 没有 xm_power/fg_master：循环数/满充容量改从 bq28z610 的 bms 节点读 */
    const val BMS = "/sys/class/power_supply/bms"
    /** 充电电压上限滑块，与内核模块 fv_max_mv 一致 */
    const val FV_MIN = 4445
    const val FV_MAX = 4580
    const val FV_STEP = 5
    const val FV_DEFAULT = 4475
    /** service.sh 运行期间持有的锁（见 service.sh「同一时间只跑一个加载流程」） */
    const val LOCK = "/dev/vcut_lower.lock"
    /** 充电增强守护进程（vcut_turbo.sh）每轮写的实时状态 */
    const val TURBO_STATE = "/dev/vcut_turbo.state"
    /** 本次充电的采样与事件（守护进程每 5 s 一行，插入充电器时清空） */
    const val TURBO_LOG = "/dev/vcut_turbo.log"
    /** 守护进程看到它就重新读配置（改阶梯/护栏用，不必重启守护进程） */
    const val TURBO_RELOAD = "/dev/vcut_turbo.reload"
    /** 设备树里的原厂充电阶梯表 */
    const val QC = "/proc/device-tree/soc/mca_strategy_quick_charge"
    /** 与 vcut_turbo.sh 的固定护栏一致 */
    const val VBAT_CEIL = 4495
    const val MA_CEIL = 18000
    const val MIN_BTEMP_C = 23

    /** 模块内部硬下限（VCUT_FLOOR），滑块不允许低于它 */
    const val FLOOR = 2500
    const val CEIL = 3400

    enum class Health { NO_ROOT, NOT_INSTALLED, DISABLED, RELOADING, NOT_LOADED, WAITING, INVALID, PROBE, RUNNING }

    data class Status(
        val root: Boolean = false,
        val installed: Boolean = false,
        val disabled: Boolean = false,
        val loaded: Boolean = false,
        val p: Map<String, String> = emptyMap(),   // 模块参数
        val bat: Map<String, String> = emptyMap(),  // battery sysfs
        val fg: Map<String, String> = emptyMap(),   // fg_master：cyclecount / qmax_cyclecount / charger_full
        val reloading: Boolean = false,             // service.sh 正在跑（重新加载中）
        val turbo: Map<String, String> = emptyMap(),  // vcut_turbo.state：run A B online ibat btemp ctherm conn why
        val turboAlive: Boolean = false,              // 守护进程确实在跑（状态文件可能是被 kill -9 前留下的）
        val cfg: Map<String, String> = emptyMap(),  // config.sh
        val modeFile: String? = null,               // mode.sh 里的 MODE
        val version: String = "",
        val kernel: String = "",
        val lastLog: List<String> = emptyList(),
        val unlock: List<Unlock.Rec> = emptyList(),  // unlock.log + unlock.cur：跨越原厂电压闸的实测记录
        val fvTargetMv: Int? = null,                // xaga：正在生效的充电电压上限（0 = 原厂）
    ) {
        fun pi(k: String) = p[k]?.trim()?.toIntOrNull()
        fun bi(k: String) = bat[k]?.trim()?.toIntOrNull()
        fun fi(k: String) = fg[k]?.trim()?.toIntOrNull()

        /** 与 service.sh 同一套判定：config.sh 的 MODE 优先，其次 mode.sh，默认 full */
        val mode: String get() = cfg["MODE"] ?: modeFile ?: "full"

        val health: Health
            get() = when {
                !root -> Health.NO_ROOT
                !installed -> Health.NOT_INSTALLED
                disabled -> Health.DISABLED
                reloading -> Health.RELOADING
                !loaded -> Health.NOT_LOADED
                pi("armed") != 1 && (pi("t_hits") ?: 0) == 0 -> Health.WAITING
                pi("armed") != 1 -> Health.INVALID
                pi("enable") == 0 -> Health.PROBE
                else -> Health.RUNNING
            }

        /** 显示电量：模块接管时用它算出的值，否则系统值 */
        val displaySoc: Int? get() = pi("t_disp")?.takeIf { it in 0..100 } ?: bi("capacity")
        val meanMv: Int? get() = pi("t_mean_volt")?.takeIf { it > 0 } ?: bi("voltage_now")?.div(1000)
        /** mA，正 = 放电（本机 current_now 与模块同号） */
        val currentMa: Int? get() = (pi("t_current") ?: bi("current_now"))?.div(1000)
        val tempC: Float? get() = (pi("t_temp")?.takeIf { it > -400 } ?: bi("temp"))?.div(10f)
    }

    private val STATUS_SCRIPT = """
        echo "root=1"
        [ -d $MOD_DIR ] && echo "installed=1"
        [ -f $MOD_DIR/disable ] && echo "disabled=1"
        [ -d $PARAMS ] && echo "loaded=1"
        grep -H '' $PARAMS/* $BAT/capacity $BAT/voltage_now $BAT/current_now $BAT/temp $BAT/status \
          $BMS/cycle_count $BMS/charge_full $BMS/charge_counter /proc/sys/kernel/osrelease 2>/dev/null
        grep '^version=' $MOD_DIR/module.prop 2>/dev/null
        sed -n 's/^MODE=\([a-z]*\).*/mode=\1/p' $DATA/mode.sh 2>/dev/null
        sed -n 's/^\([A-Z_]*\)=\([^ #]*\).*/cfg.\1=\2/p' $CFG 2>/dev/null
        [ -d $LOCK ] && echo "reloading=1"
        [ -f $TURBO_STATE ] && sed 's/^/tc=/' $TURBO_STATE
        find $TURBO_STATE -mmin -1 2>/dev/null | grep -q . && echo "tc_alive=1"
        tail -4 $DATA/boot.log 2>/dev/null | sed 's/^/log=/'
        cat $DATA/unlock.log $DATA/unlock.cur 2>/dev/null | sed 's/^/ul=/'
    """.trimIndent()

    /**
     * 最近一次读到的状态。各页面都在同一进程里，新开的二级页面先拿它画、后台再刷新——
     * 原来每个 Activity 从空状态开始，要等第一次读完（约 0.3 秒）才有内容。
     */
    @Volatile
    var last: Status? = null
        private set

    suspend fun status(): Status = statusNow().also { last = it }

    /**
     * 主动申请一次 root 授权：Magisk 会弹超级用户对话框（KernelSU 不弹），
     * 所以这里用长超时，并在拿到结果后立刻刷新一次状态。
     */
    suspend fun authorize(): Boolean {
        val ok = RootShell.authorize()
        last = statusNow()
        return ok
    }

    private suspend fun statusNow(): Status {
        val t0 = System.currentTimeMillis()
        // 短超时：Magisk 在等授权时 su 会一直阻塞，超时才能让界面出结论而不是永远转圈
        val r = RootShell.run(STATUS_SCRIPT, RootShell.TIMEOUT_STATUS)
        val ms = System.currentTimeMillis() - t0
        if (ms >= 1500) android.util.Log.w("VcutRoot", "status slow: " + ms + "ms")
        if (r == null) return Status(root = false)
        val p = HashMap<String, String>()
        val bat = HashMap<String, String>()
        val fg = HashMap<String, String>()
        val cfg = HashMap<String, String>()
        val log = ArrayList<String>()
        val unlock = ArrayList<Unlock.Rec>()
        var s = Status(root = true)
        for (line in r.out.lines()) {
            // sysfs 一次 grep -H 读完（「路径:值」）。原来每个文件 fork 一次 cat，58 个模块参数要 1.2 秒，
            // 每次刷新 1.5~1.7 秒，开关要等它才显示（2026-10-21 实测）；grep 一次 66 毫秒
            if (line.startsWith("/")) {
                val path = line.substringBefore(':')
                val v = line.substringAfter(':', "")
                val name = path.substringAfterLast('/')
                when {
                    path.startsWith("$PARAMS/") -> p[name] = v
                    path.startsWith("$BAT/") -> bat[name] = v
                    path.startsWith("$BMS/") -> fg[name] = v
                    name == "osrelease" -> s = s.copy(kernel = v)
                }
                continue
            }
            val k = line.substringBefore('=', "")
            val v = line.substringAfter('=', "")
            when {
                k == "installed" -> s = s.copy(installed = true)
                k == "disabled" -> s = s.copy(disabled = true)
                k == "loaded" -> s = s.copy(loaded = true)
                k == "reloading" -> s = s.copy(reloading = true)
                k == "tc" -> s = s.copy(turbo = parseTurbo(v))
                k == "tc_alive" -> s = s.copy(turboAlive = true)
                k.startsWith("cfg.") -> cfg[k.removePrefix("cfg.")] = v
                k == "mode" -> s = s.copy(modeFile = v)
                k == "version" -> s = s.copy(version = v)
                k == "log" -> log += v
                k == "ul" -> Unlock.parse(v)?.let { unlock += it }
            }
        }
        return s.copy(p = p, bat = bat, fg = fg, cfg = cfg, lastLog = log, unlock = unlock,
            fvTargetMv = p["fv_target_mv"]?.trim()?.toIntOrNull())
    }

    // ---------------- 设置：实际状态 ----------------

    /**
     * 界面显示用的【实际状态】。模块在跑时全部取自运行中的模块与电量计；模块没加载、正在
     * 重新加载或没通过校验时只能退回 config.sh，此时开关整体不可操作（[editable] = false）。
     */
    data class Actual(
        val editable: Boolean,
        val full: Boolean,              // 正常模式（模块 enable=1）
        val delay: Int,                 // 当前生效的电压闸
        val socCtl: Boolean,
        val fakeCycle: Boolean,         // 伪装循环【正在生效】：参数开 且 循环偏移已坐实
        val fakeCyclePaused: Boolean,   // 参数开了但偏移没坐实，模块不写——如实显示为暂停
        val fakeFg: Boolean,            // xaga：充电电压上限开关正在生效
        val fvTargetMv: Int,            // 滑块当前值（开关关时给默认，仅供显示）
    )

    fun actualOf(s: Status): Actual {
        fun cfg(k: String, d: Int) = s.cfg[k]?.toIntOrNull() ?: d
        val running = s.loaded && !s.reloading && s.pi("armed") == 1
        val fakeParam = (s.pi("fake_cycle") ?: -1) >= 0
        // xaga：fv_target_mv > 0 即「抬高充电电压上限」正在生效；模块未加载时回退 config.sh
        val fv = (if (s.loaded) s.pi("fv_target_mv") else null)
            ?: cfg("FV_TARGET_MV", FV_DEFAULT)
        return Actual(
            editable = s.root && running,
            full = if (s.loaded) s.pi("enable") == 1 else s.mode == "full",
            delay = (if (s.loaded) s.pi("vcut_delay") else null) ?: cfg("VCUT_DELAY", 2620),
            socCtl = if (s.loaded) s.pi("soc_ctl") == 1 else cfg("SOC_CTL", 1) == 1,
            fakeCycle = s.loaded && fakeParam && s.pi("t_cyc_ok") == 1,
            fakeCyclePaused = s.loaded && fakeParam && s.pi("t_cyc_ok") != 1,
            fakeFg = fv > 0,
            fvTargetMv = if (fv > 0) fv.coerceIn(FV_MIN, FV_MAX) else FV_DEFAULT,
        )
    }

    // ---------------- 充电增强 ----------------

    /** 状态行形如 "run=on A=1 B=0 online=1 ... why=电芯 470 超限"；why 在最后、可含空格 */
    private fun parseTurbo(line: String): Map<String, String> {
        val m = HashMap<String, String>()
        val head = line.substringBefore(" why=", line)
        head.split(' ').forEach { kv ->
            val i = kv.indexOf('=')
            if (i > 0) m[kv.substring(0, i)] = kv.substring(i + 1)
        }
        if (" why=" in line) m["why"] = line.substringAfter(" why=").trim()
        else if (line.startsWith("why=")) m["why"] = line.removePrefix("why=").trim()
        return m
    }

    /**
     * 充电增强的【实际状态】。开关亮 = 配置开 且 守护进程真在跑；本机没有对应节点时整体不可用。
     * 「正在生效」与「开关打开」是两回事：开关开着、但没在充电或护栏超限时，守护进程会撤回，
     * 这由 [activeA]/[activeB] 和 [why] 如实反映。
     */
    data class Turbo(
        val supported: Boolean,
        val thermalRemove: Boolean,   // A 开关
        val force: Boolean,           // B 开关
        val activeA: Boolean,         // A 此刻正在生效
        val activeB: Boolean,         // B 此刻正在生效
        val charging: Boolean,
        val why: String,              // 没生效的原因（未充电 / 温度超限 / 低温 / 电量达上限）
        val step: Int,                // 充电阶梯当前档（1 起；0 = 未在充电）
        val stepMa: Int,              // B 正在强制的电流 mA（0 = 没在强制）
    )

    fun turboOf(s: Status): Turbo {
        val t = s.turbo
        val alive = s.turboAlive && t["run"] == "on"
        return Turbo(
            supported = t["run"] != "unsupported",
            thermalRemove = alive && s.cfg["ENABLE_THERMAL_REMOVE"] == "1",
            force = alive && s.cfg["ENABLE_FORCE"] == "1",
            activeA = alive && t["A"] == "1",
            activeB = alive && t["B"] == "1",
            charging = t["online"] == "1",
            why = t["why"].orEmpty(),
            step = if (alive) t["step"]?.toIntOrNull() ?: 0 else 0,
            stepMa = if (alive) t["ma"]?.toIntOrNull() ?: 0 else 0,
        )
    }

    /**
     * 充电阶梯：[nodes] 拐点电压(mV)，[ma] 各档电流(mA，比拐点多一个)，[cut] 截止 = 带载电压上限 MAX_VBAT。
     * 与守护进程同一套解析：没配阶梯时只有一档 FORCE_MA。
     */
    data class Ladder(val nodes: List<Int>, val ma: List<Int>, val cut: Int) {
        /** 第 i 档的电压范围（下界对第 1 档无意义，用 null） */
        fun lower(i: Int): Int? = nodes.getOrNull(i - 1)
        fun upper(i: Int): Int = nodes.getOrNull(i) ?: cut
    }

    private fun csv(v: String?) = v.orEmpty().split(',').mapNotNull { it.trim().toIntOrNull() }

    fun ladderOf(s: Status): Ladder {
        val force = (s.cfg["FORCE_MA"]?.toIntOrNull() ?: MA_CEIL).coerceAtMost(MA_CEIL)
        val cut = (s.cfg["MAX_VBAT"]?.toIntOrNull() ?: 4460).coerceAtMost(VBAT_CEIL)
        val nodes = csv(s.cfg["LADDER_V"]).filter { it < cut }
        val raw = csv(s.cfg["LADDER_MA"]).ifEmpty { listOf(force) }
        val ma = List(nodes.size + 1) { (raw.getOrNull(it) ?: raw.last()).coerceAtMost(MA_CEIL) }
        return Ladder(nodes, ma, cut)
    }

    /** 改阶梯 / 护栏：写配置后让守护进程重新读（≤5 秒内生效，不打断当前强制） */
    suspend fun setTurboValues(values: Map<String, String>): Boolean =
        setConfig(values) && RootShell.run("touch $TURBO_RELOAD")?.ok == true

    suspend fun setLadder(l: Ladder): Boolean = setTurboValues(
        mapOf(
            "LADDER_V" to l.nodes.joinToString(","),
            "LADDER_MA" to l.ma.joinToString(","),
            "MAX_VBAT" to "${l.cut}",
        )
    )

    /** 本机原厂 FFC 表（25℃ 那一档）：表名 + 三元组「拐点电压 拐点前电流 拐点后电流」 */
    data class Stock(val name: String, val table: List<IntArray>)

    /** 原厂表缓存：设备树开机后不变，进程里读一次就够（[stockLoaded] 区分「还没读」和「本机没有」）*/
    @Volatile
    var stockCache: Stock? = null
        private set
    @Volatile
    var stockLoaded = false
        private set

    suspend fun stockCached(): Stock? =
        if (stockLoaded) stockCache else stockBase().also { stockCache = it; stockLoaded = true }

    /**
     * 照原厂驱动的索引找表（与 customize.sh 的 pick_ffc 同一规则）。各机型表名不一样：
     * ffc_para_25_35（17 系列）/ ffc_para_25_35_atl（17 Ultra）/ ffc_para_atl_23_35（K90 Pro Max）……
     *   batt_para = 三元组「编号 电芯厂商 总表名」，按 fg_master/cell_vendor 选总表（没有匹配取第一家）；
     *   总表每 9 个一行「温度下限 温度上限 - - 最大电流 普通表 FFC表 - stage表」，取覆盖 25℃ 那行的 FFC 表；
     *   小米 15（dada）一行 11 个，FFC 表同样在倒数第 3 列（行宽按「下一行温度下限 = 本行上限」认）。
     * 查不到再退回按名字找。
     */
    suspend fun stockBase(): Stock? {
        val r = RootShell.run(
            "echo \"CV=${'$'}(cat $FGM/cell_vendor 2>/dev/null)\"; " +
                "for f in $QC/batt_para* $QC/temp_para* $QC/ffc_para_* $QC/ffc_volt_para*; do [ -f \"${'$'}f\" ] && " +
                "echo \"${'$'}{f##*/}=${'$'}(tr '\\0' ' ' < ${'$'}f)\"; done"
        ) ?: return null
        val props = r.out.lines().associate { it.substringBefore('=') to it.substringAfter('=', "").trim() }
        val cv = props["CV"].orEmpty()
        fun words(k: String) = props[k]?.split(' ')?.filter { it.isNotEmpty() }.orEmpty()

        val idx = words("batt_para").chunked(3).filter { it.size == 3 }
        val total = (idx.firstOrNull { it[1] == cv } ?: idx.firstOrNull())?.get(2)
        val picked = total?.let { t ->
            val w = words(t)
            val wd = if (w.getOrNull(9) != w.getOrNull(1) && w.getOrNull(11) == w.getOrNull(1)) 11 else 9
            w.chunked(wd).firstOrNull { row ->
                row.size == wd && (row[0].toIntOrNull() ?: 99) <= 25 && (row[1].toIntOrNull() ?: 0) > 25 && row[wd - 3] != "null"
            }?.get(wd - 3)
        }
        val name = listOfNotNull(picked, "ffc_para_25_35", "ffc_para_25_35_$cv").firstOrNull { it in props }
            ?: return null
        val n = words(name).mapNotNull { it.toIntOrNull() }
        if (n.size < 3) return null
        return Stock(name, n.chunked(3).filter { it.size == 3 }.map { it.toIntArray() })
    }

    /** 原厂表在电压 v 处给的电流 */
    fun stockAt(table: List<IntArray>, v: Int): Int {
        var ma = table.firstOrNull()?.get(1) ?: 0
        for (r in table) if (v >= r[0]) ma = r[2]
        return ma
    }

    /**
     * 一次采样：t = 真实时间（epoch 秒），ua 为负是充电（与 current_now 同号），温度 btemp 0.1℃、ctherm/conn m℃，
     * step = 档位（1 起），ma = 提升电流强制的上限（0 = 没在强制）。
     */
    data class Sample(
        val t: Int, val mv: Int, val ua: Int, val soc: Int, val btemp: Int,
        val ctherm: Int, val conn: Int, val step: Int, val ma: Int,
    )
    data class Event(val t: Int, val text: String)

    /** 一次充电的记录（守护进程写在 [SESS]，文件名 = 开始时间） */
    data class Session(
        val id: Long, val start: Long, val end: Long,
        val soc0: Int, val soc1: Int, val peakW: Float, val live: Boolean,
    )

    /** 充电记录目录：每次充电一个文件，守护进程只留最近 30 次 */
    const val SESS = "$DATA/sessions"

    private fun parseLog(text: String): Pair<List<Sample>, List<Event>> {
        val samples = ArrayList<Sample>()
        val events = ArrayList<Event>()
        for (line in text.lines()) {
            val f = line.split(' ')
            when (f.firstOrNull()) {
                "D" -> {
                    val n = f.drop(1).map { it.toIntOrNull() }
                    if (n.any { it == null }) continue
                    when (n.size) {
                        // 时间 电压 电流 电量 电芯温度 充电电路温度 接口温度 档位 强制mA
                        9 -> samples += Sample(n[0]!!, n[1]!!, n[2]!!, n[3]!!, n[4]!!, n[5]!!, n[6]!!, n[7]!!, n[8]!!)
                        // v1.9 早期（没有两路温度）
                        7 -> samples += Sample(n[0]!!, n[1]!!, n[2]!!, n[3]!!, n[4]!!, 0, 0, n[5]!!, n[6]!!)
                    }
                }
                "E" -> f.getOrNull(1)?.toIntOrNull()?.let { events += Event(it, f.drop(2).joinToString(" ")) }
            }
        }
        return samples to events
    }

    /** 某一次充电的记录：正在充的读内存盘里的（比 /data 里的新，最多差 1 分钟） */
    suspend fun sessionLog(id: Long, live: Boolean): Pair<List<Sample>, List<Event>> {
        val path = if (live) TURBO_LOG else "$SESS/$id.log"
        val r = RootShell.run("cat $path 2>/dev/null") ?: return emptyList<Sample>() to emptyList()
        return parseLog(r.out)
    }

    /**
     * 充电记录列表，新的在前。每个文件用 awk 一次算出摘要（起止时间、起止电量、峰值功率）；正在充的那次
     * （状态文件 online=1 时的 sid）用内存盘里的数据，它在 /data 里的文件要满 1 分钟才出现。
     */
    suspend fun sessions(): List<Session> {
        val awk = "awk -v id=\"%s\" '${'$'}1==\"D\"{if(!n){a=${'$'}2;s0=${'$'}5} b=${'$'}2;s1=${'$'}5;" +
            "p=${'$'}3*(0-${'$'}4)/1000000000;if(p>pk)pk=p;n++} END{if(n)print \"S\",id,a,b,s0,s1,pk+0}'"
        val r = RootShell.run(
            "for f in $SESS/*.log; do [ -f \"${'$'}f\" ] && ${awk.format("\${f##*/}")} \"${'$'}f\"; done; " +
                "[ -f $TURBO_LOG ] && ${awk.format("live")} $TURBO_LOG; " +
                "sed -n 's/.*sid=\\([0-9]*\\).*online=\\([01]\\).*/L \\1 \\2/p' $TURBO_STATE 2>/dev/null"
        ) ?: return emptyList()
        var liveId = 0L
        var liveRow: List<String>? = null
        val rows = ArrayList<List<String>>()
        for (line in r.out.lines()) {
            val f = line.trim().split(' ')
            when (f.firstOrNull()) {
                "S" -> if (f.size >= 7) { if (f[1] == "live") liveRow = f else rows += f }
                "L" -> if (f.getOrNull(2) == "1") liveId = f.getOrNull(1)?.toLongOrNull() ?: 0L
            }
        }
        fun of(f: List<String>, id: Long, live: Boolean): Session? {
            return Session(
                id = id,
                start = f[2].toLongOrNull() ?: return null,
                end = f[3].toLongOrNull() ?: return null,
                soc0 = f[4].toIntOrNull() ?: return null,
                soc1 = f[5].toIntOrNull() ?: return null,
                peakW = f[6].toFloatOrNull() ?: 0f,
                live = live,
            )
        }
        val list = rows.mapNotNull { f ->
            val id = f[1].removeSuffix(".log").toLongOrNull() ?: return@mapNotNull null
            if (id == liveId) null else of(f, id, false)
        }.toMutableList()
        if (liveId != 0L) liveRow?.let { of(it, liveId, true) }?.let { list += it }
        return list.sortedByDescending { it.id }
    }

    /** 清空充电记录；正在充的那次留着（守护进程还在往里写） */
    suspend fun clearSessions(keep: Long?): Boolean =
        RootShell.run(
            "for f in $SESS/*.log; do [ -f \"${'$'}f\" ] || continue; " +
                "[ \"${'$'}{f##*/}\" = \"${keep ?: 0}.log\" ] || rm -f \"${'$'}f\"; done"
        )?.ok == true

    /** 历史充电采样（守护进程每次拔出充电器时追加，每行「电量 电压mV 电流µA」） */
    const val CHARGE_HIST = "$DATA/charge_hist.log"

    /**
     * 带载电压 ↔ 电量的换算表，只用来按电量比例画阶梯图的横轴；守护进程换档仍按电压。
     * [knots] = (电量%, 电压mV)，按电量升序，电压已做成不降。实测充电时电压会停在原厂拐点
     * 附近（4015 / 4105 各停十几个百分点），所以同一个电压可能对应一段电量：电压 → 电量取那段的起点
     * （即电压刚到这个值的时刻，也就是守护进程换档的时刻）。
     */
    class VSoc(val knots: List<Pair<Float, Float>>, val samples: Int) {
        private val lowMv = 3400f

        fun socOf(mv: Float): Float {
            val i = knots.indexOfFirst { it.second >= mv }
            return when {
                i == 0 -> {
                    val (s0, v0) = knots[0]
                    if (mv >= v0) s0 else (s0 * (mv - lowMv) / (v0 - lowMv)).coerceAtLeast(0f)
                }
                i < 0 -> {
                    val (s1, v1) = knots.last()
                    (s1 + (mv - v1) / (VBAT_CEIL + 60 - v1).coerceAtLeast(1f) * (100 - s1)).coerceAtMost(100f)
                }
                else -> {
                    val (sa, va) = knots[i - 1]
                    val (sb, vb) = knots[i]
                    sa + (mv - va) / (vb - va) * (sb - sa)
                }
            }
        }

        fun mvOf(soc: Float): Float {
            val (s0, v0) = knots.first()
            val (s1, v1) = knots.last()
            if (soc <= s0) return lowMv + (v0 - lowMv) * (soc / s0.coerceAtLeast(0.1f))
            if (soc >= s1) return v1 + (soc - s1) / (100 - s1).coerceAtLeast(0.1f) * (VBAT_CEIL + 60 - v1)
            val i = knots.indexOfFirst { it.first >= soc }
            val (sa, va) = knots[i - 1]
            val (sb, vb) = knots[i]
            return va + (soc - sa) / (sb - sa) * (vb - va)
        }
    }

    /**
     * 从本机充电记录建换算表：历史文件 + 本次充电 + 旧 TurboCharge 日志（其「ibat= vbat= soc=」行）。
     * 只取充电中的点，按 5% 分组取电压 80 分位；凑不够 5 组、或跨度不到 40% 就返回 null（图退回按电压画）。
     */
    /** 换算表缓存（[vsocLoaded] 区分「还没读」和「读了但记录不够」）。充电增强页打开时预读，进阶梯页直接用 */
    @Volatile
    var vsocCache: VSoc? = null
        private set
    @Volatile
    var vsocLoaded = false
        private set

    suspend fun vsocRefresh(): VSoc? = vsoc().also { vsocCache = it; vsocLoaded = true }

    suspend fun vsoc(): VSoc? {
        val r = RootShell.run(
            "cat $CHARGE_HIST 2>/dev/null; " +
                "awk '${'$'}1==\"D\"{print ${'$'}5, ${'$'}3, ${'$'}4}' $TURBO_LOG $SESS/*.log 2>/dev/null; " +
                "grep -h -o 'ibat=-[0-9]* vbat=[0-9]* soc=[0-9]*' $DATA/turbo.log /data/adb/turbo_charge/turbo.log 2>/dev/null"
        ) ?: return null
        val pts = ArrayList<Pair<Int, Int>>()   // (电量, 电压)
        val legacy = Regex("""ibat=(-\d+) vbat=(\d+) soc=(\d+)""")
        for (line in r.out.lines()) {
            val m = legacy.find(line)
            if (m != null) {
                pts += m.groupValues[3].toInt() to m.groupValues[2].toInt()
                continue
            }
            val f = line.trim().split(' ').mapNotNull { it.toIntOrNull() }
            if (f.size == 3 && f[2] < 0) pts += f[0] to f[1]
        }
        val buckets = pts.filter { it.first in 0..100 && it.second in 3000..4700 }
            .groupBy { minOf(it.first / 5, 19) }
            .filterValues { it.size >= 3 }
            .toSortedMap()
        if (buckets.size < 5 || (buckets.lastKey() - buckets.firstKey()) * 5 < 40) return null
        var top = 0f
        val knots = buckets.map { (b, list) ->
            // 取 80 分位而不是中位数：要的是「电压刚到这个值」的电量，拐点附近电压在 ±3 mV 抖，
            // 中位数会把 4015 推到 25%，而守护进程实际在 ~12% 就换档了（2026-10-21 用 887 个实测点核对）
            val mv = list.map { it.second }.sorted()[list.size * 4 / 5].toFloat()
            top = maxOf(top, mv)
            (b * 5 + 2.5f) to top
        }
        return VSoc(knots, pts.size)
    }

    /**
     * 打开 / 关闭充电增强的一项：写配置后立即重启守护进程，按新配置重新判定——即时生效，
     * 开关与实际一致。旧进程收到 TERM 会先撤回 A/B（trap all_off）；两项都关时新进程写完状态就退出。
     */
    suspend fun setTurbo(key: String, on: Boolean): Boolean =
        setConfig(mapOf(key to if (on) "1" else "0")) && restartTurbo()

    /**
     * 重启守护进程：停旧、起新。
     *
     * 绝不能把 pkill 和 nohup ... vcut_turbo.sh 写进同一条 su -c：
     * su -c 启动的 sh 自身命令行里就含 "vcut_turbo.sh"，pkill -f 会匹配到它自己，
     * 先把自己 SIGTERM 掉（退出码 143），后面的 nohup 永远执行不到。表现就是开关亮一下、
     * 3 秒后读回 run=off 回弹，并弹「操作失败，请检查 root 权限」，turbo.log 只剩
     * 一句「收到退出信号，已全部撤回」。所以停和起必须分成两条命令，停的那条用 [v]
     * 正则避开自匹配。
     */
    suspend fun restartTurbo(): Boolean {
        RootShell.run("pkill -f '[v]cut_turbo.sh'; true")
        return RootShell.runDetached(
            MOD_SH + "${'$'}RUN $MOD_DIR/vcut_turbo.sh >/dev/null 2>&1 &"
        ) != null
    }

    // ---------------- 设置：写入 ----------------

    /**
     * 只改 config.sh 里给定的几项（逐行替换，保留行尾注释；没有的追加在末尾）。
     * 不再整份写回：整份写会把别处刚改的值用旧值覆盖（曾把 MODE 写回 probe）。
     */
    suspend fun setConfig(values: Map<String, String>): Boolean {
        val old = RootShell.run("cat $CFG 2>/dev/null")?.out ?: return false
        val seen = HashSet<String>()
        val lines = old.lines().map { line ->
            val m = Regex("""^([A-Z_]+)=(\S*)(.*)$""").find(line)
            val key = m?.groupValues?.get(1)
            if (key != null && key in values && key !in seen) {
                seen += key
                "$key=${values[key]}${m.groupValues[3]}"
            } else line
        }.toMutableList()
        val missing = values.keys - seen
        if (missing.isNotEmpty()) {
            if (old.lines().none { it.startsWith("# ---- 由 VCut Lower App 写入") }) {
                lines += ""
                lines += "# ---- 由 VCut Lower App 写入 ----"
            }
            missing.forEach { lines += "$it=${values[it]}" }
        }
        return RootShell.writeFile(CFG, lines.joinToString("\n").trimEnd() + "\n")
    }

    /**
     * 关机电压：即时生效。fw 跟闸走、判空阈值比闸低 100 mV、守住硬下限；
     * 3000mV 硬闸跟着闸走——闸 < 3000 必须摘（否则硬闸先关机），≥ 3000 时它轮不到触发。
     * 模块每次命中时 kill_vpack_gate=1 就把闸位清 0；改回 0 时闸位要到重新加载才恢复，但那时
     * 电压闸已 ≥ 3000、先于硬闸触发，不影响实际关机点。
     */
    suspend fun setVoltage(d: Int): Boolean {
        val delay = d.coerceIn(FLOOR, CEIL)
        val sw = (delay - 100).coerceAtLeast(FLOOR)
        val gate = if (delay < 3000) 1 else 0
        // 框架侧护栏（PowerSaveService）是 system_app，SELinux 不让它读 sysfs / /data/adb。
        // 阈值改由 Settings.Global 传递：root 写、system_app 读，下一次广播即生效。
        RootShell.run(
            "settings put global vcut_delay_mv $delay >/dev/null 2>&1; " +
                "settings put global vcut_guard_enabled 1 >/dev/null 2>&1; true"
        )
        val live = RootShell.run(
            "echo $delay > $PARAMS/vcut_fw && echo $delay > $PARAMS/vcut_delay && " +
                "echo $sw > $PARAMS/vcut_sw && echo $gate > $PARAMS/kill_vpack_gate"
        )?.ok == true
        return live && setConfig(
            mapOf("VCUT_FW" to "$delay", "VCUT_DELAY" to "$delay", "VCUT_SW" to "$sw", "KILL_VPACK_GATE" to "$gate")
        )
    }

    /**
     * 临时取消本次 30 秒关机倒计时。
     *
     * 只取消「当前这一轮」：
     *  - 内核写 shut_skip=1，vcut_lower 的 shut_tick 立刻终止本轮——已经在跑的
     *    倒计时补发一次 POWER_SUPPLY_SHUTDOWN_DELAY=0 撤掉，本轮不再发 1；
     *  - 框架侧护栏（system_app，读不到 sysfs）从 Settings.Global 拿同一份闩锁，
     *    把原厂 3310mV 那次边沿也一并吞掉，否则倒计时还是会起来。
     * 闩锁是一次性的：电压回到闸以上或插上充电器时内核自动清空，hook 消费后
     * 也把 Settings.Global 写回 0。之后是否关机完全交回系统自己的判定——
     * 这里不动 BatteryService 的 shutdown,battery 硬关机路径。
     */
    suspend fun cancelShutdownNow(): Boolean {
        val live = RootShell.run("echo 1 > $PARAMS/shut_skip")?.ok == true
        // 框架侧读不到 sysfs，只能经 Settings.Global 传闩锁。存的是"到期时刻"
        // 而不是布尔值：本轮结束后没人会把布尔值改回去，布尔闩锁会把之后每一轮
        // 的倒计时永久吞掉。时间戳到期后 hook 自动回到正常放行，关机判定完全交回
        // 系统——这不是"到期重发倒计时"，只是把临时取消限定在这一次。
        RootShell.run(
            "settings put global vcut_shut_skip $(( $(date +%s) + $SKIP_WINDOW_S )) >/dev/null 2>&1; true"
        )
        return live
    }

    /** 本轮是否已被用户取消（内核闩锁的实时值，内核在回到闸以上或插充电器时自清）。 */
    fun shutdownSkipped(s: Status): Boolean = s.pi("shut_skip") == 1

    /**
     * 临时取消的有效窗口（秒）。放电到闸以下到真正关机通常只有几分钟，
     * 取 30 分钟足够覆盖，又不会在用户忘了的情况下长期屏蔽保护。
     */
    private const val SKIP_WINDOW_S = 1800

    /**
     * 接管电量显示：xaga 没有 strategy-fg/fake_soc，关闭时只写 soc_ctl=0，
     * 电量显示由内核 kprobe 直接交还系统。
     */
    suspend fun setSocCtl(on: Boolean): Boolean {
        val live = RootShell.run("echo ${if (on) 1 else 0} > $PARAMS/soc_ctl")?.ok == true
        return live && setConfig(mapOf("SOC_CTL" to if (on) "1" else "0"))
    }

    /** 伪装循环次数·打开：即时生效（偏移已坐实时模块下一次命中就写；没坐实则显示为暂停）。 */
    suspend fun enableFakeCycle(): Boolean =
        RootShell.run("echo 1 > $PARAMS/fake_cycle")?.ok == true && setConfig(mapOf("FAKE_CYCLE" to "1"))

    /**
     * 抬高充电电压上限·打开：把 config.sh 里持久化的 FV_TARGET_MV 写进内核参数，
     * 并落下循环标记。xaga 没有 fg_master/cyclecount 与 mca_charge_interface，
     * 不需要断充 11 秒触发 jeita 投票。
     */
    suspend fun enableFakeFg(): Boolean {
        val r = RootShell.run(
            "v=${'$'}(grep -o \"FV_TARGET_MV=[0-9]*\" $CFG | cut -d= -f2 | head -1); " +
                "case \"${'$'}v\" in \"\"|*[!0-9]*) v=$FV_DEFAULT ;; esac; " +
                // 越界（含关闭时写下的 0）不再拉满到 FV_MAX，回落到默认 4475，避免一开就顶格
                "[ \"${'$'}v\" -ge $FV_MIN ] && [ \"${'$'}v\" -le $FV_MAX ] || v=$FV_DEFAULT; " +
                "echo ${'$'}v > $PARAMS/fv_target_mv; echo 1 > $DATA/cyclecount; echo ${'$'}v"
        )
        val written = r?.out?.trim()?.toIntOrNull()
        // 关键：把实际写进内核的值也回写 config.sh。只写 FAKE_FG_CYCLE 的话，
        // 配置里 FV_TARGET_MV 会停在 0（关闭时留下的），重启后 service.sh 读到 0
        // 又回落到默认值，与用户实际设定的电压对不上。
        return r?.ok == true && setConfig(
            buildMap {
                put("FAKE_FG_CYCLE", "1")
                if (written != null && written in FV_MIN..FV_MAX) put("FV_TARGET_MV", "$written")
            }
        )
    }

    /** 充电电压上限滑块：松手后即时写内核参数并持久化（跟手由 Compose Slider 自己负责）。 */
    suspend fun setFvTarget(mv: Int): Boolean {
        val v = mv.coerceIn(FV_MIN, FV_MAX)
        val live = RootShell.run("echo $v > $PARAMS/fv_target_mv")?.ok == true
        return live && setConfig(mapOf("FV_TARGET_MV" to "$v"))
    }

    /** 关闭开关：回原厂满充上限，立即生效，不重启。 */
    suspend fun disableFvTarget(): Boolean {
        val live = RootShell.run("echo 0 > $PARAMS/fv_target_mv")?.ok == true
        return live && setConfig(mapOf("FV_TARGET_MV" to "0", "FAKE_FG_CYCLE" to "-1"))
    }

    /** 关闭伪装循环：立即把真实循环数写回电量计，不重载模块、不重启。 */
    suspend fun restoreFakeCycle(): Boolean {
        val live = RootShell.run(
            "echo -1 > $PARAMS/fake_cycle; echo -1 > $BMS/cycle_count"
        )?.ok == true
        return live && setConfig(mapOf("FAKE_CYCLE" to "-1"))
    }

    /** 需要重新加载才能生效的改动：先写配置，再按开机流程重新加载。 */
    suspend fun applyWithReload(values: Map<String, String>): Boolean = setConfig(values) && reload()

    /** xaga 后端所有改动都能即时生效，写配置即可，绝不重启手机。 */
    suspend fun applyWithReboot(values: Map<String, String>): Boolean = setConfig(values)

    // ---------------- 操作 ----------------

    /**
     * 用 root 管理器自带的 busybox（ASH_STANDALONE=1）跑模块脚本——与开机时 KernelSU 执行
     * service.sh 的环境一致。直接用 sh 会落到系统的 mksh，autooff.sh 在 mksh 下会解析失败
     * （2026-10-21 从 App 重新加载时 t_ovr=0 就是这个原因）。
     */
    private val MOD_SH =
        "BB=; for b in /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox /data/adb/magisk/busybox; " +
            "do [ -x ${'$'}b ] && { BB=${'$'}b; break; }; done; " +
            "if [ -n \"${'$'}BB\" ]; then RUN=\"env ASH_STANDALONE=1 ${'$'}BB sh\"; else RUN=sh; fi; "

    /** 按开机流程重新加载（service.sh：autooff → insmod → 校验），后台执行约 30~90 秒 */
    suspend fun reload(): Boolean =
        RootShell.run("rm -f $MOD_DIR/disable; echo 0 > $DATA/bootfail; " +
            MOD_SH + "nohup ${'$'}RUN $MOD_DIR/service.sh >/dev/null 2>&1 &")?.ok == true

    /** 卸载：xaga 上 rmmod 会让整个后端掉线，改为把伪装循环数写回真实值。 */
    suspend fun unload(): Boolean = RootShell.run(
        "echo -1 > $PARAMS/fake_cycle; echo -1 > $BMS/cycle_count"
    )?.ok == true

    /** boot.log + 内核日志里 vcut 相关的行 */
    suspend fun logs(): String {
        val r = RootShell.run(
            "echo '===== boot.log ====='; tail -120 $DATA/boot.log 2>/dev/null; " +
                "echo; echo '===== dmesg (vcut_lower) ====='; dmesg 2>/dev/null | grep vcut_lower | tail -60"
        )
        return r?.out ?: "（未获得 root 权限）"
    }

    /**
     * 生成诊断包；返回 /sdcard/Download 下的路径。collect.sh 最后一行形如
     * "完成：/sdcard/Download/vcut_diag_xxx.tar.gz"。
     */
    suspend fun collect(onLine: (String) -> Unit): String? {
        val r = RootShell.runDetached(MOD_SH + "${'$'}RUN $MOD_DIR/collect.sh", onLine) ?: return null
        return Regex("""(/sdcard/Download/vcut_diag_\S+\.tar\.gz)""").find(r.out)?.groupValues?.get(1)
    }

    /** 把诊断包复制进 App 的 cache/share/，交给 FileProvider 分享 */
    suspend fun stageForShare(src: String, cacheDir: String, uid: Int): String? {
        val dst = "$cacheDir/share/${src.substringAfterLast('/')}"
        val ok = RootShell.run(
            "mkdir -p '$cacheDir/share' && cp '$src' '$dst' && chown $uid:$uid '$cacheDir/share' '$dst' && chmod 644 '$dst'"
        )?.ok == true
        return if (ok) dst else null
    }
}
