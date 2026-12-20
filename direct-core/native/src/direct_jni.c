#if defined(__ANDROID__) || defined(ANDROID)

#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include "direct_config.h"
#include "direct_core.h"
#include "direct_runtime.h"

#define DIRECT_CORE_CLASS "com/v2ray/ang/directcore/DirectCore"

static jboolean
native_start (JNIEnv *env, jclass clazz, jstring jconfig, jint tun_fd)
{
    const char *config;
    jsize len;
    char err[256];
    int res;

    (void)clazz;
    if (!direct_guard_is_excluded (tun_fd)) {
        direct_core_set_error (
            "tun fd is not registered as self-excluded/allowlisted");
        return JNI_FALSE;
    }
    if (!jconfig) {
        direct_core_set_error ("null configuration");
        return JNI_FALSE;
    }
    config = (*env)->GetStringUTFChars (env, jconfig, NULL);
    if (!config)
        return JNI_FALSE;
    len = (*env)->GetStringUTFLength (env, jconfig);
    res = direct_core_start (config, (size_t)len, (int)tun_fd, err,
                             sizeof (err));
    (*env)->ReleaseStringUTFChars (env, jconfig, config);
    if (res < 0) {
        direct_core_set_error (err);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

static jboolean
native_start_engine (JNIEnv *env, jclass clazz, jstring config, jint fd)
{
    char err[256] = { 0 };
    (void)clazz;
    if (!config || (*env)->GetStringLength (env, config) > 1048576) {
        direct_core_set_error ("invalid v2 config size");
        return JNI_FALSE;
    }
    const char *json = (*env)->GetStringUTFChars (env, config, NULL);
    if (!json)
        return JNI_FALSE;
    int res = direct_core_start_engine (json, fd, err, sizeof (err));
    (*env)->ReleaseStringUTFChars (env, config, json);
    if (res != 0)
        direct_core_set_error (err);
    return res == 0 ? JNI_TRUE : JNI_FALSE;
}

static jboolean
native_start_file (JNIEnv *env, jclass clazz, jstring jpath, jint tun_fd)
{
    const char *path;
    char err[256];
    int res;

    (void)clazz;
    if (!direct_guard_is_excluded (tun_fd)) {
        direct_core_set_error (
            "tun fd is not registered as self-excluded/allowlisted");
        return JNI_FALSE;
    }
    if (!jpath) {
        direct_core_set_error ("null configuration path");
        return JNI_FALSE;
    }
    path = (*env)->GetStringUTFChars (env, jpath, NULL);
    if (!path)
        return JNI_FALSE;
    res = direct_core_start_file (path, (int)tun_fd, err, sizeof (err));
    (*env)->ReleaseStringUTFChars (env, jpath, path);
    if (res < 0) {
        direct_core_set_error (err);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

static jboolean
native_stop (JNIEnv *env, jclass clazz)
{
    (void)env;
    (void)clazz;
    return direct_core_stop () == 0 ? JNI_TRUE : JNI_FALSE;
}

static jboolean
native_is_running (JNIEnv *env, jclass clazz)
{
    (void)env;
    (void)clazz;
    return direct_core_is_running () ? JNI_TRUE : JNI_FALSE;
}

static jlongArray
native_get_stats (JNIEnv *env, jclass clazz)
{
    int64_t stats[DIRECT_CORE_STATS_COUNT];
    jlongArray out;
    jlong values[DIRECT_CORE_STATS_COUNT];

    (void)clazz;
    memset (stats, 0, sizeof (stats));
    direct_core_get_stats (stats);
    for (int i = 0; i < DIRECT_CORE_STATS_COUNT; i++)
        values[i] = (jlong)stats[i];
    out = (*env)->NewLongArray (env, DIRECT_CORE_STATS_COUNT);
    if (!out)
        return NULL;
    (*env)->SetLongArrayRegion (env, out, 0, DIRECT_CORE_STATS_COUNT, values);
    return out;
}

static void
native_set_diagnostics_enabled (JNIEnv *env, jclass clazz, jboolean enabled)
{
    (void)env;
    (void)clazz;
    direct_core_set_diagnostics_enabled (enabled ? 1 : 0);
}

static jstring
native_get_diagnostics (JNIEnv *env, jclass clazz)
{
    char buf[4096];

    (void)clazz;
    buf[0] = '\0';
    if (direct_core_get_diagnostics (buf, sizeof (buf)) != 0)
        buf[0] = '\0';
    return (*env)->NewStringUTF (env, buf);
}

static jstring
native_validate_config (JNIEnv *env, jclass clazz, jstring jconfig)
{
    const char *config;
    jsize len;
    char err[256];
    int res;

    (void)clazz;
    if (!jconfig) {
        return (*env)->NewStringUTF (env, "null configuration");
    }
    config = (*env)->GetStringUTFChars (env, jconfig, NULL);
    if (!config)
        return NULL;
    len = (*env)->GetStringUTFLength (env, jconfig);
    res = direct_core_validate_config (config, (size_t)len, err, sizeof (err));
    (*env)->ReleaseStringUTFChars (env, jconfig, config);
    if (res == 0)
        return NULL;
    return (*env)->NewStringUTF (env, err[0] ? err : "invalid configuration");
}

static jstring
native_last_error (JNIEnv *env, jclass clazz)
{
    char err[256];

    (void)clazz;
    direct_core_last_error (err, sizeof (err));
    return (*env)->NewStringUTF (env, err);
}

static jboolean
native_mark_excluded (JNIEnv *env, jclass clazz, jint fd)
{
    (void)env;
    (void)clazz;
    return direct_guard_mark_excluded ((int)fd) == 0 ? JNI_TRUE : JNI_FALSE;
}

static void
native_clear_excluded (JNIEnv *env, jclass clazz, jint fd)
{
    (void)env;
    (void)clazz;
    direct_guard_clear_excluded ((int)fd);
}

static jboolean
native_is_excluded (JNIEnv *env, jclass clazz, jint fd)
{
    (void)env;
    (void)clazz;
    return direct_guard_is_excluded ((int)fd) ? JNI_TRUE : JNI_FALSE;
}

static JNINativeMethod g_methods[] = {
    { "nativeStart", "(Ljava/lang/String;I)Z", (void *)native_start },
    { "nativeStartEngine", "(Ljava/lang/String;I)Z", (void *)native_start_engine },
    { "nativeStartFile", "(Ljava/lang/String;I)Z", (void *)native_start_file },
    { "nativeStop", "()Z", (void *)native_stop },
    { "nativeIsRunning", "()Z", (void *)native_is_running },
    { "nativeGetStats", "()[J", (void *)native_get_stats },
    { "nativeSetDiagnosticsEnabled", "(Z)V",
      (void *)native_set_diagnostics_enabled },
    { "nativeGetDiagnostics", "()Ljava/lang/String;",
      (void *)native_get_diagnostics },
    { "nativeValidateConfig", "(Ljava/lang/String;)Ljava/lang/String;",
      (void *)native_validate_config },
    { "nativeLastError", "()Ljava/lang/String;", (void *)native_last_error },
    { "nativeMarkTunFdExcluded", "(I)Z", (void *)native_mark_excluded },
    { "nativeClearTunFdExcluded", "(I)V", (void *)native_clear_excluded },
    { "nativeIsTunFdExcluded", "(I)Z", (void *)native_is_excluded },
};

jint
JNI_OnLoad (JavaVM *vm, void *reserved)
{
    JNIEnv *env = NULL;
    jclass klass;
    jint res;

    (void)reserved;
    if ((*vm)->GetEnv (vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK)
        return JNI_ERR;
    klass = (*env)->FindClass (env, DIRECT_CORE_CLASS);
    if (!klass)
        return JNI_ERR;
    res = (*env)->RegisterNatives (env, klass, g_methods,
                                   (jint)(sizeof (g_methods) /
                                          sizeof (g_methods[0])));
    (*env)->DeleteLocalRef (env, klass);
    if (res < 0)
        return JNI_ERR;
    return JNI_VERSION_1_6;
}

#endif /* ANDROID */
