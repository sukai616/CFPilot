//go:build jnilib

/*
 * CFPilot 安卓版 —— JNI 的字符串胶水。
 *
 * ## 为什么带 build tag
 *
 * jni.h 只有 JDK / NDK 里才有。普通构建（`go build ./...`、`go test ./...`）
 * 的机器上不一定有 —— 硬 include 会直接编译失败。
 *
 * 所以这一整套 JNI 代码都挂在 `jnilib` 标签下：
 *   - 编安卓 .so 时带上 `-tags jnilib`；
 *   - 普通构建不带这个标签 → 这一整套文件被排除 → 什么都不用装。
 *
 * （.c 文件同样受 build tag 约束：Go 的构建系统对 C 文件也应用约束。）
 *
 * ## 为什么需要这一层
 *
 * JNI 的方法签名是：
 *
 *     jstring Java_..._nativeStart(JNIEnv*, jclass, jstring)
 *
 * 注意 `jstring` **不是 C 字符串** —— 它是「Java 对象的引用」。
 * 把 Go 的 `char*` 直接当 jstring 返回，JVM 会把这个字节指针当成对象引用，
 * 结果是解析失败 + 满屏乱码（这个坑踩过）。
 *
 * 字符串的真正转换要在 JNIEnv 上做：
 *
 *     NewStringUTF(env, cstr)      C 字符串 → jstring
 *     GetStringUTFChars(env, jstr)  jstring → C 字符串
 *
 * ## 为什么不直接 include <jni.h>
 *
 * Go 的 `//export` 有个限制：**带 //export 的文件，cgo 的 preamble 里
 * 只能有声明、不能有定义**（因为 preamble 会被复制进两个 C 文件）。
 * jni.h 里有 typedef 与 static inline 函数 —— 直接 include 容易踩到这个限制。
 *
 * 所以这里的分工是：
 *   - 本文件（.c）：include jni.h，提供两个纯 C 函数做转换；
 *   - jni.go：cgo 声明这两个函数，并提供 Go 侧的包装；
 *   - export.go：只调包装，preamble 干净（只有 stdlib.h 的声明）。
 */
#include <jni.h>
#include <stdlib.h>
#include <string.h>

/*
 * cf_new_jstring：C 字符串 → jstring。
 *
 * 返回的 jstring 由 JVM 管理，调用方**不要**释放。
 *
 * ⚠️ 返回类型故意写成 void* 而不是 jstring：
 *    JNI 头里 jstring 的实际定义各平台不一样（NDK 的 jni.h 与 JDK 的 jni.h
 *    写法不同），cgo 映射出来的 Go 类型也跟着不一样 ——
 *    在 Go 侧直接写 C.jstring 会因为「这边是指针、那边是值」而编译不过。
 *    统一用 void* 过桥，两边都不用管 jstring 到底是什么。
 */
void *cf_new_jstring(JNIEnv *env, const char *s) {
    if (s == NULL) {
        return (void *)(*env)->NewStringUTF(env, "");
    }
    return (void *)(*env)->NewStringUTF(env, s);
}

/*
 * cf_read_jstring：jstring → C 字符串（malloc 出来的副本）。
 *
 * 调用方负责 free()（Go 侧用 C.free）。
 */
char *cf_read_jstring(JNIEnv *env, void *obj) {
    jstring s = (jstring)obj;
    if (s == NULL) {
        return strdup("");
    }
    const char *p = (*env)->GetStringUTFChars(env, s, NULL);
    char *out = strdup(p != NULL ? p : "");
    if (p != NULL) {
        (*env)->ReleaseStringUTFChars(env, s, p);
    }
    return out;
}

/* ------------------------------------------------------------------ */
/* Go → Java 回调（定时任务通知）                                      */
/* ------------------------------------------------------------------ */

/* 保存 JavaVM：JNI 方法带的是 JNIEnv，不能跨线程用；跨线程回调要 JavaVM。 */
static JavaVM *g_java_vm = NULL;

/*
 * 缓存 ScheduleNotifier 的**全局引用**与 onEvent 方法 id。
 *
 * ⚠️ 为什么不能每次都 FindClass：
 * 从 AttachCurrentThread 挂上来的原生线程，其 ClassLoader 是**系统 ClassLoader**，
 * FindClass 只在「应用自己的类加载器」里找 —— 结果是 ClassNotFoundException，
 * 回调静默失败（通知永远没有进度）。所以在 nativeStart 那次调用里
 * （此时线程由 JVM 带着应用 ClassLoader 进入）就把 jclass 存成全局引用。
 */
static jclass g_notifier_cls = NULL;
static jmethodID g_notifier_mid = NULL;

void cf_save_java_vm(JNIEnv *env) {
    if (env == NULL) {
        return;
    }
    (*env)->GetJavaVM(env, &g_java_vm);

    if (g_notifier_cls == NULL) {
        jclass local = (*env)->FindClass(env, "com/xmwengxing/cfpilot/ScheduleNotifier");
        if (local != NULL) {
            g_notifier_cls = (jclass)(*env)->NewGlobalRef(env, local);
            (*env)->DeleteLocalRef(env, local);
        }
    }
    if (g_notifier_cls != NULL && g_notifier_mid == NULL) {
        g_notifier_mid = (*env)->GetStaticMethodID(
            env, g_notifier_cls, "onEvent", "(Ljava/lang/String;)V");
    }
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
    }
}

/*
 * cf_notify_schedule：把一行 JSON 交给 Java 的 ScheduleNotifier.onEvent(String)。
 *
 * 可能从任意 Go goroutine 线程调用：先 GetEnv，贴不上就 AttachCurrentThread。
 * 异常一律清掉，绝不让 Java 侧异常穿透回 Go。
 */
void cf_notify_schedule(const char *json) {
    if (g_java_vm == NULL || json == NULL) {
        return;
    }
    if (g_notifier_cls == NULL || g_notifier_mid == NULL) {
        return;
    }
    JNIEnv *env = NULL;
    int attached = 0;
    if ((*g_java_vm)->GetEnv(g_java_vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        if ((*g_java_vm)->AttachCurrentThread(g_java_vm, (JNIEnv **)&env, NULL) != JNI_OK) {
            return;
        }
        attached = 1;
    }
    jstring s = (*env)->NewStringUTF(env, json);
    if (s != NULL) {
        (*env)->CallStaticVoidMethod(env, g_notifier_cls, g_notifier_mid, s);
        (*env)->DeleteLocalRef(env, s);
    }
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
    }
    if (attached) {
        (*g_java_vm)->DetachCurrentThread(g_java_vm);
    }
}
