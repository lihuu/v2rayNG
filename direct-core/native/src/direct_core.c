#include "direct_core.h"
#include "direct_config.h"
#include "direct_hev.h"
#include "direct_runtime.h"

#include "direct_relay.h"
#include <stdlib.h>
#include <errno.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdio.h>
#include <string.h>
#include <time.h>

#include "hev-main.h"
#include "hev-socks5-tunnel.h"

typedef struct
{
    pthread_t thread;
    int thread_joinable;
    int ready;
    int done;
    int exit_code;
    int tun_fd;
    DirectConfig cfg;
    int tcp_rw_timeout_ms;
    int udp_rw_timeout_ms;
    int udp_new_timeout_ms;
} DirectWorker;

static pthread_mutex_t g_op_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_cond = PTHREAD_COND_INITIALIZER;
static DirectWorker g_worker;
static atomic_int g_running;
static atomic_int g_diag_enabled;
static char g_last_error[256];

static void
set_last_error (const char *fmt, ...)
{
    va_list ap;

    va_start (ap, fmt);
    vsnprintf (g_last_error, sizeof (g_last_error), fmt, ap);
    va_end (ap);
}

void
direct_core_last_error (char *err, size_t err_len)
{
    if (!err || err_len == 0)
        return;
    pthread_mutex_lock (&g_lock);
    snprintf (err, err_len, "%s", g_last_error);
    pthread_mutex_unlock (&g_lock);
}

void
direct_core_set_error (const char *msg)
{
    pthread_mutex_lock (&g_lock);
    snprintf (g_last_error, sizeof (g_last_error), "%s", msg ? msg : "");
    pthread_mutex_unlock (&g_lock);
}

int
direct_core_validate_config (const char *config, size_t len, char *err,
                             size_t err_len)
{
    DirectConfig cfg;

    return direct_config_parse (config, len, &cfg, err, err_len);
}

void
direct_core_notify_ready (void)
{
    pthread_mutex_lock (&g_lock);
    g_worker.ready = 1;
    atomic_store_explicit (&g_running, 1, memory_order_release);
    pthread_cond_broadcast (&g_cond);
    pthread_mutex_unlock (&g_lock);
}

static void *
worker_entry (void *data)
{
    DirectWorker *w = data;
    int res;

    res = direct_hev_main_with_timeouts (
        &w->cfg, w->tun_fd, w->tcp_rw_timeout_ms, w->udp_rw_timeout_ms,
        w->udp_new_timeout_ms);

    pthread_mutex_lock (&g_lock);
    w->exit_code = res;
    w->done = 1;
    atomic_store_explicit (&g_running, 0, memory_order_release);
    if (!w->ready && res < 0)
        set_last_error ("tunnel startup failed (code %d)", res);
    pthread_cond_broadcast (&g_cond);
    pthread_mutex_unlock (&g_lock);
    return NULL;
}

