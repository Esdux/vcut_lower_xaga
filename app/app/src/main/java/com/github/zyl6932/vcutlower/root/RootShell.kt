package com.github.zyl6932.vcutlower.root

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * 调 su 的唯一入口。
 *
 * Magisk 与 KernelSU 的行为差异（官方 su 文档 + 实测）：
 *  - KernelSU 没在管理器里放行时，su 启动后立刻退出，不会阻塞；
 *  - Magisk 首次请求会弹出超级用户对话框等人点「允许」，授权期间 su 一直阻塞，
 *    等多久取决于用户。官方 libsu 的默认等待时间也只有 10 秒。
 *
 * 所以每次调用都必须带超时：
 *  - 状态轮询用短超时，避免界面永远停在「正在检查」；
 *  - 首次申请授权用长超时，给足用户看到并点掉 Magisk 弹窗的时间；
 *  - 超时过的授权不再自动重试，否则每个轮询周期都会重新弹一次对话框。
 */
object RootShell {

    private val NL = System.lineSeparator()

    class Result(val code: Int, val out: String) {
        val ok get() = code == 0
        val lines get() = out.lines().filter { it.isNotEmpty() }
    }

    /** 一次调用的失败原因，界面据此给出不同提示 */
    enum class Fail { NONE, NO_SU, DENIED, TIMEOUT, OTHER }

    private val lock = Mutex()

    /** 最近一次是否拿到了 root；null = 还没试过 */
    @Volatile
    var granted: Boolean? = null
        private set

    @Volatile
    var lastFail: Fail = Fail.NONE
        private set

    @Volatile
    var lastMs: Long = 0
        private set

    /** su 由谁提供：Magisk / KernelSU / 其它；空串 = 还没探到 */
    @Volatile
    var provider: String = ""
        private set

    /** 状态轮询的超时：够读一遍 sysfs，又不会让界面卡住 */
    const val TIMEOUT_STATUS = 4_000L

    /** 申请授权的超时：Magisk 弹窗要等人点 */
    const val TIMEOUT_AUTH = 120_000L

    /** 耗时命令（生成诊断包） */
    const val TIMEOUT_LONG = 180_000L

    /** 只有已经试过且是超时才需要用户手动点一下，避免自动重弹 Magisk 对话框 */
    fun needsManualGrant(): Boolean = granted == false && lastFail == Fail.TIMEOUT

