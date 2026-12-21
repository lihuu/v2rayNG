#include "direct_config.h"
#include "direct_core.h"
#include "direct_runtime.h"

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <poll.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <unistd.h>

#include "hev-main.h"

#ifndef MSG_NOSIGNAL
#define MSG_NOSIGNAL 0
#endif

static int failures;

#define CHECK(cond)                                                          \
    do {                                                                     \
        if (!(cond)) {                                                       \
            fprintf (stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond); \
            failures++;                                                      \
        }                                                                    \
    } while (0)

typedef struct
{
    int family;
    int proto; /* 6 TCP, 17 UDP */
    uint8_t src[16];
    uint8_t dst[16];
    uint16_t src_port;
    uint16_t dst_port;
    uint32_t seq;
    uint32_t ack;
    uint8_t flags;
    uint8_t payload[2048];
    size_t payload_len;
} Parsed;

static uint16_t
rd16 (const uint8_t *p)
{
    return (uint16_t)((p[0] << 8) | p[1]);
}

static uint32_t
rd32 (const uint8_t *p)
{
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) |
           ((uint32_t)p[2] << 8) | p[3];
}

static void
wr16 (uint8_t *p, uint16_t v)
{
    p[0] = (uint8_t)(v >> 8);
    p[1] = (uint8_t)v;
}

static void
wr32 (uint8_t *p, uint32_t v)
{
    p[0] = (uint8_t)(v >> 24);
    p[1] = (uint8_t)(v >> 16);
    p[2] = (uint8_t)(v >> 8);
    p[3] = (uint8_t)v;
}

static int
parse_packet (const uint8_t *b, size_t len, Parsed *out)
{
    size_t l4off, l4len;
    int version;

    if (len < 20)
        return -1;
    memset (out, 0, sizeof (*out));
    version = b[0] >> 4;
    if (version == 4) {
        size_t ihl = (size_t)(b[0] & 0x0f) * 4;
        uint16_t total = rd16 (b + 2);

        if (ihl < 20 || total > len || total < ihl)
            return -1;
        out->family = 4;
        out->proto = b[9];
        memcpy (out->src, b + 12, 4);
        memcpy (out->dst, b + 16, 4);
        l4off = ihl;
        l4len = total - ihl;
    } else if (version == 6) {
        uint16_t plen = rd16 (b + 4);

        if (len < 40 || (size_t)plen + 40 > len)
            return -1;
        out->family = 6;
        out->proto = b[6];
        memcpy (out->src, b + 8, 16);
        memcpy (out->dst, b + 24, 16);
        l4off = 40;
        l4len = plen;
    } else {
        return -1;
    }

    if (out->proto == 6) {
        size_t doff;

        if (l4len < 20)
            return -1;
        out->src_port = rd16 (b + l4off);
        out->dst_port = rd16 (b + l4off + 2);
        out->seq = rd32 (b + l4off + 4);
        out->ack = rd32 (b + l4off + 8);
        doff = (size_t)(b[l4off + 12] >> 4) * 4;
        out->flags = b[l4off + 13];
        if (doff < 20 || doff > l4len)
            return -1;
        out->payload_len = l4len - doff;
        if (out->payload_len > sizeof (out->payload))
            out->payload_len = sizeof (out->payload);
        memcpy (out->payload, b + l4off + doff, out->payload_len);
        return 0;
    }
    if (out->proto == 17) {
        uint16_t ulen;

        if (l4len < 8)
            return -1;
        out->src_port = rd16 (b + l4off);
        out->dst_port = rd16 (b + l4off + 2);
        ulen = rd16 (b + l4off + 4);
        if (ulen < 8 || ulen > l4len)
            return -1;
        out->payload_len = ulen - 8;
        if (out->payload_len > sizeof (out->payload))
            out->payload_len = sizeof (out->payload);
        memcpy (out->payload, b + l4off + 8, out->payload_len);
        return 0;
    }
    return 0;
}

