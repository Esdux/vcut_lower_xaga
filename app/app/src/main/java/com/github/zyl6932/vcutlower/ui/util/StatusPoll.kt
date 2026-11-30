package com.github.zyl6932.vcutlower.ui.util

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.github.zyl6932.vcutlower.root.RootShell
import com.github.zyl6932.vcutlower.root.Vcut
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 页面在前台时的状态刷新间隔 */
private const val POLL_MS = 3000L

/**
 * 模块状态 + 是否已经问到过一次 + 是否正在等授权 + 立即刷新（操作完成后调用）
 * + 主动请求 root 授权（Magisk 弹超级用户对话框，KernelSU 不弹）。
 */
class StatusHolder(
    val status: Vcut.Status,
    val checked: Boolean,
    val authorizing: Boolean,
    val refresh: () -> Unit,
    val requestRoot: () -> Unit,
)

/**
 * 主界面和各二级页面共用的状态轮询：只在界面可见时每 3 秒问一次，切到后台就停。
 *
 * 与 Magisk 的配合（2026-11-29）：
 *  - 进程内第一次进入时自动申请一次授权，超时给足 120 秒，让 Magisk 的超级用户
 *    对话框有机会被看到并点掉；
 *  - 如果那一轮已经等到超时，就不再自动重试，否则每个轮询周期都会重新弹一次框，
 *    只由用户点状态卡手动重试；
 *  - 状态读取本身带 4 秒超时，任何情况下界面都会给出结论，不会永远停在「正在检查」。
 */
@Composable
fun rememberVcutStatus(): StatusHolder {
    var status by remember { mutableStateOf(Vcut.last ?: Vcut.Status()) }
    var checked by remember { mutableStateOf(Vcut.last != null) }
    var authorizing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun askRoot() {
        if (authorizing) return
        authorizing = true
        scope.launch {
            val ok = Vcut.authorize()
            status = Vcut.last ?: Vcut.status()
            checked = true
            authorizing = false
            android.util.Log.i("VcutRoot", "askRoot done ok=" + ok)
        }
    }

    // 进程内只自动申请一次
    LaunchedEffect(Unit) {
        RootShell.detectProvider()
        if (RootShell.granted != true) askRoot()
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                if (authorizing || RootShell.needsManualGrant()) {
                    // 授权进行中（Magisk 弹窗挂着）或上一轮已超时：不再发 su，
                    // 否则每个周期都会再挂一个 su 进程、重复弹框
                    checked = true
                    delay(POLL_MS)
                    continue
                }
                status = Vcut.status()
                checked = true
                delay(POLL_MS)
            }
        }
    }
    return StatusHolder(status, checked, authorizing, {
        scope.launch {
            status = Vcut.status()
            checked = true
        }
    }, ::askRoot)
}
