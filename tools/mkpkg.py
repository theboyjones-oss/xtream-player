#!/usr/bin/env python3
"""Build a macOS flat installer package (.pkg) on any machine, no Mac needed.

  mkpkg.py build ROOT SCRIPTS ID VERSION OUT.pkg --mkbom /path/to/mkbom
  mkpkg.py check OUT.pkg          # re-reads the package and verifies every checksum

The .pkg is a xar archive holding Bom, Payload (gzip'd odc cpio of ROOT),
Scripts (gzip'd odc cpio of SCRIPTS) and PackageInfo - the same layout pkgbuild makes.
Bom is made by mkbom (bomutils). Files are owned root:admin (0:80) like an app in /Applications.
"""
import gzip, hashlib, io, os, stat, struct, subprocess, sys, time, zlib
from xml.sax.saxutils import escape

UID, GID = 0, 80


def cpio_odc(root, top_mode=None):
    """gzip'd odc cpio of the tree under root, paths like ./a/b, directories first."""
    out = io.BytesIO()
    ino = [0]
    nfiles = [0]
    kbytes = [0]

    def entry(name, mode, data=b"", uid=UID, gid=GID):
        ino[0] += 1
        nm = name.encode() + b"\0"
        hdr = "070707%06o%06o%06o%06o%06o%06o%06o%011o%06o%011o" % (
            0, ino[0], mode, uid, gid, 1, 0, int(time.time()), len(nm), len(data))
        out.write(hdr.encode() + nm + data)

    entry(".", top_mode if top_mode is not None else 0o40755, uid=0, gid=0)
    for d, dirs, files in os.walk(root):
        dirs.sort(); files.sort()
        rel = os.path.relpath(d, root)
        for n in dirs:
            p = os.path.join(d, n)
            name = "./" + os.path.normpath(os.path.join(rel, n))
            mode = stat.S_IMODE(os.lstat(p).st_mode)
            if name == "./Applications":
                mode = 0o775            # match macOS's own /Applications
            entry(name, stat.S_IFDIR | mode)
            nfiles[0] += 1
        for n in files:
            p = os.path.join(d, n)
            st = os.lstat(p)
            if stat.S_ISLNK(st.st_mode):
                entry("./" + os.path.normpath(os.path.join(rel, n)), stat.S_IFLNK | 0o755, os.readlink(p).encode())
            else:
                data = open(p, "rb").read()
                mode = 0o755 if st.st_mode & 0o111 else 0o644
                entry("./" + os.path.normpath(os.path.join(rel, n)), stat.S_IFREG | mode, data)
                kbytes[0] += (len(data) + 1023) // 1024
            nfiles[0] += 1
    entry("TRAILER!!!", 0, uid=0, gid=0)
    raw = out.getvalue()
    return gzip.compress(raw, 9, mtime=0), nfiles[0], kbytes[0]


def xar(members, out_path):
    """Write a xar archive. members: list of (name, bytes), stored uncompressed."""
    heap = io.BytesIO()
    heap.write(b"\0" * 20)                       # TOC checksum goes first
    now = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    files_xml = []
    for i, (name, data) in enumerate(members, 1):
        off = heap.tell()
        heap.write(data)
        h = hashlib.sha1(data).hexdigest()
        files_xml.append(
            f'<file id="{i}"><data><length>{len(data)}</length><offset>{off}</offset><size>{len(data)}</size>'
            f'<encoding style="application/octet-stream"/>'
            f'<extracted-checksum style="sha1">{h}</extracted-checksum>'
            f'<archived-checksum style="sha1">{h}</archived-checksum></data>'
            f'<ctime>{now}</ctime><mtime>{now}</mtime><atime>{now}</atime>'
            f'<group>wheel</group><gid>0</gid><user>root</user><uid>0</uid>'
            f'<mode>0644</mode><type>file</type><name>{escape(name)}</name></file>')
    toc = ('<?xml version="1.0" encoding="UTF-8"?>\n<xar><toc>'
           '<checksum style="sha1"><offset>0</offset><size>20</size></checksum>'
           f'<creation-time>{now}</creation-time>' + "".join(files_xml) + '</toc></xar>').encode()
    ctoc = zlib.compress(toc, 9)
    heap_b = bytearray(heap.getvalue())
    heap_b[0:20] = hashlib.sha1(ctoc).digest()
    hdr = struct.pack(">4sHHQQI", b"xar!", 28, 1, len(ctoc), len(toc), 1)
    with open(out_path, "wb") as f:
        f.write(hdr + ctoc + bytes(heap_b))


