package com.xmwengxing.cfpilot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import org.json.JSONObject

/**
 * 本地服务的前台服务。
 *
 * ## 为什么必须是前台服务
 *
 * Go 内核以 .so 的形式加载在**应用进程**里，界面用 WebView 访问
 * `http://127.0.0.1:19726`。进程一被系统回收，界面立刻打不开。
 *
 * 安卓的后台进程回收非常激进（尤其是息屏一段时间后），
 * 所以要让服务常驻，只能走**前台服务 + 常驻通知**这一条路。
 *
 * ## 与定时优选的关系
 *
 * 手机上**不做**定时优选任务 —— 安卓不允许后台长期跑定时任务，
 * Doze / App Standby 随时会把进程冻住，做了也是白做。
 * 定时优选交给常驻的容器形态（NAS / 小主机）做，两边分工明确。
 */
class ServerService : Service() {

    companion object {
        private const val TAG = "CFPilot"
        private const val CHANNEL_ID = "cfpilot_service"
        private const val NOTIFICATION_ID = 1001

        /**
         * 进程内共享的服务状态。
         *
         * Go 内核本来就是**进程内单例**（一个进程一个本地服务），
         * 所以这里不需要跨进程通信 —— 一个伴生对象就够了。
         */
        @Volatile
        @JvmStatic
        var url: String? = null

        @Volatile
        @JvmStatic
        var error: String? = null

        @Volatile
        @JvmStatic
        var started = false

        /** 通知里显示的地址（不含令牌 —— 通知栏是公开的） */
        @Volatile
        @JvmStatic
        var displayAddress: String? = null

        /** 当前服务实例：JNI 回调（定时任务事件）从这里更新通知。 */
        @Volatile
        var instance: ServerService? = null

        /** 无障碍保活提示通知的 id（与常驻服务通知区分）。 */
        private const val NOTIFICATION_KEEPALIVE_ID = 1003

        /**
         * 发送「无障碍保活未开启」提示通知（可从任意 Context 调用）。
         *
         * 点击跳转系统无障碍设置页。用户开启后由
         * [cancelKeepAliveNotice] 撤销。
         */
        @JvmStatic
        fun notifyKeepAliveDisabled(ctx: Context) {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val pi = PendingIntent.getActivity(
                ctx, 1, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val builder = Notification.Builder(ctx, CHANNEL_TASK_ID)
                .setContentTitle("无障碍保活已关闭")
                .setContentText("点此重新开启，定时优选任务才能在后台稳定运行")
                .setStyle(
                    Notification.BigTextStyle().bigText(
                        "点此重新开启，定时优选任务才能在后台稳定运行。\n" +
                            "本服务不读取屏幕内容，只用于让系统保持进程存活。"
                    )
                )
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentIntent(pi)
                .setAutoCancel(true)
            nm.notify(NOTIFICATION_KEEPALIVE_ID, builder.build())
        }

        /** 撤销「无障碍保活未开启」提示（用户已开启时调用）。 */
        @JvmStatic
        fun cancelKeepAliveNotice(ctx: Context) {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIFICATION_KEEPALIVE_ID)
        }

        /** 定时任务通知渠道与 id（完成时另发一条，不占用常驻通知）。 */
        private const val CHANNEL_TASK_ID = "cfpilot_task"
        private const val NOTIFICATION_TASK_ID = 1002
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        createChannel()
        // ⚠️ 必须**先** startForeground 再做可能耗时的初始化 ——
        //    安卓要求前台服务在 5 秒内调用 startForeground，否则 ANR / 崩溃。
        startForegroundCompat()

        // 起内核。放在后台线程：JNI 调用会做目录准备与端口监听，别卡住主线程。
        Thread {
            val dir = filesDir.absolutePath
            // ⚠️ 必须先设时区再启动内核：Go 侧 time.Local 在安卓上会退回 UTC，
            //    导致定时任务的「运行时刻」整体偏 8 小时、永远不进窗口。
            applyTimezone()
            val raw = try {
                NativeBridge.nativeStart(dir)
            } catch (e: Throwable) {
                Log.e(TAG, "启动内核失败", e)
                "{\"error\":\"${e.message ?: e.javaClass.simpleName}\"}"
            }
            try {
                val obj = JSONObject(raw)
                if (obj.has("error")) {
                    error = obj.optString("error")
                    Log.e(TAG, "内核启动失败：$error")
                } else {
                    url = obj.optString("url")
                    displayAddress = obj.optString("url").substringBefore("?t=")
                    error = null
                    started = true
                    Log.i(TAG, "内核已启动：$displayAddress")
                }
            } catch (e: Throwable) {
                error = "内核返回异常：${e.message}"
                Log.e(TAG, "解析内核返回值失败", e)
            }
            restoreServiceNotification()
        }.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // START_STICKY：进程被回收后系统会重建服务 → 界面重新打开就能用。
        // 但**设备重启不会**触发它，那是 BootReceiver 的职责。
        return START_STICKY
    }

