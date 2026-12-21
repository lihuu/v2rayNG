#ifndef DIRECT_CORE_H
#define DIRECT_CORE_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define DIRECT_CORE_STATS_COUNT 16

int direct_core_validate_config (const char *config, size_t len, char *err,
                                 size_t err_len);

/*
 * Starts the tunnel on a worker thread. Ownership of tun_fd remains with the
 * caller: the module never closes it. The fd must have been registered as
 * self-excluded through direct_guard_mark_excluded by the Android caller.
 */
int direct_core_start (const char *config, size_t len, int tun_fd, char *err,
                       size_t err_len);
int direct_core_start_engine (const char *json, int tun_fd, char *err, size_t err_len);
int direct_core_start_file (const char *path, int tun_fd, char *err,
                            size_t err_len);
int direct_core_stop (void);
int direct_core_is_running (void);
void direct_core_get_stats (int64_t out[DIRECT_CORE_STATS_COUNT]);
int direct_core_set_diagnostics_enabled (int enabled);
int direct_core_get_diagnostics (char *buf, size_t len);
int direct_core_preflight (const char *json, char *out, size_t out_len);
int direct_core_explain (const char *json, const char *host,
                         const char *network, int port, char *out,
                         size_t out_len);
void direct_core_last_error (char *err, size_t err_len);
void direct_core_set_error (const char *msg);

/* Host test helper: blocking run with explicit timeouts, no worker thread. */
int direct_core_run_inline (const char *config, size_t len, int tun_fd,
                            int tcp_rw_timeout_ms, int udp_rw_timeout_ms,
                            int udp_new_timeout_ms, char *err, size_t err_len);

/* Called from patched HEV after successful tunnel initialization. */
void direct_core_notify_ready (void);

#ifdef __cplusplus
}
#endif

#endif /* DIRECT_CORE_H */
