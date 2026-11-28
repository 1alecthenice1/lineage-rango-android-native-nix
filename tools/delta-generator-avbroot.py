#!/usr/bin/env python3
"""delta_generator stand-in for native signing (sign-native.sh, 2026-11-26).

ota_from_target_files calls delta_generator in five ways. The slow one (building
the payload: compress ~6 GB of partition images) runs natively here with avbroot
(`avbroot payload pack`, Rust, all cores) instead of the x86 binary under QEMU;
the others are small. Anything this script does not fully understand — delta
OTAs, partial updates, VABC compression, unknown options — goes to the original
x86 delta_generator (DELTA_GENERATOR_X86), so nothing changes silently.

Modes (as called by releasetools/payload_signer.py + ota_utils.py):
  generate      --out_file --partition_names --new_partitions … → avbroot pack,
                signed with our release key (SIGN_PAYLOAD_KEY, .pk8)
  max sig size  --out_maximum_signature_size_file --private_key → key bytes
  hash          --in_file --signature_size --out_hash_file
                --out_metadata_hash_file → placeholders (the payload is
                already signed by avbroot; only our own payloads are accepted)
  insert        --in_file --out_file --payload_signature_file
                --metadata_signature_file → copy of our signed payload
  properties    --in_file --properties_file → FILE_HASH/SIZE, METADATA_HASH/SIZE

Correctness is checked after the OTA is built (tools/check-ota-payload.py): every
partition in the payload = the target-files image, signature = our key.
"""
import base64, hashlib, os, shutil, struct, subprocess, sys, tempfile

X86 = os.environ.get("DELTA_GENERATOR_X86", "")
LOG = os.environ.get("DELTA_GENERATOR_LOG", "")


def log(msg):
    print(f"delta_generator(avbroot): {msg}", file=sys.stderr, flush=True)
    if LOG:
        with open(LOG, "a") as f:
            f.write(msg + "\n")


def fallback(argv, why):
    log(f"→ x86 delta_generator ({why}): {' '.join(argv)}")
    if not X86:
        sys.exit("delta_generator(avbroot): no DELTA_GENERATOR_X86 for fallback")
    os.execv(X86, [X86] + argv)


def parse(argv):
    opts = {}
    for a in argv:
        if not a.startswith("--"):
            return None
        k, eq, v = a[2:].partition("=")
        opts[k] = v if eq else None
    return opts


def pairs(argv):
    """delta_generator takes both --k=v and --k v."""
    out, i = [], 0
    while i < len(argv):
        a = argv[i]
        if a.startswith("--") and "=" not in a and i + 1 < len(argv) and not argv[i + 1].startswith("--"):
            out.append(f"{a}={argv[i + 1]}"); i += 2
        else:
            out.append(a); i += 1
    return out


def read_kv(path):
    d = {}
    with open(path) as f:
        for line in f:
            line = line.strip()
            if line and not line.startswith("#") and "=" in line:
                k, v = line.split("=", 1)
                d[k] = v
    return d


def varint(b, i):
    r = s = 0
    while True:
        c = b[i]; i += 1
        r |= (c & 0x7F) << s; s += 7
        if not c & 0x80:
            return r, i


def apex_info(path):
    """META/apex_info.pb: ApexMetadata { repeated ApexInfo apex_info = 1 }."""
    b, i, out = open(path, "rb").read(), 0, []
    while i < len(b):
        key, i = varint(b, i)
        if key != (1 << 3 | 2):
            raise ValueError(f"apex_info.pb: unexpected field {key}")
        n, i = varint(b, i)
        m, j, a = b[i:i + n], 0, {}
        i += n
        while j < len(m):
            k, j = varint(m, j)
            f, t = k >> 3, k & 7
            if t == 2:
                l, j = varint(m, j); v = m[j:j + l]; j += l
            elif t == 0:
                v, j = varint(m, j)
            else:
                raise ValueError(f"apex_info.pb: wire type {t}")
            a[f] = v
        out.append(a)
    return out


def tq(s):
    return '"' + s.replace("\\", "\\\\").replace('"', '\\"') + '"'