    override fun onDestroy() {
        try {
            NativeBridge.nativeStop()
        } catch (e: Throwable) {
            Log.e(TAG, "停止内核失败", e)
        }
        started = false
        url = null
        instance = null
        super.onDestroy()
    }

    /** 把系统当前时区偏移交给 Go 内核（不依赖设备上的 zoneinfo 目录）。 */
    private fun applyTimezone() {
        try {
            val zone = java.util.TimeZone.getDefault()
            // getOffset(now) 返回的是「UTC → 本地」的毫秒差（东正西负）。
            val offsetMinutes = zone.getOffset(System.currentTimeMillis()) / 60000
            NativeBridge.nativeSetTimezone(offsetMinutes, zone.id ?: "Local")
            Log.i(TAG, "时区已设置：${zone.id}（UTC${if (offsetMinutes >= 0) "+" else ""}${offsetMinutes / 60}）")
        } catch (e: Throwable) {
            Log.e(TAG, "设置时区失败（定时任务可能按 UTC 计算）", e)
        }
    }

    private fun startForegroundCompat() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        notifyIfKeepAliveDisabled()
    }

    /**
     * 服务启动时检查无障碍保活状态。
     *
     * 已开启 → 撤掉旧提示；未开启 → 发一条可点击的提示。
     * 不做时间节流：用户明确要求「无障碍关闭就要收到通知」，
     * 重复发同 id 通知只会原地替换，不会堆叠。
     */
    private fun notifyIfKeepAliveDisabled() {
        if (isKeepAliveEnabled()) {
            cancelKeepAliveNotice(this)
            return
        }
        notifyKeepAliveDisabled(this)
    }

    /** 判断本应用的无障碍保活服务是否已启用。 */
    private fun isKeepAliveEnabled(): Boolean {
        return try {
            val enabled = Settings.Secure.getString(
                contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            enabled.split(':').any {
                it.equals("$packageName/${KeepAliveService::class.java.name}", ignoreCase = true) ||
                    it.equals("$packageName/.KeepAliveService", ignoreCase = true)
            }
        } catch (e: Throwable) {
            false
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // ⚠️ 重要性必须是 DEFAULT(3)，不能用 LOW(2)。
        //    实测华为/鸿蒙会把 LOW 级别的常驻通知折叠进「其他通知」里，
        //    用户在通知栏根本看不到，表现为「常驻通知不见了」。
        //    用 DEFAULT 才能稳定显示在通知栏顶部。
        val existing = nm.getNotificationChannel(CHANNEL_ID)
        if (existing == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = getString(R.string.notification_channel_desc)
                setShowBadge(false)
                setSound(null, null)   // 常驻通知不响铃
                enableVibration(false)
            }
            nm.createNotificationChannel(channel)
        } else if (existing.importance < NotificationManager.IMPORTANCE_DEFAULT) {
            // 老版本建过 LOW 渠道：删掉重建才能提升重要性
            // （系统不允许直接改已有渠道的 importance）。
            nm.deleteNotificationChannel(CHANNEL_ID)
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = getString(R.string.notification_channel_desc)
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            nm.createNotificationChannel(channel)
        }
        // 任务完成/失败单独一个渠道：用户可以在系统设置里只关它，保留常驻通知。
        if (nm.getNotificationChannel(CHANNEL_TASK_ID) == null) {
            val task = NotificationChannel(
                CHANNEL_TASK_ID,
                "定时优选任务",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "定时优选任务开始/完成/失败提醒"
                setShowBadge(false)
            }
            nm.createNotificationChannel(task)
        }
    }

    private fun buildNotification(title: String? = null, text: String? = null): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val contentText = text ?: (displayAddress ?: "正在启动…")
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title ?: getString(R.string.notification_title))
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentIntent(open)
            // 常驻：不可划掉、不重复提示、不显示时间戳。
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // 让系统立即把它当常驻前台通知处理（Android 12+）。
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    private fun updateNotification(title: String? = null, text: String? = null) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(title, text))
    }

    /**
     * 恢复常驻通知为「服务运行中」。
     *
     * ⚠️ 必须显式给标题与正文：只传 null 会让标题变成默认值、正文变成地址，
     * 部分 ROM（华为等）会把「没有实质内容」的前台通知折叠成一行小字甚至隐藏，
     * 用户看到的就是「常驻通知不见了」。
     */
    private fun restoreServiceNotification() {
        val addr = displayAddress ?: "本地服务"
        updateNotification(
            getString(R.string.notification_title),
            "服务运行中 · $addr"
        )
    }

    /**
     * 处理 Go 侧推来的定时任务事件（由 ScheduleNotifier.onEvent 调用）。
     *
     * ## 分工（用户要求）
     *
     * - **进度**（start / progress）只更新**常驻前台通知**，不单独推送 ——
     *   否则扫描几分钟里会刷出一串通知。
     * - **状态变化**（done / fail / skipped）才主动发一条独立通知。
     */
    fun handleScheduleEvent(json: String) {
        val obj = try {
            JSONObject(json)
        } catch (e: Throwable) {
            return
        }
        val type = obj.optString("type")
        val task = obj.optString("task")
        val msg = obj.optString("message")
        val pct = obj.optInt("percent", 0)
        val count = obj.optInt("count", 0)
        val durationMs = obj.optLong("durationMs", 0)
        when (type) {
            // 进度：只改常驻通知，不推送。
            "start" -> updateNotification("$task · 开始执行", "定时优选正在运行…")
            "progress" -> {
                val title = if (pct > 0) "$task · $pct%" else task
                updateNotification(title, msg.ifBlank { "正在执行…" })
            }
            // 状态变化：恢复常驻通知 + 单独推送一条。
            "done" -> {
                restoreServiceNotification()
                val mins = durationMs / 60000
                val secs = (durationMs % 60000) / 1000
                val cost = if (mins > 0) "${mins} 分 ${secs} 秒" else "${secs} 秒"
                postTaskNotification(
                    task, "完成 · $count 条",
                    "用时 $cost" + if (msg.isNotBlank()) " · $msg" else "", true
                )
            }
            "fail" -> {
                restoreServiceNotification()
                postTaskNotification(task, "失败", msg.ifBlank { "执行失败" }, true)
            }
            "skipped" -> {
                restoreServiceNotification()
                postTaskNotification(task, "错过窗口", msg.ifBlank { "本轮未执行" }, true)
            }
        }
    }

    /**
     * 发一条定时任务状态通知。
     *
     * 用固定的通知 id（1002）：同一类事件原地更新，不会在通知栏堆一片。
     * 完成/失败类可自动划掉，执行中类保持常驻到下一次更新。
     */
    private fun postTaskNotification(
        task: String,
        status: String,
        detail: String,
        autoCancel: Boolean
    ) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = Notification.Builder(this, CHANNEL_TASK_ID)
            .setContentTitle("定时优选 · $task")
            .setContentText("$status" + if (detail.isNotBlank()) " · $detail" else "")
            .setStyle(
                Notification.BigTextStyle()
                    .bigText("$status" + if (detail.isNotBlank()) "\n$detail" else "")
            )
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentIntent(open)
            .setAutoCancel(autoCancel)
            .setOnlyAlertOnce(false)
            .setShowWhen(true)
        nm.notify(NOTIFICATION_TASK_ID, builder.build())
    }
}
