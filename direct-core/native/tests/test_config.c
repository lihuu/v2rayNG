#include "direct_config.h"
#include "direct_runtime.h"

#include <arpa/inet.h>
#include <stdio.h>
#include <string.h>

static int failures;

#define CHECK(cond)                                                          \
    do {                                                                     \
        if (!(cond)) {                                                       \
            fprintf (stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond); \
            failures++;                                                      \
        }                                                                    \
    } while (0)

static int
parse_ok (const char *s, DirectConfig *cfg)
{
    char err[256];

    err[0] = '\0';
    return direct_config_parse (s, strlen (s), cfg, err, sizeof (err)) == 0;
}

static int
parse_bad (const char *s)
{
    DirectConfig cfg;
    char err[256];

    err[0] = '\0';
    return direct_config_parse (s, strlen (s), &cfg, err, sizeof (err)) < 0 &&
           err[0] != '\0';
}

static int
match (const DirectConfig *cfg, int udp, int family, const char *ip)
{
    uint8_t addr[16];

    memset (addr, 0, sizeof (addr));
    CHECK (inet_pton (family == 4 ? AF_INET : AF_INET6, ip, addr) == 1);
    return direct_config_match (cfg, udp, family, addr);
}

static void
test_valid (void)
{
    DirectConfig cfg;
    const char *basic =
        "direct-v1 1500 reject\n"
        "tcp 192.0.2.0/24 direct\n";
    const char *all =
        "direct-v1 1280 direct\n"
        "any 192.0.2.1/32 reject\n"
        "tcp 192.0.2.0/24 direct\n"
        "udp 198.51.100.0/24 reject\n"
        "udp 2001:db8:1::/48 reject\n"
        "any 2001:db8::/32 direct\n"
        "tcp 2001:db8:1::2/128 direct\n";

    CHECK (parse_ok (basic, &cfg));
    CHECK (cfg.mtu == 1500);
    CHECK (cfg.default_action == DIRECT_ACTION_REJECT);
    CHECK (cfg.rule_count == 1);
    CHECK (match (&cfg, 0, 4, "192.0.2.7") == DIRECT_ACTION_DIRECT);
    CHECK (match (&cfg, 1, 4, "192.0.2.7") == DIRECT_ACTION_REJECT);
    CHECK (match (&cfg, 0, 4, "192.0.3.7") == DIRECT_ACTION_REJECT);
    CHECK (match (&cfg, 0, 6, "2001:db8::1") == DIRECT_ACTION_REJECT);

    CHECK (parse_ok (all, &cfg));
    CHECK (cfg.mtu == 1280);
    CHECK (cfg.default_action == DIRECT_ACTION_DIRECT);
    CHECK (cfg.rule_count == 6);
    CHECK (match (&cfg, 0, 4, "192.0.2.1") == DIRECT_ACTION_REJECT);
    CHECK (match (&cfg, 1, 4, "192.0.2.1") == DIRECT_ACTION_REJECT);
    CHECK (match (&cfg, 0, 4, "192.0.2.9") == DIRECT_ACTION_DIRECT);
    CHECK (match (&cfg, 1, 4, "198.51.100.4") == DIRECT_ACTION_REJECT);
    CHECK (match (&cfg, 0, 4, "198.51.100.4") == DIRECT_ACTION_DIRECT);
    CHECK (match (&cfg, 0, 6, "2001:db8:dead::1") == DIRECT_ACTION_DIRECT);
    CHECK (match (&cfg, 1, 6, "2001:db8:1::1") == DIRECT_ACTION_REJECT);
    CHECK (match (&cfg, 0, 6, "2001:db8:1::1") == DIRECT_ACTION_DIRECT);
    CHECK (match (&cfg, 0, 6, "2001:db8:1::2") == DIRECT_ACTION_DIRECT);
    CHECK (match (&cfg, 1, 6, "2001:db8:1::2") == DIRECT_ACTION_REJECT);
    CHECK (match (&cfg, 0, 4, "0.0.0.0") == DIRECT_ACTION_DIRECT);

    /* Empty rules array and /0 prefixes are valid. */
    CHECK (parse_ok ("direct-v1 9000 reject\n", &cfg));
    CHECK (cfg.rule_count == 0);
    CHECK (match (&cfg, 0, 4, "203.0.113.9") == DIRECT_ACTION_REJECT);
    CHECK (parse_ok ("direct-v1 1500 reject\n"
                     "any 0.0.0.0/0 direct\n"
                     "any ::/0 reject\n",
                     &cfg));
    CHECK (match (&cfg, 0, 4, "203.0.113.9") == DIRECT_ACTION_DIRECT);
    CHECK (match (&cfg, 0, 6, "2001:db8::1") == DIRECT_ACTION_REJECT);
}

