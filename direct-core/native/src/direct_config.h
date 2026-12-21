/*
 * Strict direct-v1 configuration parser and rule matcher.
 * ASCII format, one record per LF-terminated line:
 *   direct-v1 <mtu> <direct|reject>\n
 *   <tcp|udp|any> <canonical-cidr> <direct|reject>\n
 */
#ifndef DIRECT_CONFIG_H
#define DIRECT_CONFIG_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define DIRECT_MAX_RULES 256
#define DIRECT_LINE_MAX 512
#define DIRECT_CONFIG_MAX_BYTES 65536
#define DIRECT_MTU_MIN 1280
#define DIRECT_MTU_MAX 9000

enum
{
    DIRECT_NET_TCP = 1 << 0,
    DIRECT_NET_UDP = 1 << 1,
    DIRECT_NET_ANY = DIRECT_NET_TCP | DIRECT_NET_UDP,
};

enum
{
    DIRECT_ACTION_REJECT = 0,
    DIRECT_ACTION_DIRECT = 1,
};

typedef struct
{
    uint8_t family; /* 4 or 6 */
    uint8_t prefix; /* 0..32 or 0..128 */
    uint8_t network;
    uint8_t action;
    uint8_t addr[16]; /* network byte order; IPv4 in first 4 bytes */
} DirectRule;

typedef struct
{
    uint16_t mtu;
    uint8_t default_action;
    uint16_t rule_count;
    DirectRule rules[DIRECT_MAX_RULES];
} DirectConfig;

int direct_config_parse (const char *buf, size_t len, DirectConfig *out,
                         char *err, size_t err_len);
int direct_config_load_file (const char *path, DirectConfig *out, char *err,
                             size_t err_len);
int direct_config_match (const DirectConfig *cfg, int is_udp, int family,
                         const void *addr);
const char *direct_config_action_name (int action);
const char *direct_config_network_name (int network);

#ifdef __cplusplus
}
#endif

#endif /* DIRECT_CONFIG_H */