static int
start_with_cfg (const DirectConfig *cfg, int tun_fd, char *err,
                size_t err_len)
{
    struct timespec deadline;
    pthread_t old;
    int res;

    if (err && err_len)
        err[0] = '\0';
    if (tun_fd < 0) {
        snprintf (err, err_len, "invalid tun fd %d", tun_fd);
        return -1;
    }

    pthread_mutex_lock (&g_lock);
    if (g_worker.thread_joinable) {
        if (!g_worker.done) {
            pthread_mutex_unlock (&g_lock);
            snprintf (err, err_len, "direct core already running");
            return -1;
        }
        old = g_worker.thread;
        g_worker.thread_joinable = 0;
        pthread_mutex_unlock (&g_lock);
        pthread_join (old, NULL);
        pthread_mutex_lock (&g_lock);
    }

    if (direct_runtime_configure_struct (cfg) < 0) {
        pthread_mutex_unlock (&g_lock);
        snprintf (err, err_len, "failed to install configuration");
        return -1;
    }

    memset (&g_worker, 0, sizeof (g_worker));
    g_worker.cfg = *cfg;
    g_worker.tun_fd = tun_fd;
    g_worker.tcp_rw_timeout_ms = 300000;
    g_worker.udp_rw_timeout_ms = 60000;
    g_worker.udp_new_timeout_ms = 10000;
    g_worker.exit_code = -1;
    g_last_error[0] = '\0';
    atomic_store_explicit (&g_running, 0, memory_order_release);

    res = pthread_create (&g_worker.thread, NULL, worker_entry, &g_worker);
    if (res != 0) {
        pthread_mutex_unlock (&g_lock);
        snprintf (err, err_len, "pthread_create failed: %s", strerror (res));
        return -1;
    }
    g_worker.thread_joinable = 1;

    clock_gettime (CLOCK_REALTIME, &deadline);
    deadline.tv_sec += 5;
    while (!g_worker.ready && !g_worker.done) {
        res = pthread_cond_timedwait (&g_cond, &g_lock, &deadline);
        if (res == ETIMEDOUT)
            break;
    }
    if (g_worker.ready) {
        pthread_mutex_unlock (&g_lock);
        return 0;
    }

    {
        int done = g_worker.done;
        int code = g_worker.exit_code;
        char detail[sizeof (g_last_error)];

        snprintf (detail, sizeof (detail), "%s", g_last_error);
        g_worker.thread_joinable = 0;
        old = g_worker.thread;
        pthread_mutex_unlock (&g_lock);
        if (!done) {
            hev_socks5_tunnel_quit ();
            pthread_join (old, NULL);
        } else {
            pthread_join (old, NULL);
        }
        if (detail[0])
            snprintf (err, err_len, "%s", detail);
        else
            snprintf (err, err_len, "tunnel startup failed (code %d)", code);
        return -1;
    }
}

int
direct_core_start (const char *config, size_t len, int tun_fd, char *err,
                   size_t err_len)
{
    DirectConfig cfg;
    int res;

    if (err && err_len)
        err[0] = '\0';
    if (direct_config_parse (config, len, &cfg, err, err_len) < 0)
        return -1;
    pthread_mutex_lock (&g_op_lock);
    if (direct_relay_active ()) {
        snprintf (err, err_len, "stop v2 engine before starting Direct");
        res = -1;
    } else {
        res = start_with_cfg (&cfg, tun_fd, err, err_len);
    }
    pthread_mutex_unlock (&g_op_lock);
    return res;
}

int
direct_core_start_file (const char *path, int tun_fd, char *err,
                        size_t err_len)
{
    DirectConfig cfg;
    int res;

    if (err && err_len)
        err[0] = '\0';
    if (direct_config_load_file (path, &cfg, err, err_len) < 0)
        return -1;
    pthread_mutex_lock (&g_op_lock);
    if (direct_relay_active ()) {
        snprintf (err, err_len, "stop v2 engine before starting Direct");
        res = -1;
    } else {
        res = start_with_cfg (&cfg, tun_fd, err, err_len);
    }
    pthread_mutex_unlock (&g_op_lock);
    return res;
}

int
direct_core_start_engine (const char *json, int tun_fd, char *err, size_t err_len)
{
    int res = -1;
    DirectConfig cfg;
    char *plan;

    if (!json || tun_fd < 0 || !direct_guard_is_excluded (tun_fd)) {
        snprintf (err, err_len, "missing config or unregistered TUN");
        return -1;
    }
    plan = calloc (DIRECT_CONFIG_MAX_BYTES, 1);
    if (!plan) {
        snprintf (err, err_len, "cannot allocate routing plan");
        return -1;
    }
    pthread_mutex_lock (&g_op_lock);
    if (g_worker.thread_joinable || direct_relay_active ()) {
        snprintf (err, err_len, "stop the current tunnel first");
        goto out;
    }
    int status = direct_relay_begin (json, plan, DIRECT_CONFIG_MAX_BYTES);
    if (status) {
        snprintf (err, err_len, "%s", status == -2 ? "invalid v2 configuration or engine startup failed"
                                                   : "v2 engine unavailable");
        goto out;
    }
    if (direct_config_parse (plan, strnlen (plan, DIRECT_CONFIG_MAX_BYTES),
                             &cfg, err, err_len) == 0)
        res = start_with_cfg (&cfg, tun_fd, err, err_len);
    if (res != 0)
        direct_relay_end ();
out:
    pthread_mutex_unlock (&g_op_lock);
    free (plan);
    return res;
}

