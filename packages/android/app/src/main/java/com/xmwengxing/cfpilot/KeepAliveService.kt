package com.xmwengxing.cfpilot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.os.Build
import android.util.Log
import android.view.accessibility.AccessibilityEvent

/**
 * 保活用的无障碍服务。
 *
 * ## 为什么用它
 *
 * 安卓对**无障碍服务**的进程优先级是 `PROC_STATE_PERSISTENT`（与系统常驻进程同级），
 * 比普通前台服务高一个层级 —— 系统基本不会因为内存压力杀掉它。
 * GKD 就是靠这一条做到长期后台驻留（实测 `infoAllowStartForeground=... PROC_STATE_PERSISTENT`）。
 *
 * 本服务**不读取屏幕内容、不执行任何无障碍操作**：
 * 只是挂一个空实现让系统把本进程标成 persistent，
 * 顺带在 `onServiceConnected` 时确保本地服务在跑。
 *
 * ## 用户需要做什么
 *
 * 系统设置 → 无障碍 → CFPilot → 开启（部分 ROM 会提示「读取屏幕内容」，
 * 本服务实际不读，但系统权限粒度只到服务级别）。
 *
 * ## 与前台服务的关系
 *
 * 两者并存：前台服务负责「用户可见地在跑 + 定时任务存活」，
 * 无障碍服务负责「进程不被回收」。任一生效都能让任务继续跑。
 */
class KeepAliveService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.i(TAG, "无障碍保活服务已连接")
        // 只声明「能收窗口变化」这一最低限度的事件类型；
        // 不申请 flagRetrieveInteractiveWindows / flagRequestFilterKeyEvents，
        // 也就不具备读取屏幕内容的能力。
        serviceInfo = (serviceInfo ?: AccessibilityServiceInfo()).apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            notificationTimeout = 100
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // 明确不请求「检索窗口内容」的能力。
                flags = flags and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS.inv()
            }
        }
        // 用户已开启 → 撤掉之前的「请开启」提示。
        ServerService.cancelKeepAliveNotice(this)
        ensureServerRunning()
    }

    /** 无障碍服务被系统拉起时，顺便确保本地服务在跑（开机后第一道保险）。 */
    private fun ensureServerRunning() {
        if (ServerService.started) return
        try {
            val svc = Intent(this, ServerService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
            Log.i(TAG, "无障碍服务拉起本地服务")
        } catch (e: Throwable) {
            Log.e(TAG, "拉起本地服务失败：${e.message}", e)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 有意留空：本服务不处理任何界面事件。
    }

    override fun onInterrupt() {
        // 无操作。
    }

    override fun onDestroy() {
        Log.i(TAG, "无障碍保活服务已断开")
        // 用户关掉无障碍（或在系统里撤销授权）时会走到这里。
        // 此时进程不再受 persistent 保护，必须立刻提示用户去重新开启 ——
        // 否则定时任务会静默停摆，用户完全看不出原因。
        try {
            ServerService.notifyKeepAliveDisabled(this)
        } catch (e: Throwable) {
            Log.e(TAG, "发送无障碍提示失败：${e.message}", e)
        }
        super.onDestroy()
    }

    private companion object {
        const val TAG = "CFPilot"
    }
}
