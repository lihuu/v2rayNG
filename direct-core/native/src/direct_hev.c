#include "direct_hev.h"
#include "direct_runtime.h"
#include "direct_relay.h"

#include <arpa/inet.h>
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>

#include <lwip/ip_addr.h>
#include <lwip/pbuf.h>
#include <lwip/tcp.h>
#include <lwip/udp.h>

#include <hev-task.h>
#include <hev-task-io.h>
#include <hev-task-io-socket.h>
#include <hev-task-mutex.h>
#include <hev-memory-allocator.h>
#include <hev-object.h>

#include "hev-compiler.h"
#include "hev-config.h"
#include "hev-list.h"
#include "hev-logger.h"
#include "hev-main.h"
#include "hev-socks5.h"
#include "hev-socks5-misc.h"
#include "hev-socks5-tunnel.h"
#include "hev-utils.h"
#include "hev-socks5-session.h"
#include "hev-socks5-session-tcp.h"
#include "hev-socks5-session-udp.h"

#define DIRECT_UDP_MAX_TARGETS 64
#define DIRECT_UDP_RX_BUF_SIZE 65536

typedef struct
{
    HevListNode node;
    struct pbuf *data;
    HevSocks5Addr addr;
} DirectUdpFrame;

typedef struct DirectUdpTarget DirectUdpTarget;
struct DirectUdpTarget
{
    DirectUdpTarget *next;
    int fd;
    uint8_t family;
    uint8_t addr[16];
    uint16_t port; /* host order */
    uint32_t last_activity_ms;
    int relay;
};

typedef struct
{
    DirectUdpTarget *targets;
    int target_count;
    uint8_t *rxbuf;
    size_t rxbuf_size;
    uint32_t last_activity_ms;
    int replied;
} DirectUdpState;

static int
direct_udp_addr_extract (const HevSocks5Addr *src, uint8_t *family,
                         uint8_t addr[16], uint16_t *port)
{
    switch (src->atype) {
    case HEV_SOCKS5_ADDR_TYPE_IPV4:
        *family = 4;
        memcpy (addr, src->ipv4.addr, 4);
        memset (addr + 4, 0, 12);
        *port = ntohs (src->ipv4.port);
        return 0;
    case HEV_SOCKS5_ADDR_TYPE_IPV6:
        *family = 6;
        memcpy (addr, src->ipv6.addr, 16);
        *port = ntohs (src->ipv6.port);
        return 0;
    default:
        return -1;
    }
}

static void
direct_udp_frame_drop (HevSocks5SessionUDP *self, DirectUdpFrame *frame)
{
    hev_list_del (&self->frame_list, &frame->node);
    self->frames--;
    if (frame->data)
        pbuf_free (frame->data);
    hev_free (frame);
}

static int
direct_udp_connect_yielder (HevTaskYieldType type, void *data)
{
    (void)data;
    hev_task_yield (type);
    return 0;
}

static void
direct_udp_target_close (HevTask *task, DirectUdpTarget *target)
{
    if (task)
        hev_task_del_fd (task, target->fd);
    hev_task_io_close (target->fd);
}

static DirectUdpTarget *
direct_udp_target_find (DirectUdpState *st, uint8_t family, const uint8_t *addr,
                        uint16_t port)
{
    DirectUdpTarget *t;

    for (t = st->targets; t; t = t->next) {
        if (t->family == family && t->port == port &&
            memcmp (t->addr, addr, family == 4 ? 4 : 16) == 0)
            return t;
    }
    return NULL;
}