int
direct_core_stop (void)
{
    pthread_t old;
    int need_join = 0;

    pthread_mutex_lock (&g_op_lock);
    pthread_mutex_lock (&g_lock);
    if (g_worker.thread_joinable) {
        old = g_worker.thread;
        need_join = 1;
        g_worker.thread_joinable = 0;
    }
    pthread_mutex_unlock (&g_lock);
    if (!need_join) {
        direct_runtime_clear ();
        pthread_mutex_unlock (&g_op_lock);
        return 0;
    }

    if (atomic_load_explicit (&g_running, memory_order_acquire))
        hev_socks5_tunnel_quit ();
    pthread_join (old, NULL);
    pthread_mutex_lock (&g_lock);
    g_worker.done = 1;
    g_worker.ready = 0;
    atomic_store_explicit (&g_running, 0, memory_order_release);
    pthread_mutex_unlock (&g_lock);
    direct_relay_end ();
    direct_runtime_clear ();
    pthread_mutex_unlock (&g_op_lock);
    return 0;
}

int
direct_core_is_running (void)
{
    return atomic_load_explicit (&g_running, memory_order_acquire);
}

int
direct_core_preflight (const char *json, char *out, size_t out_len)
{
    if (!json || !out || out_len == 0 || out_len > 0x7fffffffU)
        return -1;
    out[0] = '\0';
    return direct_relay_preflight (json, out, (int)out_len);
}

int
direct_core_explain (const char *json, const char *host, const char *network,
                     int port, char *out, size_t out_len)
{
    if (!json || !host || !network || !out || out_len == 0 ||
        out_len > 0x7fffffffU)
        return -1;
    out[0] = '\0';
    return direct_relay_explain (json, host, network, port, out,
                                  (int)out_len);
}

int
direct_core_set_diagnostics_enabled (int enabled)
{
    atomic_store_explicit (&g_diag_enabled, enabled ? 1 : 0,
                           memory_order_release);
    direct_relay_diagnostics_set (enabled ? 1 : 0);
    return 0;
}