static void
test_invalid (void)
{
    char big[DIRECT_CONFIG_MAX_BYTES + 16];
    char rules[DIRECT_CONFIG_MAX_BYTES];
    size_t off;
    DirectConfig cfg;
    char err[256];

    CHECK (direct_config_parse ("", 0, &cfg, err, sizeof (err)) < 0);
    CHECK (parse_bad ("direct-v1 1500 reject"));
    CHECK (parse_bad ("direct-v1 1500 reject\r\n"));
    CHECK (parse_bad ("direct-v1 1500 reject\n\n"));
    CHECK (parse_bad ("direct-v1 1500 reject\n\n"
                      "tcp 192.0.2.0/24 direct\n"));
    CHECK (parse_bad ("direct-v1  1500 reject\n"));
    CHECK (parse_bad (" direct-v1 1500 reject\n"));
    CHECK (parse_bad ("direct-v1 1500 reject \n"));
    CHECK (parse_bad ("direct-v2 1500 reject\n"));
    CHECK (parse_bad ("direct-v1 1279 reject\n"));
    CHECK (parse_bad ("direct-v1 9001 reject\n"));
    CHECK (parse_bad ("direct-v1 01500 reject\n"));
    CHECK (parse_bad ("direct-v1 1500 proxy\n"));
    CHECK (parse_bad ("direct-v1 1500\n"));
    CHECK (parse_bad ("direct-v1 1500 reject extra\n"));
    CHECK (parse_bad ("direct-v1 1500 reject\n"
                      "tcp 192.0.2.0/24 proxy\n"));
    CHECK (parse_bad ("direct-v1 1500 reject\n"
                      "icmp 192.0.2.0/24 direct\n"));
    CHECK (parse_bad ("direct-v1 1500 reject\n"
                      "tcp 192.0.2.1/24 direct\n"));
    CHECK (parse_bad ("direct-v1 1500 reject\n"
                      "tcp 192.002.0.0/24 direct\n"));
    CHECK (parse_bad ("direct-v1 1500 reject\n"
                      "tcp 192.0.2.0/33 direct\n"));
    CHECK (parse_bad ("direct-v1 1500 reject\n"
                      "tcp 192.0.2.0/024 direct\n"));
    CHECK (parse_bad ("direct-v1 1500 reject\n"
                      "tcp 2001:DB8::/32 direct\n"));
    CHECK (parse_bad ("direct-v1 1500 reject\n"
                      "tcp 2001:0db8::/32 direct\n"));
    CHECK (parse_bad ("direct-v1 1500 reject\n"
                      "tcp 2001:db8::1/32 direct\n"));
    CHECK (parse_bad ("direct-v1 1500 reject\n"
                      "tcp 2001:db8::/129 direct\n"));
    CHECK (parse_bad ("direct-v1 1500 reject\n"
                      "tcp 2001:db8::/032 direct\n"));
    CHECK (parse_bad ("direct-v1 1500 reject\n"
                      "tcp 192.0.2.0 direct\n"));
    CHECK (parse_bad ("direct-v1 1500 reject\n"
                      "tcp 192.0.2.0/24 direct extra\n"));
    CHECK (parse_bad ("direct-v1 1500 reject\n"
                      "tcp 192.0.2.0/24\n"));
    CHECK (parse_bad ("direct-v1 1500 reject\n"
                      "\ttcp 192.0.2.0/24 direct\n"));
    CHECK (parse_bad ("direct-v1 1500 reject\n"
                      "tcp 192.0.2.0/24 direct\n\x80"));
    {
        const char nul[] = "direct-v1 1500 reject\n\0";
        CHECK (direct_config_parse (nul, sizeof (nul) - 1, &cfg, err,
                                    sizeof (err)) < 0);
    }

    off = (size_t)snprintf (rules, sizeof (rules),
                            "direct-v1 1500 reject\n");
    for (int i = 0; i < DIRECT_MAX_RULES + 1; i++) {
        off += (size_t)snprintf (
            rules + off, sizeof (rules) - off, "any 10.%d.%d.0/24 direct\n",
            (i / 256) & 0xff, i & 0xff);
        if (off >= sizeof (rules))
            break;
    }
    CHECK (direct_config_parse (rules, off, &cfg, err, sizeof (err)) < 0);
    CHECK (err[0] != '\0');

    memset (big, 'a', sizeof (big));
    CHECK (direct_config_parse (big, sizeof (big), &cfg, err, sizeof (err)) <
           0);
}

static void
test_runtime_and_guard (void)
{
    const char *cfg =
        "direct-v1 1500 reject\n"
        "any 192.0.2.0/24 direct\n";
    uint8_t a4[4] = { 192, 0, 2, 10 };
    DirectCounters c;
    char err[128];

    CHECK (direct_runtime_configure (cfg, strlen (cfg), err, sizeof (err)) == 0);
    CHECK (direct_runtime_match (0, 4, a4) == DIRECT_ACTION_DIRECT);
    CHECK (direct_runtime_match (1, 4, a4) == DIRECT_ACTION_DIRECT);
    direct_runtime_inc (DIRECT_COUNTER_TCP_DIRECT, 2);
    direct_runtime_inc (DIRECT_COUNTER_UDP_REPLY, 3);
    direct_runtime_udp_target_add (1);
    direct_runtime_counters_get (&c);
    CHECK (c.tcp_direct == 2);
    CHECK (c.udp_reply == 3);
    CHECK (c.udp_targets_active == 1);
    direct_runtime_clear ();
    CHECK (direct_runtime_match (0, 4, a4) == DIRECT_ACTION_REJECT);

    CHECK (!direct_guard_is_excluded (7));
    CHECK (direct_guard_mark_excluded (7) == 0);
    CHECK (direct_guard_is_excluded (7));
    CHECK (direct_guard_mark_excluded (7) == 0);
    direct_guard_clear_excluded (7);
    CHECK (!direct_guard_is_excluded (7));
    CHECK (direct_guard_mark_excluded (-1) < 0);
}

int
main (void)
{
    test_valid ();
    test_invalid ();
    test_runtime_and_guard ();
    if (failures) {
        fprintf (stderr, "%d config test(s) failed\n", failures);
        return 1;
    }
    printf ("config tests passed\n");
    return 0;
}