def key_pem(pk8, tmp):
    pem = os.path.join(tmp, "payload-key.pem")
    subprocess.run(["openssl", "pkcs8", "-inform", "DER", "-nocrypt", "-in", pk8, "-out", pem],
                   check=True)
    os.chmod(pem, 0o600)
    return pem


def marker(path):
    return path + ".avbroot-signed"


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for c in iter(lambda: f.read(1 << 22), b""):
            h.update(c)
    return h.hexdigest()


def generate(o, argv):
    allowed = {"out_file", "partition_names", "new_partitions", "new_mapfiles",
               "new_postinstall_config_file", "dynamic_partition_info_file", "apex_info_file",
               "major_version", "max_timestamp", "partition_timestamps", "security_patch_level",
               "max_threads", "enable_zucchini", "enable_lz4diff", "enable_puffdiff"}
    unknown = set(o) - allowed
    if unknown:
        fallback(argv, f"options not handled here: {sorted(unknown)}")
    if o.get("major_version") != "2":
        fallback(argv, "payload major version ≠ 2")
    names = o["partition_names"].split(":")
    images = o["new_partitions"].split(":")
    if len(names) != len(images) or not all(images):
        fallback(argv, "partition/image lists don't line up")
    dpi = read_kv(o["dynamic_partition_info_file"]) if o.get("dynamic_partition_info_file") else {}
    if dpi.get("virtual_ab_compression") == "true" or dpi.get("virtual_ab_retrofit") == "true":
        fallback(argv, "VABC compression / retrofit not handled here")
    post = read_kv(o["new_postinstall_config_file"]) if o.get("new_postinstall_config_file") else {}
    ts = dict(p.split(":", 1) for p in o.get("partition_timestamps", "").split(",") if p)
    pk8 = os.environ.get("SIGN_PAYLOAD_KEY", "")
    avbroot = os.environ.get("SIGN_AVBROOT", "avbroot")
    if not os.path.isfile(pk8):
        fallback(argv, "no SIGN_PAYLOAD_KEY")

    lines = ["version = 2", "", "[manifest]", "block_size = 4096", "minor_version = 0"]
    if o.get("max_timestamp"):
        lines.append(f"max_timestamp = {int(o['max_timestamp'])}")
    if o.get("security_patch_level"):
        lines.append(f"security_patch_level = {tq(o['security_patch_level'])}")
    for n in names:
        lines += ["", "[[manifest.partitions]]", f"partition_name = {tq(n)}"]
        if post.get(f"RUN_POSTINSTALL_{n}") == "true":
            lines.append("run_postinstall = true")
            if f"POSTINSTALL_PATH_{n}" in post:
                lines.append(f"postinstall_path = {tq(post[f'POSTINSTALL_PATH_{n}'])}")
            if f"FILESYSTEM_TYPE_{n}" in post:
                lines.append(f"filesystem_type = {tq(post[f'FILESYSTEM_TYPE_{n}'])}")
            if post.get(f"POSTINSTALL_OPTIONAL_{n}") == "true":
                lines.append("postinstall_optional = true")
        if n in ts:
            lines.append(f"version = {tq(ts[n])}")
    if dpi.get("use_dynamic_partitions") == "true":
        lines += ["", "[manifest.dynamic_partition_metadata]"]
        if dpi.get("virtual_ab") == "true":
            lines.append("snapshot_enabled = true")
        for g in dpi.get("super_partition_groups", "").split():
            plist = dpi.get(f"super_{g}_partition_list", "").split()
            lines += ["", "[[manifest.dynamic_partition_metadata.groups]]", f"name = {tq(g)}",
                      f"size = {int(dpi[f'super_{g}_group_size'])}",
                      "partition_names = [" + ", ".join(tq(p) for p in plist) + "]"]
    if o.get("apex_info_file") and os.path.exists(o["apex_info_file"]):
        # copy only the fields present in the .pb (proto2: delta_generator leaves
        # absent ones unset, e.g. no is_compressed/decompressed_size when uncompressed)
        for a in apex_info(o["apex_info_file"]):
            lines += ["", "[[manifest.apex_info]]", f"package_name = {tq(a[1].decode())}"]
            if 2 in a:
                lines.append(f"version = {a[2]}")
            if 3 in a:
                lines.append(f"is_compressed = {'true' if a[3] else 'false'}")
            if 4 in a:
                lines.append(f"decompressed_size = {a[4]}")

    out = o["out_file"]
    with tempfile.TemporaryDirectory(dir=os.path.dirname(os.path.abspath(out))) as tmp:
        imgs = os.path.join(tmp, "payload_images"); os.mkdir(imgs)
        for n, src in zip(names, images):
            dst = os.path.join(imgs, n + ".img")
            with open(src, "rb") as f:
                sparse = f.read(4) == b"\x3a\xff\x26\xed"
            if sparse:
                subprocess.run(["simg2img", src, dst], check=True)
            else:
                os.symlink(os.path.abspath(src), dst)
        info = os.path.join(tmp, "payload.toml")
        with open(info, "w") as f:
            f.write("\n".join(lines) + "\n")
        shutil.copy(info, out + ".payload.toml")   # kept for the log / checks
        keydir = os.environ.get("SIGN_K") or tmp       # RAM (/dev/shm) when signing for real
        pem = key_pem(pk8, tempfile.mkdtemp(dir=keydir))
        try:
            log(f"avbroot payload pack: {len(names)} partitions → {out}")
            subprocess.run([avbroot, "payload", "pack", "-q", "--input-info", info,
                            "--input-images", imgs, "-k", pem, "-o", out], check=True)
        finally:
            os.remove(pem); os.rmdir(os.path.dirname(pem))
    with open(marker(out), "w") as f:
        f.write(sha256_file(out))