static int
send_raw (int fd, int family, const char *src_ip, const char *dst_ip, int proto,
          uint16_t src_port, uint16_t dst_port, uint32_t seq, uint32_t ack,
          uint8_t flags, const void *payload, size_t plen)
{
    uint8_t frame[4 + 2048];
    uint8_t *ip = frame + 4;
    uint8_t *l4;
    size_t iphdr, total;

    memset (frame, 0, sizeof (frame));
    wr32 (frame, (uint32_t)(family == 4 ? AF_INET : AF_INET6));
    if (family == 4) {
        iphdr = 20;
        total = iphdr + (proto == 6 ? 20 : 8) + plen;
        ip[0] = 0x45;
        wr16 (ip + 2, (uint16_t)total);
        wr16 (ip + 4, 0x1234);
        ip[8] = 64;
        ip[9] = (uint8_t)proto;
        CHECK (inet_pton (AF_INET, src_ip, ip + 12) == 1);
        CHECK (inet_pton (AF_INET, dst_ip, ip + 16) == 1);
    } else {
        iphdr = 40;
        total = 40 + (proto == 6 ? 20 : 8) + plen;
        ip[0] = 0x60;
        wr16 (ip + 4, (uint16_t)((proto == 6 ? 20 : 8) + plen));
        ip[6] = (uint8_t)proto;
        ip[7] = 64;
        CHECK (inet_pton (AF_INET6, src_ip, ip + 8) == 1);
        CHECK (inet_pton (AF_INET6, dst_ip, ip + 24) == 1);
    }
    l4 = ip + iphdr;
    if (proto == 6) {
        wr16 (l4, src_port);
        wr16 (l4 + 2, dst_port);
        wr32 (l4 + 4, seq);
        wr32 (l4 + 8, ack);
        l4[12] = 0x50;
        l4[13] = flags;
        wr16 (l4 + 14, 65535);
    } else {
        wr16 (l4, src_port);
        wr16 (l4 + 2, dst_port);
        wr16 (l4 + 4, (uint16_t)(8 + plen));
    }
    if (plen)
        memcpy (l4 + (proto == 6 ? 20 : 8), payload, plen);
    if (send (fd, frame, 4 + total, 0) != (ssize_t)(4 + total))
        return -1;
    return 0;
}

static int
recv_raw (int fd, int timeout_ms, Parsed *out)
{
    struct pollfd pfd = { .fd = fd, .events = POLLIN };
    uint8_t frame[4 + 2048];
    ssize_t n;

    if (poll (&pfd, 1, timeout_ms) <= 0)
        return 0;
    n = recv (fd, frame, sizeof (frame), 0);
    if (n <= 4)
        return 0;
    if (parse_packet (frame + 4, (size_t)n - 4, out) < 0)
        return 0;
    return 1;
}

static int
recv_matching (int fd, int timeout_ms, int family, int proto,
               uint16_t expect_src_port, uint16_t expect_dst_port, Parsed *out)
{
    struct timeval start, now;
    int remaining = timeout_ms;

    gettimeofday (&start, NULL);
    while (remaining > 0) {
        int got = recv_raw (fd, remaining, out);

        if (!got)
            return 0;
        if (out->family == family && out->proto == proto &&
            (expect_src_port == 0 || out->src_port == expect_src_port) &&
            (expect_dst_port == 0 || out->dst_port == expect_dst_port))
            return 1;
        gettimeofday (&now, NULL);
        remaining = timeout_ms - (int)((now.tv_sec - start.tv_sec) * 1000 +
                                       (now.tv_usec - start.tv_usec) / 1000);
    }
    return 0;
}

typedef struct
{
    int family;
    const char *bind_addr;
    int listen_fd;
    int port;
    int with_thread;
    volatile int accepted;
    volatile int closed;
    pthread_t thread;
} TcpServer;

static void *
tcp_echo_thread (void *arg)
{
    TcpServer *s = arg;
    int c;
    char buf[1024];

    c = accept (s->listen_fd, NULL, NULL);
    if (c < 0) {
        s->closed = 1;
        return NULL;
    }
    s->accepted = 1;
    for (;;) {
        ssize_t n = recv (c, buf, sizeof (buf), 0);

        if (n <= 0)
            break;
        if (send (c, buf, (size_t)n, MSG_NOSIGNAL) != n)
            break;
    }
    /* Half-close peer still receives this before we close. */
    (void)send (c, "bye", 3, MSG_NOSIGNAL);
    close (c);
    close (s->listen_fd);
    s->closed = 1;
    return NULL;
}

