#if defined(__ANDROID__) || defined(ANDROID)

#include <jni.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "direct_config.h"
#include "direct_core.h"
#include "direct_runtime.h"
#include "direct_relay.h"

#define DIRECT_CORE_CLASS "com/v2ray/ang/directcore/DirectCore"
#define DIRECT_JNI_MAX_CONFIG_BYTES (1024 * 1024)
#define DIRECT_JNI_MAX_RESULT_BYTES 65536
#define DIRECT_JNI_MAX_TEXT_BYTES 1024

static jstring
error_json (JNIEnv *env, const char *message)
{
    char buf[512];
    const char *safe = (message && message[0]) ? message : "operation failed";

    snprintf (buf, sizeof (buf),
              "{\"ok\":false,\"status\":\"error\",\"error\":\"%s\"}", safe);
    return (*env)->NewStringUTF (env, buf);
}

static jstring
last_error_json (JNIEnv *env)
{
    char err[256];

    direct_core_last_error (err, sizeof (err));
    return error_json (env, err[0] ? err : "operation failed");
}

static int
byte_array_to_json (JNIEnv *env, jbyteArray array, char **out)
{
    jsize len;
    jbyte *bytes;
    char *buf;

    *out = NULL;
    if (!array) {
        direct_core_set_error ("invalid v2 config size");
        return -1;
    }
    len = (*env)->GetArrayLength (env, array);
    if (len < 0 || len > DIRECT_JNI_MAX_CONFIG_BYTES) {
        direct_core_set_error ("invalid v2 config size");
        return -1;
    }
    if (len == 0) {
        buf = (char *)malloc (1);
        if (!buf) {
            direct_core_set_error ("cannot allocate configuration");
            return -1;
        }
        buf[0] = '\0';
        *out = buf;
        return 0;
    }
    bytes = (*env)->GetByteArrayElements (env, array, NULL);
    if (!bytes) {
        direct_core_set_error ("invalid v2 config encoding");
        return -1;
    }
    if (memchr (bytes, 0, (size_t)len) != NULL) {
        (*env)->ReleaseByteArrayElements (env, array, bytes, JNI_ABORT);
        direct_core_set_error ("invalid v2 config encoding");
        return -1;
    }
    buf = (char *)malloc ((size_t)len + 1);
    if (!buf) {
        (*env)->ReleaseByteArrayElements (env, array, bytes, JNI_ABORT);
        direct_core_set_error ("cannot allocate configuration");
        return -1;
    }
    memcpy (buf, bytes, (size_t)len);
    buf[len] = '\0';
    (*env)->ReleaseByteArrayElements (env, array, bytes, JNI_ABORT);
    *out = buf;
    return 0;
}

static int
jstring_to_utf8 (JNIEnv *env, jstring str, size_t max_bytes, char **out)
{
    const jchar *chars;
    jsize n;
    size_t cap, pos = 0, i;
    char *buf;
    int ok = 1;

    *out = NULL;
    if (!str) {
        direct_core_set_error ("invalid argument");
        return -1;
    }
    n = (*env)->GetStringLength (env, str);
    if (n < 0 || (size_t)n > max_bytes) {
        direct_core_set_error ("invalid argument size");
        return -1;
    }
    chars = (*env)->GetStringChars (env, str, NULL);
    if (!chars) {
        direct_core_set_error ("invalid argument");
        return -1;
    }
    cap = (size_t)n * 4 + 1;
    buf = (char *)malloc (cap);
    if (!buf) {
        (*env)->ReleaseStringChars (env, str, chars);
        direct_core_set_error ("cannot allocate argument");
        return -1;
    }
    for (i = 0; i < (size_t)n; i++) {
        uint32_t cp = chars[i];
        size_t need;
        if (cp >= 0xD800 && cp <= 0xDBFF) {
            if (i + 1 >= (size_t)n) {
                ok = 0;
                break;
            }
            uint32_t lo = chars[++i];
            if (lo < 0xDC00 || lo > 0xDFFF) {
                ok = 0;
                break;
            }
            cp = 0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00);
        } else if (cp >= 0xDC00 && cp <= 0xDFFF) {
            ok = 0;
            break;
        }
        if (cp <= 0x7F)
            need = 1;
        else if (cp <= 0x7FF)
            need = 2;
        else if (cp <= 0xFFFF)
            need = 3;
        else
            need = 4;
        if (pos + need > max_bytes) {
            ok = 0;
            break;
        }
        if (need == 1) {
            buf[pos++] = (char)cp;
        } else if (need == 2) {
            buf[pos++] = (char)(0xC0 | (cp >> 6));
            buf[pos++] = (char)(0x80 | (cp & 0x3F));
        } else if (need == 3) {
            buf[pos++] = (char)(0xE0 | (cp >> 12));
            buf[pos++] = (char)(0x80 | ((cp >> 6) & 0x3F));
            buf[pos++] = (char)(0x80 | (cp & 0x3F));
        } else {
            buf[pos++] = (char)(0xF0 | (cp >> 18));
            buf[pos++] = (char)(0x80 | ((cp >> 12) & 0x3F));
            buf[pos++] = (char)(0x80 | ((cp >> 6) & 0x3F));
            buf[pos++] = (char)(0x80 | (cp & 0x3F));
        }
    }
    (*env)->ReleaseStringChars (env, str, chars);
    if (!ok) {
        free (buf);
        direct_core_set_error ("invalid argument encoding");
        return -1;
    }
    buf[pos] = '\0';
    *out = buf;
    return 0;
}

