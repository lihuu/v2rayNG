#ifndef DIRECT_RELAY_H
#define DIRECT_RELAY_H
#include <stdint.h>

int direct_relay_begin (const char *json, char *plan, int capacity);
void direct_relay_end (void);
int direct_relay_active (void);
int direct_relay_open (int udp, int family, const void *ip, uint16_t port);

#endif