    suspend fun run(script: String, timeoutMs: Long = TIMEOUT_STATUS): Result? =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val cmd = listOf("su", "-c", "( " + script + NL + ") 2>&1")
                val out = execRaw(cmd, timeoutMs, "su -c")
                if (out == null) null else Result(0, out)
            }
        }

    /**
     * 主动申请一次授权。首次使用应该走这里：超时给足，
     * 让 Magisk 的超级用户对话框有机会被看到并点掉。
     */
    suspend fun authorize(timeoutMs: Long = TIMEOUT_AUTH): Boolean {
        detectProvider()
        val r = run("id -u", timeoutMs)
        val last = r?.out?.trim()?.lines()?.lastOrNull { it.isNotBlank() }?.trim()
        val ok = last == "0"
        if (ok) {
            granted = true
            lastFail = Fail.NONE
        }
        android.util.Log.i("VcutRoot", "authorize ok=" + ok + " provider=" + provider + " fail=" + lastFail + " ms=" + lastMs)
        return ok
    }

    /**
     * 探明 su 是谁提供的，用于区分提示文案：
     * Magisk 需要用户点对话框，KernelSU 只要在管理器里放行。
     * 先问 su -v（不需要授权就能回答），失败再按目录判断。
     */
    suspend fun detectProvider(): String {
        if (provider.isNotEmpty()) return provider
        val v = withContext(Dispatchers.IO) { execRaw(listOf("su", "-v"), 5_000L, "su -v") }
        val text = (v ?: "").lowercase()
        provider = when {
            text.contains("magisk") -> "Magisk"
            text.contains("kernelsu") || text.contains("ksu") -> "KernelSU"
            text.contains("supersu") -> "SuperSU"
            else -> ""
        }
        if (provider.isEmpty()) {
            val r = run(
                "if [ -d /data/adb/magisk ]; then echo MAGISK; " +
                    "elif [ -d /data/adb/ksu ]; then echo KERNELSU; " +
                    "elif [ -d /data/adb/ksud ]; then echo KERNELSU; else echo OTHER; fi",
                8_000L
            )
            provider = when {
                r == null -> ""
                r.out.contains("MAGISK") -> "Magisk"
                r.out.contains("KERNELSU") -> "KernelSU"
                r.out.contains("OTHER") -> "其它"
                else -> ""
            }
        }
        android.util.Log.i("VcutRoot", "provider=" + provider + " su -v=" + text.take(60).lines().joinToString(" "))
        return provider
    }

    /**
     * 启动进程、后台线程收 stdout、主线程只等超时。
     * 关键：不能在主线程 readText —— Magisk 等授权时 stdout 一直是空的，
     * readText 会永久阻塞，界面就永远停在「正在检查」。
     */
    private fun execRaw(cmd: List<String>, timeoutMs: Long, tag: String): String? {
        val t0 = System.currentTimeMillis()
        var p: Process? = null
        try {
            p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        } catch (e: Exception) {
            lastMs = System.currentTimeMillis() - t0
            lastFail = Fail.NO_SU
            granted = false
            android.util.Log.w("VcutRoot", tag + " cannot start " + cmd.first() + ": " + e.javaClass.name + " " + e.message)
            return null
        }
        val proc = p
        val sb = StringBuilder()
        val reader = Thread {
            try {
                proc.inputStream.bufferedReader(Charsets.UTF_8).use { br ->
                    val buf = CharArray(4096)
                    while (true) {
                        val n = br.read(buf)
                        if (n < 0) break
                        synchronized(sb) { sb.append(buf, 0, n) }
                    }
                }
            } catch (_: Throwable) {
            }
        }
        reader.isDaemon = true
        reader.start()

        val finished = try {
            proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        lastMs = System.currentTimeMillis() - t0

        if (!finished) {
            runCatching { proc.destroyForcibly() }
            runCatching { reader.join(400L) }
            lastFail = Fail.TIMEOUT
            granted = false
            android.util.Log.w("VcutRoot", tag + " TIMEOUT after " + lastMs + "ms (waiting for grant dialog?)")
            return null
        }

        runCatching { reader.join(1_500L) }
        val out = synchronized(sb) { sb.toString() }.trimEnd()
        val code = runCatching { proc.exitValue() }.getOrDefault(-1)

        if (code == 0) {
            lastFail = Fail.NONE
            if (out.isNotEmpty()) granted = true
            android.util.Log.i("VcutRoot", tag + " ok code=0 ms=" + lastMs + " out=" + out.length)
            return out
        }

        val low = out.lowercase()
        lastFail = when {
            low.contains("permission denied") || low.contains("not allowed") -> Fail.DENIED
            low.contains("denied") || low.contains("not granted") -> Fail.DENIED
            out.isBlank() -> Fail.DENIED
            else -> Fail.OTHER
        }
        if (lastFail == Fail.DENIED) granted = false
        android.util.Log.w("VcutRoot", tag + " failed code=" + code + " ms=" + lastMs + " fail=" + lastFail + " out=" + out.take(200).lines().joinToString(" "))
        return out
    }

    /**
     * 单独开一个 su 进程跑耗时命令（生成诊断包要 1~2 分钟），
     * 首页的定时刷新照常进行。onLine 逐行回调输出，用于显示进度。
     */
    suspend fun runDetached(script: String, onLine: (String) -> Unit = {}): Result? =
        withContext(Dispatchers.IO) {
            val t0 = System.currentTimeMillis()
            var p: Process? = null
            try {
                p = ProcessBuilder("su", "-c", script).redirectErrorStream(true).start()
                val sb = StringBuilder()
                p.inputStream.bufferedReader().forEachLine {
                    sb.append(it).append(NL)
                    onLine(it)
                }
                val finished = p.waitFor(TIMEOUT_LONG, TimeUnit.MILLISECONDS)
                if (!finished) {
                    runCatching { p.destroyForcibly() }
                    lastFail = Fail.TIMEOUT
                    android.util.Log.w("VcutRoot", "runDetached TIMEOUT after " + (System.currentTimeMillis() - t0) + "ms")
                    return@withContext null
                }
                Result(p.exitValue(), sb.toString().trimEnd())
            } catch (e: Exception) {
                android.util.Log.w("VcutRoot", "runDetached failed: " + e.javaClass.name + " " + e.message)
                runCatching { p?.destroy() }
                null
            }
        }

    /** 把任意文本安全地写进文件（经 base64，避免引号与换行转义问题）。 */
    suspend fun writeFile(path: String, content: String): Boolean {
        val b64 = android.util.Base64.encodeToString(content.toByteArray(), android.util.Base64.NO_WRAP)
        return run("echo '" + b64 + "' | base64 -d > '" + path + "'")?.ok == true
    }
}
