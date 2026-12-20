#include "direct_runtime.h"

#include <pthread.h>
#include <stdatomic.h>
#include <string.h>

/*
 * The configuration is immutable while the tunnel is running: start writes it
 * before HEV is started, stop joins the tunnel thread before clearing it.
 * The atomic flag publishes the immutable snapshot to session tasks.
 */
static pthread_mutex_t g_cfg_lock = PTHREAD_MUTEX_INITIALIZER;
static DirectConfig g_cfg;
static atomic_int g_cfg_valid;

static atomic_uint_fast64_t g_counters[DIRECT_COUNTER_COUNT];
static atomic_int_fast64_t g_udp_targets_active;

#define GUARD_MAX 32
static pthread_mutex_t g_guard_lock = PTHREAD_MUTEX_INITIALIZER;
static int g_guard_fds[GUARD_MAX];
static int g_guard_count;

int
direct_runtime_configure (const char *config, size_t len, char *err,
                          size_t err_len)
{
    DirectConfig cfg;
    int res;

    res = direct_config_parse (config, len, &cfg, err, err_len);
    if (res < 0)
        return -1;
    return direct_runtime_configure_struct (&cfg);
}

int
direct_runtime_configure_struct (const DirectConfig *cfg)
{
    if (!cfg)
        return -1;
    pthread_mutex_lock (&g_cfg_lock);
    g_cfg = *cfg;
    atomic_store_explicit (&g_cfg_valid, 1, memory_order_release);
    pthread_mutex_unlock (&g_cfg_lock);
    direct_runtime_counters_reset ();
    return 0;
}

void
direct_runtime_clear (void)
{
    pthread_mutex_lock (&g_cfg_lock);
    atomic_store_explicit (&g_cfg_valid, 0, memory_order_release);
    memset (&g_cfg, 0, sizeof (g_cfg));
    pthread_mutex_unlock (&g_cfg_lock);
}

int
direct_runtime_is_configured (void)
{
    return atomic_load_explicit (&g_cfg_valid, memory_order_acquire);
}

int
direct_runtime_match (int is_udp, int family, const void *addr)
{
    if (!atomic_load_explicit (&g_cfg_valid, memory_order_acquire))
        return DIRECT_ACTION_REJECT;
    return direct_config_match (&g_cfg, is_udp, family, addr);
}

const DirectConfig *
direct_runtime_config (void)
{
    return &g_cfg;
}

void
direct_runtime_counters_reset (void)
{
    for (int i = 0; i < DIRECT_COUNTER_COUNT; i++)
        atomic_store_explicit (&g_counters[i], 0, memory_order_relaxed);
    atomic_store_explicit (&g_udp_targets_active, 0, memory_order_relaxed);
}

void
direct_runtime_counters_get (DirectCounters *out)
{
    if (!out)
        return;
    out->tcp_direct = atomic_load_explicit (&g_counters[0], memory_order_relaxed);
    out->tcp_reject = atomic_load_explicit (&g_counters[1], memory_order_relaxed);
    out->tcp_connect_fail =
        atomic_load_explicit (&g_counters[2], memory_order_relaxed);
    out->tcp_bytes_up =
        atomic_load_explicit (&g_counters[3], memory_order_relaxed);
    out->tcp_bytes_down =
        atomic_load_explicit (&g_counters[4], memory_order_relaxed);
    out->udp_direct = atomic_load_explicit (&g_counters[5], memory_order_relaxed);
    out->udp_reject = atomic_load_explicit (&g_counters[6], memory_order_relaxed);
    out->udp_drop = atomic_load_explicit (&g_counters[7], memory_order_relaxed);
    out->udp_reply = atomic_load_explicit (&g_counters[8], memory_order_relaxed);
    out->udp_bytes_up =
        atomic_load_explicit (&g_counters[9], memory_order_relaxed);
    out->udp_bytes_down =
        atomic_load_explicit (&g_counters[10], memory_order_relaxed);
    out->tcp_relay_open =
        atomic_load_explicit (&g_counters[11], memory_order_relaxed);
    out->tcp_relay_open_fail =
        atomic_load_explicit (&g_counters[12], memory_order_relaxed);
    out->udp_relay_open =
        atomic_load_explicit (&g_counters[13], memory_order_relaxed);
    out->udp_relay_open_fail =
        atomic_load_explicit (&g_counters[14], memory_order_relaxed);
    out->udp_relay_eof =
        atomic_load_explicit (&g_counters[15], memory_order_relaxed);
    out->udp_targets_active =
        atomic_load_explicit (&g_udp_targets_active, memory_order_relaxed);
}

void
direct_runtime_inc (int which, uint64_t amount)
{
    if (which < 0 || which >= DIRECT_COUNTER_COUNT)
        return;
    atomic_fetch_add_explicit (&g_counters[which], amount, memory_order_relaxed);
}

void
direct_runtime_udp_target_add (int delta)
{
    atomic_fetch_add_explicit (&g_udp_targets_active, delta,
                               memory_order_relaxed);
}

int
direct_guard_mark_excluded (int fd)
{
    int i;

    if (fd < 0)
        return -1;
    pthread_mutex_lock (&g_guard_lock);
    for (i = 0; i < g_guard_count; i++) {
        if (g_guard_fds[i] == fd) {
            pthread_mutex_unlock (&g_guard_lock);
            return 0;
        }
    }
    if (g_guard_count >= GUARD_MAX) {
        pthread_mutex_unlock (&g_guard_lock);
        return -1;
    }
    g_guard_fds[g_guard_count++] = fd;
    pthread_mutex_unlock (&g_guard_lock);
    return 0;
}

void
direct_guard_clear_excluded (int fd)
{
    int i;

    pthread_mutex_lock (&g_guard_lock);
    for (i = 0; i < g_guard_count; i++) {
        if (g_guard_fds[i] == fd) {
            g_guard_fds[i] = g_guard_fds[g_guard_count - 1];
            g_guard_count--;
            break;
        }
    }
    pthread_mutex_unlock (&g_guard_lock);
}

int
direct_guard_is_excluded (int fd)
{
    int i;
    int found = 0;

    if (fd < 0)
        return 0;
    pthread_mutex_lock (&g_guard_lock);
    for (i = 0; i < g_guard_count; i++) {
        if (g_guard_fds[i] == fd) {
            found = 1;
            break;
        }
    }
    pthread_mutex_unlock (&g_guard_lock);
    return found;
}

void
direct_guard_clear_all (void)
{
    pthread_mutex_lock (&g_guard_lock);
    g_guard_count = 0;
    pthread_mutex_unlock (&g_guard_lock);
}