static int
tcp_server_start (TcpServer *s, int family, const char *bind_addr,
                  int with_thread)
{
    struct sockaddr_storage ss;
    socklen_t slen;
    int fd, one = 1;

    memset (s, 0, sizeof (*s));
    s->family = family;
    s->bind_addr = bind_addr;
    s->listen_fd = -1;
    s->with_thread = with_thread;
    fd = socket (family == 4 ? AF_INET : AF_INET6, SOCK_STREAM, 0);
    if (fd < 0)
        return -1;
    setsockopt (fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof (one));
    memset (&ss, 0, sizeof (ss));
    if (family == 4) {
        struct sockaddr_in *sin = (struct sockaddr_in *)&ss;

        sin->sin_family = AF_INET;
        sin->sin_port = 0;
        CHECK (inet_pton (AF_INET, bind_addr, &sin->sin_addr) == 1);
        slen = sizeof (*sin);
    } else {
        struct sockaddr_in6 *sin6 = (struct sockaddr_in6 *)&ss;

        setsockopt (fd, IPPROTO_IPV6, IPV6_V6ONLY, &one, sizeof (one));
        sin6->sin6_family = AF_INET6;
        sin6->sin6_port = 0;
        CHECK (inet_pton (AF_INET6, bind_addr, &sin6->sin6_addr) == 1);
        slen = sizeof (*sin6);
    }
    if (bind (fd, (struct sockaddr *)&ss, slen) < 0 || listen (fd, 8) < 0) {
        close (fd);
        return -1;
    }
    if (getsockname (fd, (struct sockaddr *)&ss, &slen) < 0) {
        close (fd);
        return -1;
    }
    s->port = family == 4 ? ntohs (((struct sockaddr_in *)&ss)->sin_port)
                          : ntohs (((struct sockaddr_in6 *)&ss)->sin6_port);
    if (with_thread) {
        s->listen_fd = fd;
        if (pthread_create (&s->thread, NULL, tcp_echo_thread, s) != 0) {
            close (fd);
            return -1;
        }
    } else {
        s->listen_fd = fd;
    }
    return 0;
}

static void
tcp_server_stop (TcpServer *s)
{
    if (s->with_thread) {
        if (!s->closed) {
            shutdown (s->listen_fd, SHUT_RDWR);
            close (s->listen_fd);
        }
        pthread_join (s->thread, NULL);
    } else if (s->listen_fd >= 0) {
        close (s->listen_fd);
        s->listen_fd = -1;
    }
}

typedef struct
{
    int fd;
    int port;
    char tag[16];
    volatile int received;
    volatile int stop;
    pthread_t thread;
} UdpServer;

static void *
udp_echo_thread (void *arg)
{
    UdpServer *s = arg;
    struct timeval tv = { .tv_sec = 0, .tv_usec = 100000 };

    setsockopt (s->fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof (tv));
    while (!s->stop) {
        struct sockaddr_storage peer;
        socklen_t plen = sizeof (peer);
        char buf[1024];
        char out[1200];
        ssize_t n;

        n = recvfrom (s->fd, buf, sizeof (buf), 0,
                      (struct sockaddr *)&peer, &plen);
        if (n <= 0)
            continue;
        s->received++;
        int m = snprintf (out, sizeof (out), "%s%.*s", s->tag, (int)n, buf);
        if (m > 0)
            (void)sendto (s->fd, out, (size_t)m, 0,
                          (struct sockaddr *)&peer, plen);
    }
    return NULL;
}

static int
udp_server_start (UdpServer *s, int family, const char *bind_addr,
                  const char *tag)
{
    struct sockaddr_storage ss;
    socklen_t slen;
    int one = 1;

    memset (s, 0, sizeof (*s));
    snprintf (s->tag, sizeof (s->tag), "%s", tag);
    s->fd = socket (family == 4 ? AF_INET : AF_INET6, SOCK_DGRAM, 0);
    if (s->fd < 0)
        return -1;
    setsockopt (s->fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof (one));
    memset (&ss, 0, sizeof (ss));
    if (family == 4) {
        struct sockaddr_in *sin = (struct sockaddr_in *)&ss;

        sin->sin_family = AF_INET;
        sin->sin_port = 0;
        CHECK (inet_pton (AF_INET, bind_addr, &sin->sin_addr) == 1);
        slen = sizeof (*sin);
    } else {
        struct sockaddr_in6 *sin6 = (struct sockaddr_in6 *)&ss;

        setsockopt (s->fd, IPPROTO_IPV6, IPV6_V6ONLY, &one, sizeof (one));
        sin6->sin6_family = AF_INET6;
        sin6->sin6_port = 0;
        CHECK (inet_pton (AF_INET6, bind_addr, &sin6->sin6_addr) == 1);
        slen = sizeof (*sin6);
    }
    if (bind (s->fd, (struct sockaddr *)&ss, slen) < 0 ||
        getsockname (s->fd, (struct sockaddr *)&ss, &slen) < 0)
        return -1;
    s->port = family == 4 ? ntohs (((struct sockaddr_in *)&ss)->sin_port)
                          : ntohs (((struct sockaddr_in6 *)&ss)->sin6_port);
    if (pthread_create (&s->thread, NULL, udp_echo_thread, s) != 0)
        return -1;
    return 0;
}

static void
udp_server_stop (UdpServer *s)
{
    s->stop = 1;
    pthread_join (s->thread, NULL);
    close (s->fd);
}

