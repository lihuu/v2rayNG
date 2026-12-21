#include "direct_config.h"

#include <arpa/inet.h>
#include <errno.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static void
set_err (char *err, size_t err_len, const char *fmt, ...)
{
    va_list ap;

    if (!err || err_len == 0)
        return;

    va_start (ap, fmt);
    vsnprintf (err, err_len, fmt, ap);
    va_end (ap);
}

static int
parse_decimal (const char *s, size_t len, unsigned int max,
               unsigned int *value)
{
    unsigned int v = 0;
    size_t i;

    if (len == 0)
        return -1;
    if (len > 1 && s[0] == '0')
        return -1;
    for (i = 0; i < len; i++) {
        if (s[i] < '0' || s[i] > '9')
            return -1;
        if (v > (max - (unsigned int)(s[i] - '0')) / 10)
            return -1;
        v = v * 10 + (unsigned int)(s[i] - '0');
    }
    if (v > max)
        return -1;
    *value = v;
    return 0;
}

static int
parse_ipv4_canonical (const char *s, size_t len, uint8_t out[4])
{
    size_t pos = 0;
    int part;

    for (part = 0; part < 4; part++) {
        size_t start = pos;
        unsigned int v;

        while (pos < len && s[pos] >= '0' && s[pos] <= '9')
            pos++;
        if (pos == start || (pos - start) > 3)
            return -1;
        if ((pos - start) > 1 && s[start] == '0')
            return -1;
        if (parse_decimal (s + start, pos - start, 255, &v) < 0)
            return -1;
        out[part] = (uint8_t)v;
        if (part < 3) {
            if (pos >= len || s[pos] != '.')
                return -1;
            pos++;
        }
    }
    if (pos != len)
        return -1;
    return 0;
}

/* Match net/netip even when libc prints a dotted IPv4-compatible tail.
 * Compress the first longest run of at least two zero words. */
static int
canonical_ipv6 (const uint8_t addr[16], const char *input)
{
    unsigned int words[8];
    int best = -1, longest = 1, run = 0;
    char text[INET6_ADDRSTRLEN];
    char *out = text;

    for (int i = 0; i < 8; i++) {
        words[i] = (unsigned int)addr[2 * i] << 8 | addr[2 * i + 1];
        run = words[i] == 0 ? run + 1 : 0;
        if (run > longest) {
            longest = run;
            best = i + 1 - run;
        }
    }
    if (best == 0 && longest == 5 && words[5] == 0xffff)
        return 0; /* IPv4-mapped addresses are not policy inputs. */
    for (int i = 0; i < 8;) {
        if (i == best) {
            *out++ = ':';
            *out++ = ':';
            i += longest;
        } else {
            if (out != text && out[-1] != ':')
                *out++ = ':';
            out += snprintf (out, 5, "%x", words[i++]);
        }
    }
    *out = '\0';
    return strcmp (text, input) == 0;
}

static int
parse_cidr (const char *s, size_t len, DirectRule *rule, char *err,
            size_t err_len)
{
    const char *slash = memchr (s, '/', len);
    char ipbuf[128];
    size_t iplen, plen;
    unsigned int prefix;
    int family;

    if (!slash)
        goto bad;
    iplen = (size_t)(slash - s);
    plen = len - iplen - 1;
    if (iplen == 0 || iplen >= sizeof (ipbuf))
        goto bad;
    if (memchr (slash + 1, '/', plen) != NULL)
        goto bad;
    memcpy (ipbuf, s, iplen);
    ipbuf[iplen] = '\0';

    if (parse_decimal (slash + 1, plen, 128, &prefix) < 0)
        goto bad;

    memset (rule->addr, 0, sizeof (rule->addr));
    if (strchr (ipbuf, ':') != NULL) {
        family = 6;
        if (prefix > 128)
            goto bad;
        if (inet_pton (AF_INET6, ipbuf, rule->addr) != 1)
            goto bad;
        if (!canonical_ipv6 (rule->addr, ipbuf))
            goto bad;
    } else {
        family = 4;
        if (prefix > 32)
            goto bad;
        if (parse_ipv4_canonical (ipbuf, iplen, rule->addr) < 0)
            goto bad;
    }

    /* Reject host bits outside the prefix (non-canonical network). */
    for (unsigned int bit = prefix; bit < (unsigned int)(family == 4 ? 32 : 128);
         bit++) {
        unsigned int byte = bit / 8;
        unsigned int shift = 7 - (bit % 8);
        if (rule->addr[byte] & (1u << shift)) {
            set_err (err, err_len, "non-canonical CIDR: host bits set");
            return -1;
        }
    }

    rule->family = (uint8_t)family;
    rule->prefix = (uint8_t)prefix;
    return 0;

bad:
    set_err (err, err_len, "invalid or non-canonical CIDR");
    return -1;
}

