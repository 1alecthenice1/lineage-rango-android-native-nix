#!/usr/bin/env python3
"""Check an OTA's payload against the target-files it was made from:
   ./check-ota-payload.py <ota.zip> <target_files.zip> [--extract <payload-dumper-go>]

Every partition the payload installs must be byte-identical to the target-files
image (IMAGES/ or RADIO/, sparse images expanded): the manifest's
new_partition_info (size + SHA-256 of the whole partition, what update_engine
checks after writing) is compared with the image itself. That the payload data
really produces those hashes, and that it is signed with our key, is checked
with --extract: the payload is unpacked by an independent reader (payload-dumper-go)
and every unpacked partition hashed again; the signatures by AOSP's
check_ota_package_signature (sign-inner.sh). Added 2026-11-26 with the
native payload packing (tools/delta-generator-avbroot.py); runs for every build.
"""
import hashlib, os, struct, subprocess, sys, tempfile, zipfile


def varint(b, i):
    r = s = 0
    while True:
        c = b[i]; i += 1
        r |= (c & 0x7F) << s; s += 7
        if not c & 0x80:
            return r, i


def fields(b):
    i = 0
    while i < len(b):
        k, i = varint(b, i)
        f, t = k >> 3, k & 7
        if t == 0:
            v, i = varint(b, i)
        elif t == 2:
            n, i = varint(b, i); v = b[i:i + n]; i += n
        elif t == 1:
            v = b[i:i + 8]; i += 8
        elif t == 5:
            v = b[i:i + 4]; i += 4
        else:
            raise ValueError(f"wire type {t}")
        yield f, v


def manifest_partitions(payload):
    magic, ver, msize = struct.unpack(">4sQQ", payload.read(20))
    if magic != b"CrAU" or ver != 2:
        raise SystemExit("not a v2 payload")
    payload.read(4)                                  # metadata signature size
    out = {}
    for f, v in fields(payload.read(msize)):
        if f != 13:                                  # DeltaArchiveManifest.partitions
            continue
        name, size, digest = None, None, None
        for pf, pv in fields(v):
            if pf == 1:
                name = pv.decode()
            elif pf == 7:                            # new_partition_info
                for qf, qv in fields(pv):
                    if qf == 1:
                        size = qv
                    elif qf == 2:
                        digest = qv.hex()
        out[name] = (size, digest)
    return out


def image_digest(z, name):
    h, n = hashlib.sha256(), 0
    with z.open(name) as f:
        head = f.read(28)
        if head[:4] != b"\x3a\xff\x26\xed":
            h.update(head); n += len(head)
            for c in iter(lambda: f.read(1 << 22), b""):
                h.update(c); n += len(c)
            return n, h.hexdigest()
        _, _, _, fhs, chs, blk, _, chunks, _ = struct.unpack("<IHHHHIIII", head)
        f.read(fhs - 28)
        zero = bytes(blk)
        for _ in range(chunks):
            ctype, _, csz, tsz = struct.unpack("<HHII", f.read(12)); f.read(chs - 12)
            if ctype == 0xCAC1:                      # raw
                left = csz * blk
                while left:
                    c = f.read(min(left, 1 << 22)); h.update(c); left -= len(c)
            elif ctype == 0xCAC2:                    # fill
                block = f.read(4) * (blk // 4)
                for _ in range(csz):
                    h.update(block)
            elif ctype == 0xCAC3:                    # don't care = zeros after flashing
                for _ in range(csz):
                    h.update(zero)
            elif ctype == 0xCAC4:                    # crc32
                f.read(4); continue
            else:
                raise SystemExit(f"{name}: unknown sparse chunk {ctype:#x}")
            n += csz * blk
        return n, h.hexdigest()


def extract_check(ota, parts, dumper):
    work = os.environ.get("TMPDIR") or os.path.dirname(os.path.abspath(ota))
    with tempfile.TemporaryDirectory(dir=work) as d:
        with zipfile.ZipFile(ota) as oz:
            oz.extract("payload.bin", d)
        subprocess.run([dumper, "-c", str(os.cpu_count() or 4), "-o", os.path.join(d, "x"),
                        os.path.join(d, "payload.bin")], check=True, stdout=subprocess.DEVNULL)
        bad = 0
        for part, (size, digest) in sorted(parts.items()):
            f = os.path.join(d, "x", part + ".img")
            h = hashlib.sha256()
            with open(f, "rb") as fp:
                for c in iter(lambda: fp.read(1 << 22), b""):
                    h.update(c)
            if (os.path.getsize(f), h.hexdigest()) != (size, digest):
                print(f"  ✗ {part}: unpacked data ≠ manifest"); bad += 1
        if bad:
            raise SystemExit(f"✗ {bad} unpacked partitions differ from the manifest")
        print(f"✓ payload unpacked independently (payload-dumper-go): all {len(parts)} partitions = manifest")


def main():
    ota, tf = sys.argv[1], sys.argv[2]
    dumper = sys.argv[4] if len(sys.argv) > 4 and sys.argv[3] == "--extract" else None
    with zipfile.ZipFile(ota) as oz, oz.open("payload.bin") as p:
        parts = manifest_partitions(p)
    z = zipfile.ZipFile(tf)
    names = set(z.namelist())
    bad = 0
    for part, (size, digest) in sorted(parts.items()):
        src = next((d + part + ".img" for d in ("IMAGES/", "RADIO/") if d + part + ".img" in names), None)
        if not src:
            print(f"  ✗ {part}: no image in the target-files"); bad += 1; continue
        n, d = image_digest(z, src)
        if (n, d) != (size, digest):
            print(f"  ✗ {part}: payload {size} B {digest[:16]}… ≠ {src} {n} B {d[:16]}…"); bad += 1
    if bad:
        raise SystemExit(f"✗ {bad} of {len(parts)} partitions in the payload differ from the target-files")
    print(f"✓ all {len(parts)} partitions in the payload = target-files images (size + SHA-256)")
    if dumper:
        extract_check(ota, parts, dumper)


if __name__ == "__main__":
    main()