static DirectUdpTarget *
direct_udp_target_create (HevSocks5SessionUDP *self, DirectUdpState *st,
                          uint8_t family, const uint8_t *addr, uint16_t port, int relay)
{
    DirectUdpTarget *t;
    HevTask *task = hev_task_self ();
    struct sockaddr_storage ss;
    socklen_t slen;
    int fd, domain;

    if (st->target_count >= DIRECT_UDP_MAX_TARGETS)
        return NULL;

    memset (&ss, 0, sizeof (ss));
    if (family == 4) {
        struct sockaddr_in *sin = (struct sockaddr_in *)&ss;

        domain = AF_INET;
        sin->sin_family = AF_INET;
        sin->sin_port = htons (port);
        memcpy (&sin->sin_addr, addr, 4);
        slen = sizeof (*sin);
    } else {
        struct sockaddr_in6 *sin6 = (struct sockaddr_in6 *)&ss;

        domain = AF_INET6;
        sin6->sin6_family = AF_INET6;
        sin6->sin6_port = htons (port);
        memcpy (&sin6->sin6_addr, addr, 16);
        slen = sizeof (*sin6);
    }

    if (relay) {
        fd = direct_relay_open (1, family, addr, port);
        if (fd < 0) {
            direct_runtime_inc (DIRECT_COUNTER_UDP_RELAY_OPEN_FAIL, 1);
            return NULL;
        }
        direct_runtime_inc (DIRECT_COUNTER_UDP_RELAY_OPEN, 1);
    } else {
        fd = hev_task_io_socket_socket (domain, SOCK_DGRAM, 0);
        if (fd < 0)
            return NULL;
    }
    if (hev_task_add_fd (task, fd, POLLIN | POLLOUT) < 0) {
        hev_task_io_close (fd);
        return NULL;
    }
    if (!relay && hev_task_io_socket_connect (fd, (struct sockaddr *)&ss, slen,
                                    direct_udp_connect_yielder, self) < 0) {
        hev_task_del_fd (task, fd);
        hev_task_io_close (fd);
        return NULL;
    }
    if (hev_task_mod_fd (task, fd, POLLIN) < 0) {
        hev_task_del_fd (task, fd);
        hev_task_io_close (fd);
        return NULL;
    }

    t = calloc (1, sizeof (*t));
    if (!t) {
        hev_task_del_fd (task, fd);
        hev_task_io_close (fd);
        return NULL;
    }
    t->fd = fd;
    t->family = family;
    memcpy (t->addr, addr, sizeof (t->addr));
    t->port = port;
    t->last_activity_ms = hev_time_ms ();
    t->relay = relay;
    t->next = st->targets;
    st->targets = t;
    st->target_count++;
    direct_runtime_udp_target_add (1);
    return t;
}

static int
direct_udp_send_frame (DirectUdpTarget *target, struct pbuf *p)
{
    struct iovec iov[32];
    struct msghdr mh;
    struct pbuf *q;
    ssize_t res;
    unsigned int iovc = 0;

    memset (&mh, 0, sizeof (mh));
    for (q = p; q && iovc < (sizeof (iov) / sizeof (iov[0])); q = q->next) {
        if (q->len == 0)
            continue;
        iov[iovc].iov_base = q->payload;
        iov[iovc].iov_len = q->len;
        iovc++;
    }
    if (q || iovc == 0)
        return -1;
    mh.msg_iov = iov;
    mh.msg_iovlen = iovc;
    res = hev_task_io_socket_sendmsg (target->fd, &mh, MSG_DONTWAIT,
                                      hev_task_io_nowait, NULL);
    if (res < 0)
        return -1;
    if ((size_t)res != p->tot_len)
        return -1;
    return 0;
}

static int
direct_udp_send_response (HevSocks5SessionUDP *self, DirectUdpTarget *target,
                          const uint8_t *buf, size_t len)
{
    struct pbuf *b;
    ip_addr_t src;
    err_t err;

    if (len > 65535)
        return -1;
    b = pbuf_alloc_reference ((void *)buf, (u16_t)len, PBUF_REF);
    if (!b)
        return -1;

    memset (&src, 0, sizeof (src));
    if (target->family == 4) {
        memcpy (&ip_2_ip4 (&src)->addr, target->addr, 4);
        IP_SET_TYPE_VAL (src, IPADDR_TYPE_V4);
        ip_clear_no4 (&src);
    } else {
        memcpy (ip_2_ip6 (&src)->addr, target->addr, 16);
        IP_SET_TYPE_VAL (src, IPADDR_TYPE_V6);
    }

    hev_task_mutex_lock (self->mutex);
    err = udp_sendfrom (self->pcb, b, &src, target->port);
    hev_task_mutex_unlock (self->mutex);
    pbuf_free (b);
    return err == ERR_OK ? 0 : -1;
}