static int
parse_action (const char *s, size_t len, uint8_t *action)
{
    if (len == 6 && memcmp (s, "direct", 6) == 0) {
        *action = DIRECT_ACTION_DIRECT;
        return 0;
    }
    if (len == 6 && memcmp (s, "reject", 6) == 0) {
        *action = DIRECT_ACTION_REJECT;
        return 0;
    }
    return -1;
}

static int
parse_network (const char *s, size_t len, uint8_t *network)
{
    if (len == 3 && memcmp (s, "tcp", 3) == 0) {
        *network = DIRECT_NET_TCP;
        return 0;
    }
    if (len == 3 && memcmp (s, "udp", 3) == 0) {
        *network = DIRECT_NET_UDP;
        return 0;
    }
    if (len == 3 && memcmp (s, "any", 3) == 0) {
        *network = DIRECT_NET_ANY;
        return 0;
    }
    return -1;
}

int
direct_config_parse (const char *buf, size_t len, DirectConfig *out, char *err,
                     size_t err_len)
{
    DirectConfig cfg;
    size_t off = 0;
    unsigned int line_no = 0;

    if (err && err_len)
        err[0] = '\0';
    if (!buf || !out) {
        set_err (err, err_len, "null config");
        return -1;
    }
    if (len == 0 || len > DIRECT_CONFIG_MAX_BYTES) {
        set_err (err, err_len, "config size %zu out of range", len);
        return -1;
    }
    if (buf[len - 1] != '\n') {
        set_err (err, err_len, "config must end with LF");
        return -1;
    }
    for (size_t i = 0; i < len; i++) {
        unsigned char c = (unsigned char)buf[i];
        if (c == '\n')
            continue;
        if (c < 0x20 || c > 0x7e) {
            set_err (err, err_len, "non-ASCII or control byte at offset %zu",
                     i);
            return -1;
        }
    }

    memset (&cfg, 0, sizeof (cfg));

    while (off < len) {
        const char *line = buf + off;
        const char *nl = memchr (line, '\n', len - off);
        size_t llen = (size_t)(nl - line);
        const char *sp1, *sp2;
        size_t t1len, t2len, t3len;

        off += llen + 1;
        line_no++;

        if (llen == 0) {
            set_err (err, err_len, "line %u: empty line", line_no);
            return -1;
        }
        if (llen >= DIRECT_LINE_MAX) {
            set_err (err, err_len, "line %u: too long", line_no);
            return -1;
        }
        if (line[0] == ' ' || line[llen - 1] == ' ') {
            set_err (err, err_len, "line %u: leading/trailing space", line_no);
            return -1;
        }
        sp1 = memchr (line, ' ', llen);
        if (!sp1) {
            set_err (err, err_len, "line %u: missing field", line_no);
            return -1;
        }
        t1len = (size_t)(sp1 - line);
        {
            const char *rest = sp1 + 1;
            size_t rlen = llen - t1len - 1;
            sp2 = memchr (rest, ' ', rlen);
            if (!sp2) {
                set_err (err, err_len, "line %u: missing field", line_no);
                return -1;
            }
            t2len = (size_t)(sp2 - rest);
            t3len = rlen - t2len - 1;
            if (memchr (sp2 + 1, ' ', t3len) != NULL) {
                set_err (err, err_len, "line %u: extra field", line_no);
                return -1;
            }
            if (t1len == 0 || t2len == 0 || t3len == 0) {
                set_err (err, err_len, "line %u: empty field", line_no);
                return -1;
            }

            if (line_no == 1) {
                unsigned int mtu;
                uint8_t action;

                if (t1len != 9 || memcmp (line, "direct-v1", 9) != 0) {
                    set_err (err, err_len, "line 1: expected direct-v1");
                    return -1;
                }
                if (parse_decimal (rest, t2len, DIRECT_MTU_MAX, &mtu) < 0 ||
                    mtu < DIRECT_MTU_MIN) {
                    set_err (err, err_len,
                             "line 1: mtu must be %u..%u (no leading zero)",
                             DIRECT_MTU_MIN, DIRECT_MTU_MAX);
                    return -1;
                }
                if (parse_action (sp2 + 1, t3len, &action) < 0) {
                    set_err (err, err_len,
                             "line 1: default must be direct or reject");
                    return -1;
                }
                cfg.mtu = (uint16_t)mtu;
                cfg.default_action = action;
            } else {
                DirectRule *rule;
                uint8_t network, action;

                if (cfg.rule_count >= DIRECT_MAX_RULES) {
                    set_err (err, err_len, "line %u: too many rules", line_no);
                    return -1;
                }
                if (parse_network (line, t1len, &network) < 0) {
                    set_err (err, err_len,
                             "line %u: network must be tcp, udp or any",
                             line_no);
                    return -1;
                }
                if (parse_action (sp2 + 1, t3len, &action) < 0) {
                    set_err (err, err_len,
                             "line %u: action must be direct or reject",
                             line_no);
                    return -1;
                }
                rule = &cfg.rules[cfg.rule_count];
                memset (rule, 0, sizeof (*rule));
                if (parse_cidr (rest, t2len, rule, err, err_len) < 0) {
                    char detail[128];

                    snprintf (detail, sizeof (detail), "%s",
                              err ? err : "invalid CIDR");
                    set_err (err, err_len, "line %u: %s", line_no, detail);
                    return -1;
                }
                rule->network = network;
                rule->action = action;
                cfg.rule_count++;
            }
        }
    }

    if (line_no == 0) {
        set_err (err, err_len, "missing header line");
        return -1;
    }

    *out = cfg;
    return 0;
}

