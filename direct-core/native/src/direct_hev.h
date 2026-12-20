#ifndef DIRECT_HEV_H
#define DIRECT_HEV_H

#include "direct_config.h"

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Main entry used by the native module; blocks until stop/error. */
int direct_hev_main (const DirectConfig *cfg, int tun_fd);
int direct_hev_main_with_timeouts (const DirectConfig *cfg, int tun_fd,
                                   int tcp_rw_timeout_ms,
                                   int udp_rw_timeout_ms,
                                   int udp_new_timeout_ms);

/* Hooks called from the patched HEV sources. */
void direct_hev_tcp_set_destination (void *session_tcp, void *tcp_pcb);
int direct_hev_session_run (void *session);
void direct_hev_udp_session_cleanup (void *session_udp);
void direct_hev_tcp_account (void *session_tcp, int dir, size_t bytes);
void direct_hev_on_ready (void);

#ifdef __cplusplus
}
#endif

#endif /* DIRECT_HEV_H */