static int
wait_tcp_packet (int fd, int timeout_ms, int family, const char *src_ip,
                 const char *dst_ip, uint16_t sport, uint16_t dport,
                 uint8_t flags_mask, uint8_t flags_val, Parsed *out,
                 int *saw_rst)
{
    struct timeval start, now;
    int remaining = timeout_ms;
    uint8_t want_src[16], want_dst[16];

    memset (want_src, 0, sizeof (want_src));
    memset (want_dst, 0, sizeof (want_dst));
    CHECK (inet_pton (family == 4 ? AF_INET : AF_INET6, src_ip, want_src) == 1);
    CHECK (inet_pton (family == 4 ? AF_INET : AF_INET6, dst_ip, want_dst) == 1);
    gettimeofday (&start, NULL);
    while (remaining > 0) {
        if (!recv_raw (fd, remaining, out))
            return 0;
        if (out->family != family || out->proto != 6)
            goto next;
        if (out->src_port != sport || out->dst_port != dport)
            goto next;
        if (memcmp (out->src, want_src, family == 4 ? 4 : 16) != 0 ||
            memcmp (out->dst, want_dst, family == 4 ? 4 : 16) != 0)
            goto next;
        if (saw_rst && (out->flags & 0x04))
            *saw_rst = 1;
        if ((out->flags & flags_mask) == flags_val)
            return 1;
    next:
        gettimeofday (&now, NULL);
        remaining = timeout_ms - (int)((now.tv_sec - start.tv_sec) * 1000 +
                                       (now.tv_usec - start.tv_usec) / 1000);
    }
    return 0;
}

typedef struct
{
    int peer_fd;
    const char *config;
    int tcp_rw;
    int udp_rw;
    int udp_new;
    int result;
} TunnelThreadArgs;

static void *
tunnel_thread (void *arg)
{
    TunnelThreadArgs *a = arg;
    char err[256];

    a->result = direct_core_run_inline (a->config, strlen (a->config), a->peer_fd,
                                        a->tcp_rw, a->udp_rw, a->udp_new, err,
                                        sizeof (err));
    if (a->result < 0)
        fprintf (stderr, "inline tunnel failed: %s\n", err);
    return NULL;
}

static void
test_tcp_basic (int peer, int family, const char *client_ip,
                const char *server_ip)
{
    TcpServer server;
    Parsed p;
    uint16_t cport = 30001;
    uint32_t cseq = 1000, sseq = 0;
    char buf[256];
    size_t got = 0;
    int saw_fin = 0;
    int saw_rst = 0;

    CHECK (tcp_server_start (&server, family, server_ip, 1) == 0);
    CHECK (send_raw (peer, family, client_ip, server_ip, 6, cport, server.port,
                     cseq, 0, 0x02, NULL, 0) == 0);
    CHECK (wait_tcp_packet (peer, 2000, family, server_ip, client_ip,
                            server.port, cport, 0x12, 0x12, &p, &saw_rst));
    sseq = p.seq + 1;
    cseq++;
    CHECK (!saw_rst);
    CHECK (send_raw (peer, family, client_ip, server_ip, 6, cport, server.port,
                     cseq, sseq, 0x10, NULL, 0) == 0);

    {
        const char *msg = "hello-direct";
        size_t mlen = strlen (msg);

        CHECK (send_raw (peer, family, client_ip, server_ip, 6, cport,
                         server.port, cseq, sseq, 0x18, msg, mlen) == 0);
        cseq += (uint32_t)mlen;
    }

    {
        int fin_sent = 0;

        while (!saw_fin && got < sizeof (buf) - 1) {
            if (!recv_matching (peer, 2000, family, 6, server.port, cport, &p))
                break;
            if (p.flags & 0x04) {
                saw_rst = 1;
                break;
            }
            if (p.payload_len > 0) {
                if (got + p.payload_len >= sizeof (buf))
                    break;
                memcpy (buf + got, p.payload, p.payload_len);
                got += p.payload_len;
                sseq = p.seq + (uint32_t)p.payload_len;
                CHECK (send_raw (peer, family, client_ip, server_ip, 6, cport,
                                 server.port, cseq, sseq, 0x10, NULL, 0) == 0);
            }
            if (!fin_sent && got >= 12) {
                CHECK (send_raw (peer, family, client_ip, server_ip, 6, cport,
                                 server.port, cseq, sseq, 0x11, NULL, 0) == 0);
                cseq++;
                fin_sent = 1;
            }
            if (p.flags & 0x01) { /* FIN */
                sseq = p.seq + (uint32_t)p.payload_len + 1;
                saw_fin = 1;
                break;
            }
        }
        if (!fin_sent && got >= 12 && !saw_rst) {
            CHECK (send_raw (peer, family, client_ip, server_ip, 6, cport,
                             server.port, cseq, sseq, 0x11, NULL, 0) == 0);
            cseq++;
        }
    }
    CHECK (!saw_rst);
    CHECK (saw_fin);
    buf[got] = '\0';
    CHECK (strstr (buf, "hello-direct") != NULL);
    CHECK (strstr (buf, "bye") != NULL);
    if (saw_fin) {
        CHECK (send_raw (peer, family, client_ip, server_ip, 6, cport,
                         server.port, cseq, sseq, 0x10, NULL, 0) == 0);
    }
    tcp_server_stop (&server);
    CHECK (server.accepted == 1);
}

