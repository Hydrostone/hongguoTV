import sys, zipfile, os, struct

src, dst = sys.argv[1], sys.argv[2]
dexes = sys.argv[3:]  # name=path

replace = {}
for item in dexes:
    name, path = item.split('=', 1)
    replace[name] = path

def is_signature(name):
    up = name.upper()
    if not up.startswith('META-INF/'):
        return False
    base = up.split('/')[-1]
    return base == 'MANIFEST.MF' or base.endswith('.SF') or base.endswith('.RSA') or base.endswith('.DSA') or base.startswith('CERT')

def write_entry(zout, name, data, compress_type, external_attr=0, date_time=None):
    zi = zipfile.ZipInfo(name, date_time=date_time) if date_time else zipfile.ZipInfo(name)
    zi.compress_type = compress_type
    zi.external_attr = external_attr
    if compress_type == zipfile.ZIP_STORED:
        align = 4096 if name.endswith('.so') else 4
        off = zout.fp.tell()
        header = 30 + len(name.encode('utf-8')) + 4  # fixed part incl. padding extra header
        payload = (-(off + header)) % align
        zi.extra = struct.pack('<HH', 0xD935, payload) + b'\x00' * payload
    zout.writestr(zi, data)

tmp = dst + '.tmp'
with zipfile.ZipFile(src, 'r') as zin:
    with zipfile.ZipFile(tmp, 'w') as zout:
        for info in zin.infolist():
            name = info.filename
            if is_signature(name):
                continue
            if name in replace:
                with open(replace[name], 'rb') as f:
                    data = f.read()
                write_entry(zout, name, data, zipfile.ZIP_STORED, info.external_attr, info.date_time)
            else:
                data = zin.read(name)
                write_entry(zout, name, data, info.compress_type, info.external_attr, info.date_time)
        existing = set(i.filename for i in zin.infolist())
        for name, path in replace.items():
            if name in existing:
                continue
            cmd = name.startswith('classes') and name.endswith('.dex')
            with open(path, 'rb') as f:
                data = f.read()
            write_entry(zout, name, data, zipfile.ZIP_STORED if cmd else zipfile.ZIP_DEFLATED)

if os.path.exists(dst):
    os.remove(dst)
os.rename(tmp, dst)
print('repacked ->', dst)