int
direct_config_load_file (const char *path, DirectConfig *out, char *err,
                         size_t err_len)
{
    FILE *fp;
    char *buf;
    size_t cap = 4096;
    size_t len = 0;
    int res;

    if (err && err_len)
        err[0] = '\0';
    if (!path || !out) {
        set_err (err, err_len, "null path or output");
        return -1;
    }
    fp = fopen (path, "rb");
    if (!fp) {
        set_err (err, err_len, "open %s: %s", path, strerror (errno));
        return -1;
    }
    buf = malloc (cap);
    if (!buf) {
        fclose (fp);
        set_err (err, err_len, "out of memory");
        return -1;
    }
    for (;;) {
        size_t n;

        if (len == cap) {
            char *nbuf;

            if (cap >= DIRECT_CONFIG_MAX_BYTES) {
                free (buf);
                fclose (fp);
                set_err (err, err_len, "config file too large");
                return -1;
            }
            cap *= 2;
            if (cap > DIRECT_CONFIG_MAX_BYTES)
                cap = DIRECT_CONFIG_MAX_BYTES;
            nbuf = realloc (buf, cap);
            if (!nbuf) {
                free (buf);
                fclose (fp);
                set_err (err, err_len, "out of memory");
                return -1;
            }
            buf = nbuf;
        }
        n = fread (buf + len, 1, cap - len, fp);
        len += n;
        if (n == 0) {
            if (ferror (fp)) {
                free (buf);
                fclose (fp);
                set_err (err, err_len, "read %s failed", path);
                return -1;
            }
            break;
        }
    }
    fclose (fp);
    res = direct_config_parse (buf, len, out, err, err_len);
    free (buf);
    return res;
}

static int
prefix_match (const uint8_t *a, const uint8_t *b, unsigned int prefix)
{
    unsigned int bytes = prefix / 8;
    unsigned int bits = prefix % 8;

    if (bytes && memcmp (a, b, bytes) != 0)
        return 0;
    if (bits) {
        unsigned int mask = 0xffu << (8 - bits);
        if ((a[bytes] & mask) != (b[bytes] & mask))
            return 0;
    }
    return 1;
}

int
direct_config_match (const DirectConfig *cfg, int is_udp, int family,
                     const void *addr)
{
    uint8_t key[16];
    uint8_t network = is_udp ? DIRECT_NET_UDP : DIRECT_NET_TCP;

    if (!cfg || !addr || (family != 4 && family != 6))
        return DIRECT_ACTION_REJECT;

    memset (key, 0, sizeof (key));
    memcpy (key, addr, family == 4 ? 4 : 16);

    for (uint16_t i = 0; i < cfg->rule_count; i++) {
        const DirectRule *r = &cfg->rules[i];

        if (r->family != family)
            continue;
        if ((r->network & network) == 0)
            continue;
        if (prefix_match (r->addr, key, r->prefix))
            return r->action;
    }

    return cfg->default_action;
}

const char *
direct_config_action_name (int action)
{
    return action == DIRECT_ACTION_DIRECT ? "direct" : "reject";
}

const char *
direct_config_network_name (int network)
{
    switch (network) {
    case DIRECT_NET_TCP:
        return "tcp";
    case DIRECT_NET_UDP:
        return "udp";
    case DIRECT_NET_ANY:
        return "any";
    default:
        return "unknown";
    }
}