def build(root, scripts, ident, version, out, mkbom):
    payload, nfiles, kbytes = cpio_odc(root)
    scr, _, _ = cpio_odc(scripts)
    bom = out + ".Bom"
    subprocess.run([mkbom, "-u", str(UID), "-g", str(GID), root, bom], check=True)
    bom_b = open(bom, "rb").read(); os.remove(bom)
    sc = "".join(f'<{n} file="./{n}"/>' for n in ("preinstall", "postinstall")
                 if os.path.exists(os.path.join(scripts, n)))
    info = (f'<?xml version="1.0" encoding="utf-8"?>\n'
            f'<pkg-info overwrite-permissions="true" relocatable="false" identifier="{escape(ident)}" '
            f'postinstall-action="none" version="{escape(version)}" format-version="2" '
            f'generator-version="PanGaze-mkpkg" install-location="/" auth="root">\n'
            f'    <payload numberOfFiles="{nfiles}" installKBytes="{kbytes}"/>\n'
            f'    <bundle-version/>\n    <upgrade-bundle/>\n    <update-bundle/>\n'
            f'    <atomic-update-bundle/>\n    <strict-identifier/>\n    <relocate/>\n'
            f'    <scripts>{sc}</scripts>\n</pkg-info>\n').encode()
    xar([("Bom", bom_b), ("Payload", payload), ("Scripts", scr), ("PackageInfo", info)], out)
    print(f"{out}: {os.path.getsize(out)} bytes, {nfiles} items, {kbytes} KB installed")


def read_cpio(gz):
    raw = gzip.decompress(gz); i = 0; items = []
    while True:
        assert raw[i:i + 6] == b"070707", "bad cpio header at %d" % i
        mode = int(raw[i + 18:i + 24], 8); uid = int(raw[i + 24:i + 30], 8); gid = int(raw[i + 30:i + 36], 8)
        ns = int(raw[i + 59:i + 65], 8); fs = int(raw[i + 65:i + 76], 8)
        name = raw[i + 76:i + 76 + ns - 1].decode(); i += 76 + ns
        data = raw[i:i + fs]; i += fs
        if name == "TRAILER!!!":
            return items
        items.append((name, mode, uid, gid, data))


def check(path):
    b = open(path, "rb").read()
    magic, hs, ver, cl, ul, alg = struct.unpack(">4sHHQQI", b[:28])
    assert magic == b"xar!" and hs == 28 and ver == 1 and alg == 1, "bad xar header"
    ctoc = b[28:28 + cl]; toc = zlib.decompress(ctoc).decode(); heap = 28 + cl
    assert len(toc) == ul
    assert b[heap:heap + 20] == hashlib.sha1(ctoc).digest(), "TOC checksum wrong"
    import xml.etree.ElementTree as ET
    files = {}
    for f in ET.fromstring(toc).iter("file"):
        d = f.find("data"); off = int(d.find("offset").text); ln = int(d.find("length").text)
        data = b[heap + off:heap + off + ln]
        assert hashlib.sha1(data).hexdigest() == d.find("archived-checksum").text, f.find("name").text
        files[f.find("name").text] = data
    assert set(files) == {"Bom", "Payload", "Scripts", "PackageInfo"}, files.keys()
    assert files["Bom"][:8] == b"BOMStore", "Bom isn't a BOM file"
    ET.fromstring(files["PackageInfo"])
    pay = read_cpio(files["Payload"]); scr = read_cpio(files["Scripts"])
    print(files["PackageInfo"].decode())
    print("Payload: %d items; Scripts: %s" % (len(pay), [n for n, *_ in scr]))
    for n, mode, uid, gid, data in pay:
        if stat.S_ISREG(mode) and mode & 0o111:
            print("  executable:", n)
    return files, pay, scr


if __name__ == "__main__":
    a = sys.argv[1:]
    if a and a[0] == "build" and len(a) == 8 and a[6] == "--mkbom":
        build(a[1], a[2], a[3], a[4], a[5], a[7])
    elif a and a[0] == "check" and len(a) == 2:
        check(a[1]); print("package OK")
    else:
        sys.exit(__doc__)