static void
test_tcp_half_close (int peer, int family, const char *client_ip,
                     const char *server_ip)
{
    TcpServer server;
    Parsed p;
    uint16_t cport = 30011;
    uint32_t cseq = 5000, sseq;
    char data[256];
    size_t got = 0;
    int fin_seen = 0;
    int saw_rst = 0;

    CHECK (tcp_server_start (&server, family, server_ip, 1) == 0);
    CHECK (send_raw (peer, family, client_ip, server_ip, 6, cport, server.port,
                     cseq, 0, 0x02, NULL, 0) == 0);
    CHECK (wait_tcp_packet (peer, 2000, family, server_ip, client_ip,
                            server.port, cport, 0x12, 0x12, &p, &saw_rst));
    sseq = p.seq + 1;
    cseq++;
    CHECK (send_raw (peer, family, client_ip, server_ip, 6, cport, server.port,
                     cseq, sseq, 0x10, NULL, 0) == 0);
    CHECK (send_raw (peer, family, client_ip, server_ip, 6, cport, server.port,
                     cseq, sseq, 0x18, "half", 4) == 0);
    cseq += 4;

    /* Wait for echo "half" then half-close write side. */
    for (;;) {
        CHECK (recv_matching (peer, 2000, family, 6, server.port, cport, &p));
        if (p.flags & 0x04) {
            saw_rst = 1;
            break;
        }
        if (p.payload_len) {
            memcpy (data + got, p.payload, p.payload_len);
            got += p.payload_len;
            sseq = p.seq + (uint32_t)p.payload_len;
            CHECK (send_raw (peer, family, client_ip, server_ip, 6, cport,
                             server.port, cseq, sseq, 0x10, NULL, 0) == 0);
            if (got >= 4)
                break;
        }
    }
    CHECK (!saw_rst);
    CHECK (send_raw (peer, family, client_ip, server_ip, 6, cport, server.port,
                     cseq, sseq, 0x11, NULL, 0) == 0);
    cseq++;
    for (;;) {
        CHECK (recv_matching (peer, 2000, family, 6, server.port, cport, &p));
        if (p.payload_len) {
            memcpy (data + got, p.payload, p.payload_len);
            got += p.payload_len;
            sseq = p.seq + (uint32_t)p.payload_len;
            CHECK (send_raw (peer, family, client_ip, server_ip, 6, cport,
                             server.port, cseq, sseq, 0x10, NULL, 0) == 0);
        }
        if (p.flags & 0x01) {
            sseq = p.seq + (uint32_t)p.payload_len + 1;
            fin_seen = 1;
            break;
        }
    }
    data[got] = '\0';
    CHECK (fin_seen);
    CHECK (strstr (data, "half") != NULL);
    CHECK (strstr (data, "bye") != NULL);
    CHECK (send_raw (peer, family, client_ip, server_ip, 6, cport, server.port,
                     cseq, sseq, 0x10, NULL, 0) == 0);
    tcp_server_stop (&server);
    CHECK (server.accepted == 1);
}

static void
test_tcp_reject (int peer, int family, const char *client_ip)
{
    TcpServer listener;
    const char *dst_ip = family == 4 ? "127.0.0.2" : "::2";
    uint16_t cport = 30021;
    int saw_rst = 0;
    Parsed p;

    CHECK (tcp_server_start (&listener, family,
                             family == 4 ? "0.0.0.0" : "::", 0) == 0);
    CHECK (send_raw (peer, family, client_ip, dst_ip, 6, cport, listener.port,
                     7000, 0, 0x02, NULL, 0) == 0);
    {
        int got = wait_tcp_packet (peer, 1500, family, dst_ip, client_ip,
                                   listener.port, cport, 0x12, 0x12, &p,
                                   &saw_rst);

        CHECK (got == 1);
        CHECK (!saw_rst);
        CHECK (send_raw (peer, family, client_ip, dst_ip, 6, cport,
                         listener.port, 7001, p.seq + 1, 0x10, NULL, 0) == 0);
    }
    CHECK (wait_tcp_packet (peer, 1500, family, dst_ip, client_ip,
                            listener.port, cport, 0x04, 0x04, &p, NULL));
    {
        int fl = fcntl (listener.listen_fd, F_GETFL, 0);
        fcntl (listener.listen_fd, F_SETFL, fl | O_NONBLOCK);
    }
    {
        int c = accept (listener.listen_fd, NULL, NULL);
        CHECK (c < 0 && (errno == EAGAIN || errno == EWOULDBLOCK));
        if (c >= 0)
            close (c);
    }
    tcp_server_stop (&listener);
}