static jstring
new_string_utf8 (JNIEnv *env, const char *text)
{
    size_t len, i = 0, units = 0, u = 0;
    jchar *buf;
    jstring result;

    if (!text)
        text = "";
    len = strlen (text);
    while (i < len) {
        unsigned char c = (unsigned char)text[i];
        uint32_t cp;
        size_t need;
        if (c < 0x80) {
            cp = c;
            need = 1;
        } else if (c >= 0xC2 && c <= 0xDF) {
            if (i + 1 >= len || ((unsigned char)text[i + 1] & 0xC0) != 0x80)
                return error_json (env, "result encoding failed");
            cp = ((uint32_t)(c & 0x1F) << 6) |
                 ((unsigned char)text[i + 1] & 0x3F);
            need = 2;
        } else if (c >= 0xE0 && c <= 0xEF) {
            if (i + 2 >= len || ((unsigned char)text[i + 1] & 0xC0) != 0x80 ||
                ((unsigned char)text[i + 2] & 0xC0) != 0x80)
                return error_json (env, "result encoding failed");
            cp = ((uint32_t)(c & 0x0F) << 12) |
                 ((uint32_t)((unsigned char)text[i + 1] & 0x3F) << 6) |
                 ((unsigned char)text[i + 2] & 0x3F);
            if (cp < 0x800 || (cp >= 0xD800 && cp <= 0xDFFF))
                return error_json (env, "result encoding failed");
            need = 3;
        } else if (c >= 0xF0 && c <= 0xF4) {
            if (i + 3 >= len || ((unsigned char)text[i + 1] & 0xC0) != 0x80 ||
                ((unsigned char)text[i + 2] & 0xC0) != 0x80 ||
                ((unsigned char)text[i + 3] & 0xC0) != 0x80)
                return error_json (env, "result encoding failed");
            cp = ((uint32_t)(c & 0x07) << 18) |
                 ((uint32_t)((unsigned char)text[i + 1] & 0x3F) << 12) |
                 ((uint32_t)((unsigned char)text[i + 2] & 0x3F) << 6) |
                 ((unsigned char)text[i + 3] & 0x3F);
            if (cp < 0x10000 || cp > 0x10FFFF)
                return error_json (env, "result encoding failed");
            need = 4;
        } else {
            return error_json (env, "result encoding failed");
        }
        units += cp > 0xFFFF ? 2 : 1;
        i += need;
    }
    if (units > 0x7fffffffU)
        return error_json (env, "result encoding failed");
    buf = units ? (jchar *)malloc (units * sizeof (jchar)) : NULL;
    if (units && !buf)
        return error_json (env, "cannot allocate result");
    i = 0;
    while (i < len) {
        unsigned char c = (unsigned char)text[i];
        uint32_t cp;
        size_t need;
        if (c < 0x80) {
            cp = c;
            need = 1;
        } else if (c <= 0xDF) {
            cp = ((uint32_t)(c & 0x1F) << 6) |
                 ((unsigned char)text[i + 1] & 0x3F);
            need = 2;
        } else if (c <= 0xEF) {
            cp = ((uint32_t)(c & 0x0F) << 12) |
                 ((uint32_t)((unsigned char)text[i + 1] & 0x3F) << 6) |
                 ((unsigned char)text[i + 2] & 0x3F);
            need = 3;
        } else {
            cp = ((uint32_t)(c & 0x07) << 18) |
                 ((uint32_t)((unsigned char)text[i + 1] & 0x3F) << 12) |
                 ((uint32_t)((unsigned char)text[i + 2] & 0x3F) << 6) |
                 ((unsigned char)text[i + 3] & 0x3F);
            need = 4;
        }
        if (cp > 0xFFFF) {
            cp -= 0x10000;
            buf[u++] = (jchar)(0xD800 + (cp >> 10));
            buf[u++] = (jchar)(0xDC00 + (cp & 0x3FF));
        } else {
            buf[u++] = (jchar)cp;
        }
        i += need;
    }
    result = (*env)->NewString (env, buf, (jsize)units);
    free (buf);
    return result;
}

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
native_start_engine (JNIEnv *env, jclass clazz, jbyteArray config, jint fd)
{
    char err[256] = { 0 };
    char *json = NULL;
    int res;

    (void)clazz;
    if (byte_array_to_json (env, config, &json) != 0)
        return JNI_FALSE;
    res = direct_core_start_engine (json, fd, err, sizeof (err));
    free (json);
    if (res != 0)
        direct_core_set_error (err[0] ? err
                                     : "invalid v2 configuration or engine "
                                       "startup failed");
    return res == 0 ? JNI_TRUE : JNI_FALSE;
}