def ours(path):
    try:
        return open(marker(path)).read() == sha256_file(path)
    except FileNotFoundError:
        return False


def main():
    argv = sys.argv[1:]
    log("argv: " + " ".join(argv))
    o = parse(pairs(argv))
    if o is None:
        fallback(argv, "positional arguments")
    if "out_maximum_signature_size_file" in o and set(o) <= {"out_maximum_signature_size_file", "private_key"}:
        txt = subprocess.run(["openssl", "pkey", "-in", o["private_key"], "-noout", "-text"],
                             check=True, capture_output=True, text=True).stdout
        bits = int(txt.split("(", 1)[1].split(" bit", 1)[0])
        with open(o["out_maximum_signature_size_file"], "w") as f:
            f.write(f"{bits // 8}\n")
        return
    if "new_partitions" in o and "out_file" in o:
        if "old_partitions" in o or "is_partial_update" in o:
            fallback(argv, "delta or partial payload")
        return generate(o, argv)
    if set(o) == {"in_file", "signature_size", "out_hash_file", "out_metadata_hash_file"}:
        if not ours(o["in_file"]):
            fallback(argv, "payload not made by this script")
        for k in ("out_hash_file", "out_metadata_hash_file"):
            with open(o[k], "wb") as f:
                f.write(bytes(32))
        return
    if set(o) == {"in_file", "out_file", "signature_size", "metadata_signature_file", "payload_signature_file"}:
        if not ours(o["in_file"]):
            fallback(argv, "payload not made by this script")
        shutil.copyfile(o["in_file"], o["out_file"])
        shutil.copyfile(marker(o["in_file"]), marker(o["out_file"]))
        log(f"kept avbroot's signature (same key): {o['out_file']}")
        return
    if set(o) == {"in_file", "properties_file"}:
        p = o["in_file"]
        with open(p, "rb") as f:
            head = f.read(24)
            magic, ver, msize = struct.unpack(">4sQQ", head[:20])
            if magic != b"CrAU" or ver != 2:
                fallback(argv, "not a v2 payload")
            meta = head + f.read(msize)
        size = os.path.getsize(p)
        fh = hashlib.sha256()
        with open(p, "rb") as f:
            for c in iter(lambda: f.read(1 << 22), b""):
                fh.update(c)
        with open(o["properties_file"], "w") as f:
            f.write(f"FILE_HASH={base64.b64encode(fh.digest()).decode()}\n"
                    f"FILE_SIZE={size}\n"
                    f"METADATA_HASH={base64.b64encode(hashlib.sha256(meta).digest()).decode()}\n"
                    f"METADATA_SIZE={len(meta)}\n")
        return
    fallback(argv, "mode not handled here")


if __name__ == "__main__":
    main()
