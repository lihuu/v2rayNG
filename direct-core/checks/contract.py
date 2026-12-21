"""Compare the actual Go compiler, C parser and reference IP matcher."""
import ctypes as c
import ipaddress
import json
import random
import subprocess
import sys

lib = c.CDLL(sys.argv[2])
lib.direct_runtime_configure.argtypes = [c.c_char_p, c.c_size_t, c.c_char_p, c.c_size_t]
lib.direct_runtime_match.argtypes = [c.c_int, c.c_int, c.c_char_p]
rng = random.Random(901)
actions = ['reject', 'direct']
networks = ['any', 'tcp', 'udp']


def check(rules, default):
    config = dict(version=1, mtu=1500, rules=rules, default=default)
    text = subprocess.check_output([sys.argv[1]], input=json.dumps(config).encode())
    err = c.create_string_buffer(256)
    if lib.direct_runtime_configure(text, len(text), err, len(err)) != 0:
        raise AssertionError((err.value, text[:150]))
    parsed = [(ipaddress.ip_network(r['cidr']), r['network'], r['action']) for r in rules]
    for subnet, _, _ in parsed:
        for address in (subnet.network_address, subnet.broadcast_address):
            for protocol in ('udp', 'tcp'):
                expect = next((act for sn, net, act in parsed
                               if net in ('any', protocol) and address in sn), default)
                result = lib.direct_runtime_match(protocol == 'udp', address.version, address.packed)
                if result != actions.index(expect):
                    raise AssertionError((address, protocol, result, expect))
    lib.direct_runtime_clear()


def rule(cidr):
    return dict(cidr=cidr, action=rng.choice(actions), network=rng.choice(networks))


check([], 'reject')
check([rule(x) for x in ('::1/128', '::2:3/128', '::/0', '0.0.0.0/0')], 'reject')
for count in [1, 32, 256]:
    rules = []
    for _ in range(count):
        address = rng.choice([ipaddress.IPv4Address, ipaddress.IPv6Address])
        width = 32 if address == ipaddress.IPv4Address else 128
        prefix = rng.randint(0, width)
        addr = address(rng.getrandbits(width))
        rules.append(rule(str(ipaddress.ip_network((addr, prefix), strict=False))))
    for default in actions:
        check(rules, default)
print('Go to native policy contract passed')