static void
test_tcp_connect_fail (int peer, int family, const char *client_ip,
                       const char *server_ip)
{
    TcpServer probe;
    uint16_t cport = 30031;
    int saw_rst = 0;
    Parsed p;

    CHECK (tcp_server_start (&probe, family, server_ip, 0) == 0);
    int closed_port = probe.port;
    close (probe.listen_fd);
    probe.listen_fd = -1;
    CHECK (send_raw (peer, family, client_ip, server_ip, 6, cport, closed_port,
                     8000, 0, 0x02, NULL, 0) == 0);
    {
        int got = wait_tcp_packet (peer, 1500, family, server_ip, client_ip,
                                   closed_port, cport, 0x12, 0x12, &p,
                                   &saw_rst);

        CHECK (got == 1);
        CHECK (!saw_rst);
        CHECK (send_raw (peer, family, client_ip, server_ip, 6, cport,
                         closed_port, 8001, p.seq + 1, 0x10, NULL, 0) == 0);
    }
    CHECK (wait_tcp_packet (peer, 2000, family, server_ip, client_ip,
                            closed_port, cport, 0x04, 0x04, &p, NULL));
}

static void
test_tcp_abort (int peer, int family, const char *client_ip,
                const char *server_ip)
{
    TcpServer server;
    Parsed p;
    uint16_t cport = 30041;
    uint32_t cseq = 9000;
    int saw_rst = 0;
    int i;

    CHECK (tcp_server_start (&server, family, server_ip, 1) == 0);
    CHECK (send_raw (peer, family, client_ip, server_ip, 6, cport, server.port,
                     cseq, 0, 0x02, NULL, 0) == 0);
    CHECK (wait_tcp_packet (peer, 2000, family, server_ip, client_ip,
                            server.port, cport, 0x12, 0x12, &p, &saw_rst));
    cseq++;
    {
        uint32_t sseq = p.seq + 1;

        CHECK (send_raw (peer, family, client_ip, server_ip, 6, cport,
                         server.port, cseq, sseq, 0x10, NULL, 0) == 0);
        for (i = 0; i < 50 && !server.accepted; i++)
            usleep (20000);
        CHECK (server.accepted == 1);
        CHECK (send_raw (peer, family, client_ip, server_ip, 6, cport,
                         server.port, cseq, sseq, 0x04, NULL, 0) == 0);
    }
    for (i = 0; i < 100 && !server.closed; i++)
        usleep (20000);
    CHECK (server.closed == 1);
    tcp_server_stop (&server);
    CHECK (server.accepted == 1);
}

static void
test_udp (int peer, int family, const char *client_ip, const char *server_ip)
{
    UdpServer s1, s2;
    Parsed p;
    uint16_t cport = 40001;
    int got1 = 0, got2 = 0;

    CHECK (udp_server_start (&s1, family, server_ip, "one:") == 0);
    CHECK (udp_server_start (&s2, family, server_ip, "two:") == 0);
    CHECK (send_raw (peer, family, client_ip, server_ip, 17, cport, s1.port, 0,
                     0, 0, "alpha", 5) == 0);
    CHECK (send_raw (peer, family, client_ip, server_ip, 17, cport, s2.port, 0,
                     0, 0, "beta", 4) == 0);

    for (int i = 0; i < 8 && !(got1 && got2); i++) {
        CHECK (recv_matching (peer, 1500, family, 17, 0, cport, &p));
        CHECK (p.family == family);
        if (p.src_port == s1.port) {
            uint8_t want[16] = { 0 };

            CHECK (inet_pton (family == 4 ? AF_INET : AF_INET6, server_ip,
                              want) == 1);
            CHECK (memcmp (p.src, want, family == 4 ? 4 : 16) == 0);
            CHECK (p.payload_len == 9);
            CHECK (memcmp (p.payload, "one:alpha", 9) == 0);
            got1 = 1;
        } else if (p.src_port == s2.port) {
            CHECK (p.payload_len == 8);
            CHECK (memcmp (p.payload, "two:beta", 8) == 0);
            got2 = 1;
        } else {
            CHECK (0 && "unexpected UDP response source port");
        }
    }
    CHECK (got1 && got2);
    CHECK (s1.received >= 1 && s2.received >= 1);

    /* Same source port, target 2 only, ensure no cross-delivery to target 1. */
    int before1 = s1.received, before2 = s2.received;
    CHECK (send_raw (peer, family, client_ip, server_ip, 17, cport, s2.port, 0,
                     0, 0, "gamma", 5) == 0);
    CHECK (recv_matching (peer, 1500, family, 17, s2.port, cport, &p));
    CHECK (p.payload_len == 9 && memcmp (p.payload, "two:gamma", 9) == 0);
    usleep (50000);
    CHECK (s1.received == before1);
    CHECK (s2.received == before2 + 1);

    udp_server_stop (&s1);
    udp_server_stop (&s2);
}

