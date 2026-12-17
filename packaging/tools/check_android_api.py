#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Check compiled .class files for method/class refs missing from android.jar."""
import os, struct, sys, zipfile

def parse_cp(data):
    assert data[:4] == b'\xca\xfe\xba\xbe'
    minor, major, count = struct.unpack_from('>HHH', data, 4)
    pos = 10
    cp = [None] * count
    i = 1
    while i < count:
        tag = data[pos]; pos += 1
        if tag == 1:
            l = struct.unpack_from('>H', data, pos)[0]; pos += 2
            cp[i] = ('utf8', data[pos:pos+l].decode('utf-8', 'replace')); pos += l
        elif tag in (3, 4): cp[i] = (tag, data[pos:pos+4]); pos += 4
        elif tag in (5, 6): cp[i] = (tag, data[pos:pos+8]); pos += 8; i += 1
        elif tag in (7, 8, 16, 19, 20): cp[i] = (tag, struct.unpack_from('>H', data, pos)[0]); pos += 2
        elif tag in (9, 10, 11, 12, 17, 18):
            cp[i] = (tag, struct.unpack_from('>HH', data, pos)); pos += 4
        elif tag == 15: cp[i] = (tag, data[pos:pos+3]); pos += 3
        else: raise ValueError(f'tag {tag} at {pos}')
        i += 1
    return cp, pos

def cname(cp, idx):
    e = cp[idx]
    if e and e[0] == 7:
        return cp[e[1]][1]
    return None

def utf(cp, idx):
    return cp[idx][1]

def parse_class(data):
    cp, pos = parse_cp(data)
    access, this_c, super_c = struct.unpack_from('>HHH', data, pos); pos += 6
    icount = struct.unpack_from('>H', data, pos)[0]; pos += 2
    ifaces = [cname(cp, struct.unpack_from('>H', data, pos + 2*k)[0]) for k in range(icount)]
    pos += 2 * icount
    fields = set(); methods = set()
    for is_method in (False, True):
        n = struct.unpack_from('>H', data, pos)[0]; pos += 2
        for _ in range(n):
            acc, name_i, desc_i, ac = struct.unpack_from('>HHHH', data, pos); pos += 8
            name = utf(cp, name_i); desc = utf(cp, desc_i)
            if is_method: methods.add((name, desc))
            else: fields.add((name, desc))
            for _ in range(ac):
                an_i, alen = struct.unpack_from('>HI', data, pos); pos += 6 + alen
    refs = []
    for i, e in enumerate(cp):
        if not e: continue
        if e[0] in (9, 10, 11):
            nt = cp[e[1][1]]
            refs.append(('method' if e[0] in (10, 11) else 'field', cname(cp, e[1][0]), utf(cp, nt[1][0]), utf(cp, nt[1][1])))
    return {'cp': cp, 'this': cname(cp, this_c), 'super': cname(cp, super_c) if super_c else None,
            'ifaces': ifaces, 'fields': fields, 'methods': methods, 'refs': refs}

def main():
    android_jar = sys.argv[1]; class_dirs = sys.argv[2:]
    z = zipfile.ZipFile(android_jar)
    names = set(z.namelist())
    cache = {}
    def load(c):
        if c in cache: return cache[c]
        path = c + '.class'
        if path not in names: cache[c] = None; return None
        info = parse_class(z.read(path)); cache[c] = info; return info
    def has_member(c, kind, name, desc, depth=0):
        if depth > 12 or c is None: return False
        info = load(c)
        if info is None: return c.startswith('java/') is False  # unknown non-java class -> don't report
        table = info['methods'] if kind == 'method' else info['fields']
        if (name, desc) in table: return True
        # ignore desc mismatch on inherited generic erasure? check name-only only if desc differs rarely; require exact
        if has_member(info['super'], kind, name, desc, depth+1): return True
        for it in info['ifaces']:
            if has_member(it, kind, name, desc, depth+1): return True
        return False
    missing = {}
    scanned = 0
    for root in class_dirs:
        for dp, _, fs in os.walk(root):
            for f in fs:
                if not f.endswith('.class'): continue
                data = open(os.path.join(dp, f), 'rb').read()
                info = parse_class(data); scanned += 1
                owner = info['this']
                for kind, cls, name, desc in info['refs']:
                    if cls is None or cls.startswith('[') or cls.startswith('com/nekoalbum/'): continue
                    # class exists?
                    if cls + '.class' not in names:
                        # arrays / primitives / generated
                        missing.setdefault(('class', cls, '', ''), set()).add(owner)
                        continue
                    if kind == 'method':
                        if not has_member(cls, 'method', name, desc):
                            missing.setdefault((kind, cls, name, desc), set()).add(owner)
                    else:
                        if not has_member(cls, 'field', name, desc):
                            missing.setdefault((kind, cls, name, desc), set()).add(owner)
    print(f'scanned {scanned} classes; missing {len(missing)} refs:')
    for (kind, cls, name, desc), owners in sorted(missing.items()):
        print(f'  [{kind}] {cls}.{name}{desc}  <- {sorted(owners)[:3]}')

if __name__ == '__main__':
    main()