static int
direct_udp_flush_frames (HevSocks5SessionUDP *self, DirectUdpState *st)
{
    int did = 0;
    int budget = 256;

    while (self->frames > 0 && budget-- > 0) {
        HevListNode *node = hev_list_first (&self->frame_list);
        DirectUdpFrame *frame;
        uint8_t family, addr[16];
        uint16_t port;
        int action;
        DirectUdpTarget *target;
        uint32_t now;

        if (!node) {
            self->frames = 0;
            break;
        }
        frame = container_of (node, DirectUdpFrame, node);
        if (direct_udp_addr_extract (&frame->addr, &family, addr, &port) < 0) {
            direct_runtime_inc (DIRECT_COUNTER_UDP_DROP, 1);
            direct_udp_frame_drop (self, frame);
            did = 1;
            continue;
        }

        action = direct_runtime_match (1, family, addr);
        int relay = direct_relay_active () && (port == 53 || action != DIRECT_ACTION_DIRECT);
        if (!relay && action != DIRECT_ACTION_DIRECT) {
            direct_runtime_inc (DIRECT_COUNTER_UDP_REJECT, 1);
            direct_udp_frame_drop (self, frame);
            did = 1;
            continue;
        }

        target = direct_udp_target_find (st, family, addr, port);
        if (!target)
            target = direct_udp_target_create (self, st, family, addr, port, relay);
        if (!target) {
            direct_runtime_inc (DIRECT_COUNTER_UDP_DROP, 1);
            direct_udp_frame_drop (self, frame);
            did = 1;
            continue;
        }

        if (direct_udp_send_frame (target, frame->data) == 0) {
            now = hev_time_ms ();
            target->last_activity_ms = now;
            st->last_activity_ms = now;
            if (!relay)
                direct_runtime_inc (DIRECT_COUNTER_UDP_DIRECT, 1);
            direct_runtime_inc (DIRECT_COUNTER_UDP_BYTES_UP,
                                frame->data ? frame->data->tot_len : 0);
        } else {
            direct_runtime_inc (DIRECT_COUNTER_UDP_DROP, 1);
        }
        direct_udp_frame_drop (self, frame);
        did = 1;
    }
    return did;
}

static int
direct_udp_drain_targets (HevSocks5SessionUDP *self, DirectUdpState *st)
{
    int did = 0;
    DirectUdpTarget **pp = &st->targets;
    HevTask *task = hev_task_self ();

    while (*pp) {
        DirectUdpTarget *target = *pp;
        int remove = 0;
        int budget = 64;

        while (budget-- > 0) {
            ssize_t n;

            n = hev_task_io_socket_recv (target->fd, st->rxbuf, st->rxbuf_size,
                                         MSG_DONTWAIT, hev_task_io_nowait, NULL);
            if (n < 0) {
                if (errno == EAGAIN || errno == EWOULDBLOCK)
                    break;
                if (target->relay)
                    direct_runtime_inc (DIRECT_COUNTER_UDP_RELAY_EOF, 1);
                remove = 1;
                break;
            }
            if (n == 0) {
                /* Valid empty UDP datagram: no payload to inject. */
                direct_runtime_inc (DIRECT_COUNTER_UDP_DROP, 1);
                continue;
            }
            if (direct_udp_send_response (self, target, st->rxbuf,
                                          (size_t)n) == 0) {
                uint32_t now = hev_time_ms ();

                target->last_activity_ms = now;
                st->last_activity_ms = now;
                st->replied = 1;
                direct_runtime_inc (DIRECT_COUNTER_UDP_REPLY, 1);
                direct_runtime_inc (DIRECT_COUNTER_UDP_BYTES_DOWN,
                                    (uint64_t)n);
                did = 1;
            } else {
                direct_runtime_inc (DIRECT_COUNTER_UDP_DROP, 1);
            }
        }

        if (remove) {
            *pp = target->next;
            direct_udp_target_close (task, target);
            st->target_count--;
            direct_runtime_udp_target_add (-1);
            free (target);
            did = 1;
            continue;
        }
        pp = &target->next;
    }
    return did;
}

