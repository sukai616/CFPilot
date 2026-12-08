package com.xmwengxing.cfpilot

/**
 * Go 内核 → Java 的定时任务事件入口。
 *
 * JNI 侧（packages/desktop/cmd/cfpilot-android/jni_bridge.c）按名字调用
 * `ScheduleNotifier.onEvent(String)`，所以**类名与方法签名不能改**：
 *   FindClass("com/xmwengxing/cfpilot/ScheduleNotifier")
 *   GetStaticMethodID("onEvent", "(Ljava/lang/String;)V")
 *
 * 事件由 Go 调度器在任意线程发出，统一交给 ServerService 更新通知。
 */
object ScheduleNotifier {
    @JvmStatic
    fun onEvent(json: String) {
        try {
            ServerService.instance?.handleScheduleEvent(json)
        } catch (t: Throwable) {
            android.util.Log.e("CFPilot", "定时任务通知处理失败", t)
        }
    }
}