static void
test_udp_reject_and_invalid (int peer, int family, const char *client_ip)
{
    int fd, port;
    struct sockaddr_storage ss;
    socklen_t slen;
    struct timeval tv = { .tv_sec = 0, .tv_usec = 300000 };
    uint16_t cport = 40011;
    Parsed p;
    const char *dst_ip = family == 4 ? "127.0.0.2" : "::2";

    fd = socket (family == 4 ? AF_INET : AF_INET6, SOCK_DGRAM, 0);
    CHECK (fd >= 0);
    memset (&ss, 0, sizeof (ss));
    if (family == 4) {
        struct sockaddr_in *sin = (struct sockaddr_in *)&ss;

        sin->sin_family = AF_INET;
        sin->sin_addr.s_addr = htonl (INADDR_ANY);
        slen = sizeof (*sin);
    } else {
        int one = 1;
        struct sockaddr_in6 *sin6 = (struct sockaddr_in6 *)&ss;

        setsockopt (fd, IPPROTO_IPV6, IPV6_V6ONLY, &one, sizeof (one));
        sin6->sin6_family = AF_INET6;
        sin6->sin6_addr = in6addr_any;
        slen = sizeof (*sin6);
    }
    CHECK (bind (fd, (struct sockaddr *)&ss, slen) == 0);
    CHECK (getsockname (fd, (struct sockaddr *)&ss, &slen) == 0);
    port = family == 4 ? ntohs (((struct sockaddr_in *)&ss)->sin_port)
                       : ntohs (((struct sockaddr_in6 *)&ss)->sin6_port);
    setsockopt (fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof (tv));

    CHECK (send_raw (peer, family, client_ip, dst_ip, 17, cport, port, 0, 0, 0,
                     "blocked", 7) == 0);
    {
        char tmp[64];
        struct sockaddr_storage from;
        socklen_t flen = sizeof (from);

        CHECK (recvfrom (fd, tmp, sizeof (tmp), 0, (struct sockaddr *)&from,
                         &flen) < 0);
        CHECK (errno == EAGAIN || errno == EWOULDBLOCK);
    }
    /* No response should be injected into the tunnel either. */
    CHECK (!recv_matching (peer, 200, family, 17, 0, cport, &p));
    close (fd);

    /* Allowed target with no listener: send succeeds locally, then expires. */
    CHECK (send_raw (peer, family, client_ip,
                     family == 4 ? "127.0.0.1" : "::1", 17, cport, 9, 0, 0, 0,
                     "void", 4) == 0);
}

static void
test_udp_timeout_and_close (int peer)
{
    uint16_t cport = 40021;
    int i;
    DirectCounters c;

    /* IPv4 only; send to an allowed loopback port with no listener. */
    CHECK (send_raw (peer, 4, "192.0.2.10", "127.0.0.1", 17, cport, 9, 0, 0,
                     0, "expire", 6) == 0);
    usleep (1200000);
    direct_runtime_counters_get (&c);
    /* The short test timeout (500ms) must retire the UDP session/targets. */
    for (i = 0; i < 50; i++) {
        direct_runtime_counters_get (&c);
        if (c.udp_targets_active == 0)
            break;
        usleep (50000);
    }
    CHECK (c.udp_targets_active == 0);
}