int
direct_core_get_diagnostics (char *buf, size_t len)
{
    size_t tx_packets = 0, tx_bytes = 0, rx_packets = 0, rx_bytes = 0;
    DirectCounters c;
    char gobuf[4096];
    size_t used;
    int n;

    if (!buf || len == 0)
        return -1;
    buf[0] = '\0';
    if (!atomic_load_explicit (&g_diag_enabled, memory_order_acquire))
        return 0;
    memset (&c, 0, sizeof (c));
    hev_socks5_tunnel_stats (&tx_packets, &tx_bytes, &rx_packets, &rx_bytes);
    direct_runtime_counters_get (&c);
    n = snprintf (
        buf, len,
        "tun_in_packets=%zu tun_in_bytes=%zu tun_out_packets=%zu "
        "tun_out_bytes=%zu tcp_direct=%llu tcp_reject=%llu "
        "tcp_connect_fail=%llu tcp_relay_open=%llu tcp_relay_open_fail=%llu "
        "tcp_bytes_up=%llu tcp_bytes_down=%llu udp_direct=%llu "
        "udp_reject=%llu udp_drop=%llu udp_reply=%llu udp_relay_open=%llu "
        "udp_relay_open_fail=%llu udp_relay_eof=%llu udp_bytes_up=%llu "
        "udp_bytes_down=%llu udp_targets_active=%lld",
        tx_packets, tx_bytes, rx_packets, rx_bytes,
        (unsigned long long)c.tcp_direct,
        (unsigned long long)c.tcp_reject,
        (unsigned long long)c.tcp_connect_fail,
        (unsigned long long)c.tcp_relay_open,
        (unsigned long long)c.tcp_relay_open_fail,
        (unsigned long long)c.tcp_bytes_up,
        (unsigned long long)c.tcp_bytes_down,
        (unsigned long long)c.udp_direct,
        (unsigned long long)c.udp_reject,
        (unsigned long long)c.udp_drop,
        (unsigned long long)c.udp_reply,
        (unsigned long long)c.udp_relay_open,
        (unsigned long long)c.udp_relay_open_fail,
        (unsigned long long)c.udp_relay_eof,
        (unsigned long long)c.udp_bytes_up,
        (unsigned long long)c.udp_bytes_down,
        (long long)c.udp_targets_active);
    if (n < 0 || (size_t)n >= len) {
        buf[0] = '\0';
        return -1;
    }
    gobuf[0] = '\0';
    if (direct_relay_diagnostics_get (gobuf, (int)sizeof (gobuf)) == 0 &&
        gobuf[0]) {
        used = (size_t)n;
        if (used + 2 >= len)
            return -1;
        n = snprintf (buf + used, len - used, " %s", gobuf);
        if (n < 0 || used + (size_t)n >= len) {
            buf[0] = '\0';
            return -1;
        }
    }
    return 0;
}

void
direct_core_get_stats (int64_t out[DIRECT_CORE_STATS_COUNT])
{
    size_t tx_packets = 0, tx_bytes = 0, rx_packets = 0, rx_bytes = 0;
    DirectCounters c;

    if (!out)
        return;
    memset (&c, 0, sizeof (c));
    hev_socks5_tunnel_stats (&tx_packets, &tx_bytes, &rx_packets, &rx_bytes);
    direct_runtime_counters_get (&c);
    out[0] = (int64_t)tx_packets;
    out[1] = (int64_t)tx_bytes;
    out[2] = (int64_t)rx_packets;
    out[3] = (int64_t)rx_bytes;
    out[4] = (int64_t)c.tcp_direct;
    out[5] = (int64_t)c.tcp_reject;
    out[6] = (int64_t)c.tcp_connect_fail;
    out[7] = (int64_t)c.tcp_bytes_up;
    out[8] = (int64_t)c.tcp_bytes_down;
    out[9] = (int64_t)c.udp_direct;
    out[10] = (int64_t)c.udp_reject;
    out[11] = (int64_t)c.udp_drop;
    out[12] = (int64_t)c.udp_reply;
    out[13] = (int64_t)c.udp_bytes_up;
    out[14] = (int64_t)c.udp_bytes_down;
    out[15] = (int64_t)c.udp_targets_active;
}

int
direct_core_run_inline (const char *config, size_t len, int tun_fd,
                        int tcp_rw_timeout_ms, int udp_rw_timeout_ms,
                        int udp_new_timeout_ms, char *err, size_t err_len)
{
    DirectConfig cfg;
    int res;

    if (err && err_len)
        err[0] = '\0';
    res = direct_config_parse (config, len, &cfg, err, err_len);
    if (res < 0)
        return -1;
    if (direct_runtime_configure_struct (&cfg) < 0) {
        if (err && err_len)
            snprintf (err, err_len, "failed to install configuration");
        return -1;
    }
    res = direct_hev_main_with_timeouts (&cfg, tun_fd, tcp_rw_timeout_ms,
                                         udp_rw_timeout_ms,
                                         udp_new_timeout_ms);
    if (res < 0 && err && err_len)
        snprintf (err, err_len, "tunnel main failed (code %d)", res);
    return res;
}