static int
direct_udp_expire_targets (HevSocks5SessionUDP *self, DirectUdpState *st,
                           uint32_t now, int rw_timeout)
{
    int did = 0;

    (void)self;
    DirectUdpTarget **pp = &st->targets;
    HevTask *task = hev_task_self ();

    while (*pp) {
        DirectUdpTarget *target = *pp;

        if ((int)(now - target->last_activity_ms) >= rw_timeout) {
            *pp = target->next;
            direct_udp_target_close (task, target);
            st->target_count--;
            direct_runtime_udp_target_add (-1);
            free (target);
            did = 1;
            continue;
        }
        pp = &target->next;
    }
    return did;
}

void
direct_hev_udp_session_cleanup (void *session_udp)
{
    HevSocks5SessionUDP *self = session_udp;
    DirectUdpState *st = self ? self->direct_state : NULL;
    HevTask *task;
    DirectUdpTarget *t;
    int count;

    if (!self || !st)
        return;
    count = st->target_count;
    task = hev_task_self ();
    for (t = st->targets; t;) {
        DirectUdpTarget *next = t->next;

        direct_udp_target_close (task, t);
        free (t);
        t = next;
    }
    free (st->rxbuf);
    free (st);
    self->direct_state = NULL;
    if (count)
        direct_runtime_udp_target_add (-count);
}

static void
direct_hev_udp_splice (HevSocks5Session *base)
{
    HevSocks5SessionUDP *self = HEV_SOCKS5_SESSION_UDP (base);
    DirectUdpState *st;
    int rw_timeout, new_timeout;

    st = calloc (1, sizeof (*st));
    if (!st) {
        LOG_E ("direct udp state allocation failed");
        return;
    }
    st->rxbuf_size = DIRECT_UDP_RX_BUF_SIZE;
    st->rxbuf = malloc (st->rxbuf_size);
    if (!st->rxbuf) {
        free (st);
        LOG_E ("direct udp rx buffer allocation failed");
        return;
    }
    st->last_activity_ms = hev_time_ms ();
    self->direct_state = st;

    rw_timeout = hev_config_get_misc_udp_read_write_timeout ();
    if (rw_timeout <= 0)
        rw_timeout = 60000;
    new_timeout = hev_config_get_misc_udp_new_timeout ();
    if (new_timeout <= 0)
        new_timeout = 10000;

    for (;;) {
        int did = 0;
        int limit, idle, remain;
        uint32_t now;

        if (HEV_SOCKS5 (base)->timeout == 0)
            break;

        did |= direct_udp_flush_frames (self, st);
        did |= direct_udp_drain_targets (self, st);
        now = hev_time_ms ();
        did |= direct_udp_expire_targets (self, st, now, rw_timeout);
        if (did) {
            hev_socks5_tunnel_update_session (
                hev_socks5_session_get_node (base));
            hev_task_yield (HEV_TASK_YIELD);
            continue;
        }

        limit = st->replied ? rw_timeout : new_timeout;
        idle = (int)(hev_time_ms () - st->last_activity_ms);
        if (idle >= limit)
            break;
        remain = limit - idle;
        /* Incoming frames and readable UDP sockets wake the task. Sleep until
         * the earliest actual expiry instead of polling every second. */
        for (DirectUdpTarget *t = st->targets; t; t = t->next) {
            int until = rw_timeout - (int)(now - t->last_activity_ms);

            if (until < remain)
                remain = until;
        }
        if (remain < 1)
            remain = 1;
        hev_task_sleep ((unsigned int)remain);
    }

    direct_hev_udp_session_cleanup (self);
}