static void
test_lifecycle (void)
{
    const char *cfg =
        "direct-v1 1500 reject\n"
        "any 192.0.2.0/24 direct\n";
    int sv[2];
    char err[256];
    int64_t stats[DIRECT_CORE_STATS_COUNT];

    CHECK (socketpair (AF_UNIX, SOCK_DGRAM, 0, sv) == 0);
    CHECK (direct_core_start (cfg, strlen (cfg), sv[0], err, sizeof (err)) == 0);
    CHECK (direct_core_is_running ());
    direct_core_get_stats (stats);
    {
        char diag[4096];

        CHECK (direct_core_get_diagnostics (diag, sizeof (diag)) == 0);
        CHECK (diag[0] == '\0');
        direct_core_set_diagnostics_enabled (1);
        CHECK (direct_core_get_diagnostics (diag, sizeof (diag)) == 0);
        CHECK (strstr (diag, "tun_in_packets=") != NULL);
        CHECK (strstr (diag, "tcp_relay_open=") != NULL);
        CHECK (strstr (diag, "udp_relay_eof=") != NULL);
        direct_core_set_diagnostics_enabled (0);
        CHECK (direct_core_get_diagnostics (diag, sizeof (diag)) == 0);
        CHECK (diag[0] == '\0');
    }
    CHECK (direct_core_start (cfg, strlen (cfg), sv[0], err, sizeof (err)) < 0);
    err[0] = '\0';
    CHECK (direct_core_stop () == 0);
    CHECK (!direct_core_is_running ());
    CHECK (direct_core_stop () == 0);

    err[0] = '\0';
    CHECK (direct_core_start ("direct-v1 1500 proxy\n", 21, sv[0], err,
                              sizeof (err)) < 0);
    CHECK (err[0] != '\0');
    CHECK (direct_core_validate_config (cfg, strlen (cfg), err, sizeof (err)) ==
           0);

    /* Restart on a fresh descriptor pair. */
    close (sv[1]);
    close (sv[0]);
    CHECK (socketpair (AF_UNIX, SOCK_DGRAM, 0, sv) == 0);
    CHECK (direct_core_start (cfg, strlen (cfg), sv[0], err, sizeof (err)) == 0);
    CHECK (direct_core_is_running ());
    CHECK (direct_core_stop () == 0);
    close (sv[1]);
    close (sv[0]);
}

int
main (void)
{
    const char *cfg =
        "direct-v1 1500 reject\n"
        "any 127.0.0.1/32 direct\n"
        "any ::1/128 direct\n";
    int sv[2];
    pthread_t th;
    TunnelThreadArgs args;

    test_lifecycle ();

    CHECK (socketpair (AF_UNIX, SOCK_DGRAM, 0, sv) == 0);
    memset (&args, 0, sizeof (args));
    args.peer_fd = sv[0];
    args.config = cfg;
    args.tcp_rw = 300000;
    args.udp_rw = 800;
    args.udp_new = 800;
    CHECK (pthread_create (&th, NULL, tunnel_thread, &args) == 0);
    usleep (250000);

    test_tcp_basic (sv[1], 4, "192.0.2.10", "127.0.0.1");
    test_tcp_basic (sv[1], 6, "2001:db8::10", "::1");
    test_tcp_half_close (sv[1], 4, "192.0.2.10", "127.0.0.1");
    test_tcp_half_close (sv[1], 6, "2001:db8::10", "::1");
    test_tcp_reject (sv[1], 4, "192.0.2.10");
    test_tcp_reject (sv[1], 6, "2001:db8::10");
    test_tcp_connect_fail (sv[1], 4, "192.0.2.10", "127.0.0.1");
    test_tcp_connect_fail (sv[1], 6, "2001:db8::10", "::1");
    test_tcp_abort (sv[1], 4, "192.0.2.10", "127.0.0.1");
    test_udp (sv[1], 4, "192.0.2.10", "127.0.0.1");
    test_udp (sv[1], 6, "2001:db8::10", "::1");
    test_udp_reject_and_invalid (sv[1], 4, "192.0.2.10");
    test_udp_reject_and_invalid (sv[1], 6, "2001:db8::10");
    test_udp_timeout_and_close (sv[1]);

    hev_socks5_tunnel_quit ();
    pthread_join (th, NULL);
    CHECK (args.result == 0);

    {
        DirectCounters c;
        direct_runtime_counters_get (&c);
        CHECK (c.tcp_direct >= 5);
        CHECK (c.tcp_reject >= 2);
        CHECK (c.tcp_connect_fail >= 2);
        CHECK (c.udp_direct >= 8);
        CHECK (c.udp_reject >= 2);
        CHECK (c.udp_reply >= 6);
    }

    close (sv[1]);
    close (sv[0]);

    if (failures) {
        fprintf (stderr, "%d tunnel test(s) failed\n", failures);
        return 1;
    }
    printf ("tunnel tests passed\n");
    return 0;
}
