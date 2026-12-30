#!/usr/bin/env python3
"""Reject legacy native binaries/classes; retain independent rule data and both new SOs."""
import argparse, hashlib, pathlib, sys, zipfile
p=argparse.ArgumentParser();p.add_argument('apk');p.add_argument('--abi',required=True);p.add_argument('--assets',type=pathlib.Path);a=p.parse_args()
errors=[]
with zipfile.ZipFile(a.apk) as z:
    names=set(z.namelist())
    for n in names:
        if n.startswith('lib/') and n.rsplit('/',1)[-1] in {'libgojni.so','libhev-socks5-tunnel.so','libhevsockstun.so'}: errors.append('legacy runtime: '+n)
        if n.startswith('classes') and n.endswith('.dex'):
            b=z.read(n)
            if b'Llibv2ray/' in b or b'Lgo/Seq;' in b: errors.append('legacy Java binding: '+n)
    for so in ('libdirectcore.so','libdcengine.so'):
        if f'lib/{a.abi}/{so}' not in names: errors.append('missing '+so)
    for data in ('geosite.dat','geoip.dat','geoip-only-cn-private.dat'):
        n='assets/'+data
        if n not in names: errors.append('missing rule data '+n); continue
        if a.assets is not None and hashlib.sha256(z.read(n)).digest()!=hashlib.sha256((a.assets/data).read_bytes()).digest(): errors.append('rule data digest mismatch '+n)
if errors:
    print('\n'.join(errors));sys.exit(1)
print('PASS: independent core only; rule data and two native libraries preserved')