static jstring
native_preflight (JNIEnv *env, jclass clazz, jbyteArray config)
{
    char *json = NULL;
    char *out;
    int res;
    jstring result;

    (void)clazz;
    if (byte_array_to_json (env, config, &json) != 0)
        return last_error_json (env);
    out = (char *)malloc (DIRECT_JNI_MAX_RESULT_BYTES);
    if (!out) {
        free (json);
        direct_core_set_error ("cannot allocate result");
        return last_error_json (env);
    }
    out[0] = '\0';
    res = direct_core_preflight (json, out, DIRECT_JNI_MAX_RESULT_BYTES);
    free (json);
    if (res != 0)
        result = error_json (env, "preflight unavailable");
    else
        result = new_string_utf8 (env, out);
    free (out);
    return result;
}

static jstring
native_explain (JNIEnv *env, jclass clazz, jbyteArray config, jstring host,
                jint port, jstring network)
{
    char *json = NULL;
    char *host_utf8 = NULL;
    char *network_utf8 = NULL;
    char *out = NULL;
    int res;
    jstring result;

    (void)clazz;
    if (byte_array_to_json (env, config, &json) != 0)
        return last_error_json (env);
    if (jstring_to_utf8 (env, host, DIRECT_JNI_MAX_TEXT_BYTES, &host_utf8) !=
            0 ||
        jstring_to_utf8 (env, network, 32, &network_utf8) != 0) {
        jstring errj = last_error_json (env);
        free (json);
        free (host_utf8);
        free (network_utf8);
        return errj;
    }
    out = (char *)malloc (DIRECT_JNI_MAX_RESULT_BYTES);
    if (!out) {
        direct_core_set_error ("cannot allocate result");
        result = last_error_json (env);
    } else {
        out[0] = '\0';
        res = direct_core_explain (json, host_utf8, network_utf8, (int)port,
                                   out, DIRECT_JNI_MAX_RESULT_BYTES);
        if (res != 0)
            result = error_json (env, "explain unavailable");
        else
            result = new_string_utf8 (env, out);
    }
    free (json);
    free (host_utf8);
    free (network_utf8);
    free (out);
    return result;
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
native_prepare_reload (JNIEnv *env, jclass clazz, jboolean enabled)
{
    (void)env;
    (void)clazz;
    return direct_relay_prepare_reload (enabled ? 1 : 0) == 0 ? JNI_TRUE : JNI_FALSE;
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
    { "nativeStartEngine", "([BI)Z", (void *)native_start_engine },
    { "nativeStartFile", "(Ljava/lang/String;I)Z", (void *)native_start_file },
    { "nativeStop", "()Z", (void *)native_stop },
    { "nativePrepareReload", "(Z)Z", (void *)native_prepare_reload },
    { "nativeIsRunning", "()Z", (void *)native_is_running },
    { "nativeGetStats", "()[J", (void *)native_get_stats },
    { "nativeSetDiagnosticsEnabled", "(Z)V",
      (void *)native_set_diagnostics_enabled },
    { "nativeGetDiagnostics", "()Ljava/lang/String;",
      (void *)native_get_diagnostics },
    { "nativeValidateConfig", "(Ljava/lang/String;)Ljava/lang/String;",
      (void *)native_validate_config },
    { "nativePreflight", "([B)Ljava/lang/String;", (void *)native_preflight },
    { "nativeExplain",
      "([BLjava/lang/String;ILjava/lang/String;)Ljava/lang/String;",
      (void *)native_explain },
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
