#!/usr/bin/env python3
"""Recover pinned data-only assets from an approved data directory/archive, or prior APK/AAR.
No native code, classes or dependencies are copied. Normal direct builds need only the
resulting data files, not the archive or any legacy core.
"""
import hashlib, pathlib, sys, zipfile
base=pathlib.Path(__file__).resolve().parent
if len(sys.argv)!=2: sys.exit('usage: import-rule-data.py <data-directory-or-archive>')
source=pathlib.Path(sys.argv[1]);dest=base.parent/'V2rayNG/app/src/directCoreTest/assets'
entries=[line.split() for line in (base/'rule-data.sha256').read_text().splitlines() if line.strip()]
with zipfile.ZipFile(source) if source.is_file() else __import__('contextlib').nullcontext() as z:
    data={name: (z.read('assets/'+name) if z else (source/name).read_bytes()) for digest,name in entries}
    for digest,name in entries:
        if hashlib.sha256(data[name]).hexdigest()!=digest: sys.exit('data digest mismatch: '+name)
    dest.mkdir(parents=True,exist_ok=True)
    for name,body in data.items(): (dest/name).write_bytes(body)
print('Imported verified rule data only')