void
direct_hev_tcp_set_destination (void *session_tcp, void *tcp_pcb)
{
    HevSocks5SessionTCP *self = session_tcp;
    struct tcp_pcb *pcb = tcp_pcb;

    memset (self->direct_addr, 0, sizeof (self->direct_addr));
    self->direct_family = 0;
    self->direct_port = pcb->local_port;
    self->direct_action = DIRECT_ACTION_REJECT;

    if (pcb->local_ip.type == IPADDR_TYPE_V4) {
        self->direct_family = 4;
        memcpy (self->direct_addr, &ip_2_ip4 (&pcb->local_ip)->addr, 4);
    } else if (pcb->local_ip.type == IPADDR_TYPE_V6) {
        self->direct_family = 6;
        memcpy (self->direct_addr, ip_2_ip6 (&pcb->local_ip)->addr, 16);
    } else {
        return;
    }
    self->direct_action = (uint8_t)direct_runtime_match (
        0, self->direct_family, self->direct_addr);
}

void
direct_hev_tcp_account (void *session_tcp, int dir, size_t bytes)
{
    HevSocks5SessionTCP *self = session_tcp;

    if (self->direct_action != DIRECT_ACTION_DIRECT || bytes == 0)
        return;
    if (dir == 0)
        direct_runtime_inc (DIRECT_COUNTER_TCP_BYTES_UP, bytes);
    else
        direct_runtime_inc (DIRECT_COUNTER_TCP_BYTES_DOWN, bytes);
}

