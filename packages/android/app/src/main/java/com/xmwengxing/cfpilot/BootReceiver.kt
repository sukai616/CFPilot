package com.xmwengxing.cfpilot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * 开机 / 应用更新后自动拉起本地服务。
 *
 * ## 为什么要它
 *
 * 前台服务虽然设了 START_STICKY，但那是「进程被系统回收」时的重建，
 * **设备重启后不会自动拉起**（没有任何组件被启动）。用户重启手机后
 * 定时任务就彻底不跑了，且界面上看不出原因。
 *
 * ## 能收到哪些广播
 *
 * - BOOT_COMPLETED：开机完成（需要 RECEIVE_BOOT_COMPLETED 权限）
 * - LOCKED_BOOT_COMPLETED：直接启动模式下的开机（数据可用前）
 * - MY_PACKAGE_REPLACED：本应用被覆盖安装/升级后
 * - QUICKBOOT_POWERON / HTC 等厂商私有开机广播（部分 ROM 只发这个）
 *
 * ## 注意
 *
 * 安卓 12+ 对后台启动前台服务有限制，但**开机广播是豁免场景**，
 * 可以直接 startForegroundService。国产 ROM 还需用户在
 * 「应用启动管理」里允许自启动，否则这个广播根本收不到。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val interesting = action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == "com.htc.intent.action.QUICKBOOT_POWERON"
        if (!interesting) return

        Log.i(TAG, "收到 $action，拉起本地服务")
        try {
            val svc = Intent(context, ServerService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(svc)
            } else {
                context.startService(svc)
            }
        } catch (e: Throwable) {
            // 被系统限制（后台启动限制 / 厂商拦截）时只记日志，
            // 用户下次打开 App 会自动恢复。
            Log.e(TAG, "开机拉起服务失败：${e.message}", e)
        }
    }

    private companion object {
        const val TAG = "CFPilot"
    }
}
