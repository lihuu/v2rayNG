#ifndef DIRECT_RUNTIME_H
#define DIRECT_RUNTIME_H

#include "direct_config.h"

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct
{
    uint64_t tcp_direct;
    uint64_t tcp_reject;
    uint64_t tcp_connect_fail;
    uint64_t tcp_bytes_up;
    uint64_t tcp_bytes_down;
    uint64_t udp_direct;
    uint64_t udp_reject;
    uint64_t udp_drop;
    uint64_t udp_reply;
    uint64_t udp_bytes_up;
    uint64_t udp_bytes_down;
    uint64_t tcp_relay_open;
    uint64_t tcp_relay_open_fail;
    uint64_t udp_relay_open;
    uint64_t udp_relay_open_fail;
    uint64_t udp_relay_eof;
    int64_t udp_targets_active;
} DirectCounters;

int direct_runtime_configure (const char *config, size_t len, char *err,
                              size_t err_len);
int direct_runtime_configure_struct (const DirectConfig *cfg);
void direct_runtime_clear (void);
int direct_runtime_is_configured (void);
int direct_runtime_match (int is_udp, int family, const void *addr);
const DirectConfig *direct_runtime_config (void);

void direct_runtime_counters_reset (void);
void direct_runtime_counters_get (DirectCounters *out);
void direct_runtime_inc (int which, uint64_t amount);
void direct_runtime_udp_target_add (int delta);

enum
{
    DIRECT_COUNTER_TCP_DIRECT = 0,
    DIRECT_COUNTER_TCP_REJECT,
    DIRECT_COUNTER_TCP_CONNECT_FAIL,
    DIRECT_COUNTER_TCP_BYTES_UP,
    DIRECT_COUNTER_TCP_BYTES_DOWN,
    DIRECT_COUNTER_UDP_DIRECT,
    DIRECT_COUNTER_UDP_REJECT,
    DIRECT_COUNTER_UDP_DROP,
    DIRECT_COUNTER_UDP_REPLY,
    DIRECT_COUNTER_UDP_BYTES_UP,
    DIRECT_COUNTER_UDP_BYTES_DOWN,
    DIRECT_COUNTER_TCP_RELAY_OPEN,
    DIRECT_COUNTER_TCP_RELAY_OPEN_FAIL,
    DIRECT_COUNTER_UDP_RELAY_OPEN,
    DIRECT_COUNTER_UDP_RELAY_OPEN_FAIL,
    DIRECT_COUNTER_UDP_RELAY_EOF,
    DIRECT_COUNTER_COUNT,
};

/*
 * Android self-exclusion contract registry. The Java helper registers a tun
 * fd only after adding the app package to VpnService.Builder's disallowed
 * list, or restricting the VPN to an explicit test-app allowlist.
 */
int direct_guard_mark_excluded (int fd);
void direct_guard_clear_excluded (int fd);
int direct_guard_is_excluded (int fd);
void direct_guard_clear_all (void);

#ifdef __cplusplus
}
#endif

#endif /* DIRECT_RUNTIME_H */