static int
direct_hev_tcp_run (HevSocks5Session *base)
{
    HevSocks5SessionTCP *self = HEV_SOCKS5_SESSION_TCP (base);
    HevSocks5 *s5 = HEV_SOCKS5 (base);
    HevSocks5SessionIface *iface;
    struct sockaddr_storage ss;
    socklen_t slen;
    HevTask *task = hev_task_self ();
    int fd, domain, res;

    int relay = direct_relay_active () && (self->direct_port == 53 ||
                                            self->direct_action != DIRECT_ACTION_DIRECT);
    if (!relay && self->direct_action != DIRECT_ACTION_DIRECT) {
        direct_runtime_inc (DIRECT_COUNTER_TCP_REJECT, 1);
        return 1;
    }
    if (self->direct_family != 4 && self->direct_family != 6) {
        direct_runtime_inc (DIRECT_COUNTER_TCP_REJECT, 1);
        return 1;
    }

    memset (&ss, 0, sizeof (ss));
    if (self->direct_family == 4) {
        struct sockaddr_in *sin = (struct sockaddr_in *)&ss;

        domain = AF_INET;
        sin->sin_family = AF_INET;
        sin->sin_port = htons (self->direct_port);
        memcpy (&sin->sin_addr, self->direct_addr, 4);
        slen = sizeof (*sin);
    } else {
        struct sockaddr_in6 *sin6 = (struct sockaddr_in6 *)&ss;

        domain = AF_INET6;
        sin6->sin6_family = AF_INET6;
        sin6->sin6_port = htons (self->direct_port);
        memcpy (&sin6->sin6_addr, self->direct_addr, 16);
        slen = sizeof (*sin6);
    }

    if (relay) {
        fd = direct_relay_open (0, self->direct_family, self->direct_addr,
                                self->direct_port);
        if (fd < 0) {
            direct_runtime_inc (DIRECT_COUNTER_TCP_RELAY_OPEN_FAIL, 1);
            return 1;
        }
        direct_runtime_inc (DIRECT_COUNTER_TCP_RELAY_OPEN, 1);
    } else {
        fd = hev_task_io_socket_socket (domain, SOCK_STREAM, 0);
        if (fd < 0) {
            direct_runtime_inc (DIRECT_COUNTER_TCP_CONNECT_FAIL, 1);
            return 1;
        }
    }
    if (hev_task_add_fd (task, fd, POLLIN | POLLOUT) < 0 &&
        hev_task_mod_fd (task, fd, POLLIN | POLLOUT) < 0) {
        hev_task_io_close (fd);
        direct_runtime_inc (DIRECT_COUNTER_TCP_CONNECT_FAIL, 1);
        return 1;
    }

    hev_socks5_set_timeout (s5, hev_config_get_misc_connect_timeout ());
    res = relay ? 0 : hev_task_io_socket_connect (fd, (struct sockaddr *)&ss, slen,
                                      hev_socks5_task_io_yielder, s5);
    if (res == 0) {
        int soerr = 0;
        socklen_t soerr_len = sizeof (soerr);

        /* macOS reports EISCONN on retry after an async failure. */
        if (getsockopt (fd, SOL_SOCKET, SO_ERROR, &soerr, &soerr_len) < 0)
            res = -1;
        else if (soerr != 0)
            res = -1;
    }
    if (res < 0) {
        hev_task_del_fd (task, fd);
        hev_task_io_close (fd);
        direct_runtime_inc (DIRECT_COUNTER_TCP_CONNECT_FAIL, 1);
        return 1;
    }

    hev_socks5_set_timeout (s5, hev_config_get_misc_tcp_read_write_timeout ());
    hev_socks5_set_addr_family (
        s5, self->direct_family == 4 ? HEV_SOCKS5_ADDR_FAMILY_IPV4
                                     : HEV_SOCKS5_ADDR_FAMILY_IPV6);
    s5->fd = fd;
    if (!relay)
        direct_runtime_inc (DIRECT_COUNTER_TCP_DIRECT, 1);

    iface = HEV_OBJECT_GET_IFACE (base, HEV_SOCKS5_SESSION_TYPE);
    iface->splicer (base);
    return 1;
}

int
direct_hev_session_run (void *session)
{
    HevSocks5Session *base = session;

    if (HEV_SOCKS5 (base)->type == HEV_SOCKS5_TYPE_TCP)
        return direct_hev_tcp_run (base);
    direct_hev_udp_splice (base);
    return 1;
}

int
direct_hev_main_with_timeouts (const DirectConfig *cfg, int tun_fd,
                               int tcp_rw_timeout_ms, int udp_rw_timeout_ms,
                               int udp_new_timeout_ms)
{
    char yaml[1024];
    int len;

    if (!cfg)
        return -1;
    len = snprintf (
        yaml, sizeof (yaml),
        "tunnel:\n"
        "  mtu: %u\n"
        "socks5:\n"
        "  port: 1\n"
        "  address: 127.0.0.1\n"
        "  udp: 'udp'\n"
        "misc:\n"
        "  log-level: error\n"
        "  connect-timeout: 10000\n"
        "  tcp-read-write-timeout: %d\n"
        "  udp-read-write-timeout: %d\n"
        "  udp-new-timeout: %d\n",
        (unsigned int)cfg->mtu, tcp_rw_timeout_ms, udp_rw_timeout_ms,
        udp_new_timeout_ms);
    if (len <= 0 || len >= (int)sizeof (yaml))
        return -1;
    return hev_socks5_tunnel_main_from_str ((const unsigned char *)yaml,
                                            (unsigned int)len, tun_fd);
}

int
direct_hev_main (const DirectConfig *cfg, int tun_fd)
{
    return direct_hev_main_with_timeouts (cfg, tun_fd, 300000, 60000, 10000);
}

void
direct_hev_on_ready (void)
{
    extern void direct_core_notify_ready (void);

    direct_core_notify_ready ();
}
