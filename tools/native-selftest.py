#!/usr/bin/env python3
"""Which native tools may replace otatools' x86 ones for THIS build?
   native-selftest.py <otatools dir> <native tools dir> <target_files.zip>
Prints the approved tool names, one per line (stdout); details on stderr.

Each candidate runs side by side with the build's own x86 tool (QEMU) on real
input from this build, and is approved only if the output is byte-identical:
  soong_zip, zip2zip, merge_zips   zip a sample tree (3 compression levels), filter, merge
  debugfs_static                   deapexer extract + list -Z of two APEXes
  mke2fs, e2fsdroid, resize2fs     apexer rebuilds an APEX payload image (the re-pack
                                   sign_target_files_apks does for APEXes with APKs),
                                   signed with a throwaway key
Anything not approved keeps running as x86 under QEMU. (steps/sign-native.sh, 2026-11-26)
"""
import filecmp, os, shutil, subprocess, sys, tempfile, zipfile

OT, NAT, TF = sys.argv[1:4]
XB = os.path.join(OT, "bin")          # x86 originals still in place at this point
work = tempfile.mkdtemp(prefix="selftest-")
approved = []


def log(m):
    print(f"selftest: {m}", file=sys.stderr, flush=True)


def run(cmd, **kw):
    return subprocess.run(cmd, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, **kw)


def same_files(a, b):
    with open(a, "rb") as fa, open(b, "rb") as fb:
        while True:
            x, y = fa.read(1 << 20), fb.read(1 << 20)
            if x != y:
                return False
            if not x:
                return True


def tree(d):
    out = []
    for root, dirs, files in os.walk(d):
        for n in sorted(dirs + files):
            p = os.path.join(root, n)
            st = os.lstat(p)
            kind = "l" if os.path.islink(p) else "d" if os.path.isdir(p) else "f"
            extra = os.readlink(p) if kind == "l" else ""
            if kind == "f":
                with open(p, "rb") as f:
                    import hashlib; extra = hashlib.sha256(f.read()).hexdigest()
            out.append((os.path.relpath(p, d), kind, st.st_mode & 0o7777, extra))
    return sorted(out)


def root(nat):
    # a fake otatools root whose bin/ is a symlink farm: mkuserimg_mke2fs calls its
    # SIBLINGS (dirname of its own path) — swapping only PATH tests nothing
    # (2026-11-26: that blind spot let a native mke2fs through)
    r = os.path.join(work, "root-" + ("-".join(sorted(nat)) or "x86"))
    if not os.path.isdir(r):
        os.makedirs(os.path.join(r, "bin"))
        for d in ("releasetools", "lib64", "framework"):
            if os.path.exists(os.path.join(OT, d)):
                os.symlink(os.path.join(OT, d), os.path.join(r, d))
        for f in os.listdir(XB):
            src = f"{NAT}/{f}" if f in nat else os.path.join(XB, f)
            os.symlink(src, os.path.join(r, "bin", f))
    return r


def go_tools():
    src = os.path.join(OT, "releasetools")
    ok = True
    for lvl in ([], ["-L", "9"], ["-L", "0"]):
        a, b = os.path.join(work, "a.zip"), os.path.join(work, "b.zip")
        run([f"{XB}/soong_zip", *lvl, "-o", a, "-C", src, "-D", src])
        run([f"{NAT}/soong_zip", *lvl, "-o", b, "-C", src, "-D", src])
        ok &= same_files(a, b)
    if ok:
        approved.append("soong_zip")
    log(f"soong_zip: {'identical' if ok else 'DIFFERENT'}")
    a = os.path.join(work, "a.zip")
    for t, args in (("zip2zip", lambda o: ["-i", a, "-o", o, "*.py"]),
                    ("merge_zips", lambda o: [o, a, a])):
        x, n = os.path.join(work, f"{t}.x"), os.path.join(work, f"{t}.n")
        run([f"{XB}/{t}", *args(x)]); run([f"{NAT}/{t}", *args(n)])
        r = same_files(x, n)
        if r:
            approved.append(t)
        log(f"{t}: {'identical' if r else 'DIFFERENT'}")


def apexes():
    z = zipfile.ZipFile(TF)
    names = [n for n in z.namelist() if n.startswith("SYSTEM/apex/") and n.endswith((".apex", ".capex"))]
    pick = {}
    for n in names:
        pick.setdefault(n.endswith(".capex"), n)
    out = []
    for n in pick.values():
        p = os.path.join(work, os.path.basename(n))
        with z.open(n) as s, open(p, "wb") as d:
            shutil.copyfileobj(s, d)
        if p.endswith(".capex"):
            q = p[:-6] + ".apex"
            run([f"{XB}/deapexer", "decompress", "--input", p, "--output", q]); p = q
        out.append(p)
    return out, z, names


def debugfs(apex_files):
    ok = True
    for p in apex_files:
        res = {}
        for side, db in (("x", f"{XB}/debugfs_static"), ("n", f"{NAT}/debugfs_static")):
            o = os.path.join(work, f"dx-{side}-{os.path.basename(p)}")
            run([f"{XB}/deapexer", "--debugfs_path", db, "--fsckerofs_path", f"{XB}/fsck.erofs",
                 "extract", p, o])
            lst = subprocess.run([f"{XB}/deapexer", "--debugfs_path", db, "list", "-Z", p],
                                 check=True, capture_output=True).stdout
            res[side] = (tree(o), lst)
        ok &= res["x"] == res["n"]
    if ok:
        approved.append("debugfs_static")
    log(f"debugfs_static: {'identical' if ok else 'DIFFERENT'} ({len(apex_files)} APEXes)")


def ext4_tools(z, names):
    # an APEX whose payload holds APKs = one sign_target_files_apks re-packs
    cand = None
    for n in names:
        p = os.path.join(work, "rp-" + os.path.basename(n))
        with z.open(n) as s, open(p, "wb") as d:
            shutil.copyfileobj(s, d)
        if p.endswith(".capex"):
            q = p[:-6] + ".apex"
            run([f"{XB}/deapexer", "decompress", "--input", p, "--output", q]); os.remove(p); p = q
        lst = subprocess.run([f"{XB}/deapexer", "--debugfs_path", f"{XB}/debugfs_static", "list", p],
                             capture_output=True, text=True).stdout
        if ".apk" in lst:
            cand = p; break
        os.remove(p)
    if not cand:
        log("ext4 tools: no APEX with APKs found — not tested, stay x86"); return
    payload = os.path.join(work, "rp-payload")
    run([f"{XB}/deapexer", "--debugfs_path", f"{XB}/debugfs_static", "--fsckerofs_path",
         f"{XB}/fsck.erofs", "extract", cand, payload])
    meta = os.path.join(work, "rp-meta"); os.mkdir(meta)
    with zipfile.ZipFile(cand) as a:
        for m in ("apex_manifest.pb", "apex_build_info.pb", "apex_manifest.json"):
            if m in a.namelist():
                a.extract(m, meta)
    for m in ("apex_manifest.pb", "apex_manifest.json", "lost+found"):
        p = os.path.join(payload, m)
        shutil.rmtree(p) if os.path.isdir(p) else (os.path.exists(p) and os.remove(p))
    key = os.path.join(work, "throwaway.pem")
    run(["openssl", "genrsa", "-out", key, "4096"])

    def build(native):
        td = os.path.join(root(native), "bin")
        img = os.path.join(work, f"img-{'-'.join(sorted(native)) or 'x86'}.img")
        cmd = [f"{XB}/apexer", "--force", "--payload_only", "--do_not_check_keyname",
               "--apexer_tool_path", td + ":" + os.environ["PATH"],
               "--manifest", os.path.join(meta, "apex_manifest.pb"),
               "--build_info", os.path.join(meta, "apex_build_info.pb"), "--key", key]
        if os.path.exists(os.path.join(meta, "apex_manifest.json")):
            cmd += ["--manifest_json", os.path.join(meta, "apex_manifest.json")]
        run(cmd + [payload, img])
        return img

    ref = build(set())
    if not same_files(ref, build(set())):
        log("ext4 tools: x86 apexer not deterministic here — not tested, stay x86"); return
    # not mke2fs: native builds (android-tools, e2fsprogs; signed char or not) leave
    # different backup group descriptor flags in multi-group images DEPENDING ON THE
    # DATA (signed system_ext differed, unsigned didn't — 2026-11-26), so no sample
    # can vouch for it; it only lays out metadata, so it stays x86 for good
    allnat = {"e2fsdroid", "resize2fs"}
    if same_files(ref, build(allnat)) and partition_images(z, allnat):
        approved.extend(sorted(allnat))
        log(f"e2fsdroid, resize2fs: identical (APEX {os.path.basename(cand)}, system_dlkm raw/sparse, system_ext)")
        return
    for t in sorted(allnat):
        r = same_files(ref, build({t})) and partition_images(z, {t})
        if r:
            approved.append(t)
        log(f"{t}: {'identical' if r else 'DIFFERENT'}")


def partition_images(z, native):
    """The other ext4 path: add_img_to_target_files rebuilding system/vendor/product
    (mkuserimg_mke2fs with the build's own file_contexts.bin), via the same
    releasetools code, x86 vs native tools:
      system_dlkm raw + forced sparse (with AVB hashtree/FEC, as in the build)
      system_ext exactly as built for the phone (AVB hashtree sizing, block list):
        data across several ext4 block groups — the backup group descriptors differ
        there with a native mke2fs (2026-11-26), invisible in a one-group image"""
    tfd = os.path.join(work, "tf")
    if not os.path.isdir(tfd):
        for n in z.namelist():
            if n.startswith(("META/", "SYSTEM_DLKM/", "SYSTEM_EXT/")) or (
                    n.endswith("build.prop") and n.count("/") <= 2):   # fingerprints
                z.extract(n, tfd)
    code = r'''
import os, sys
sys.path.insert(0, os.path.join(sys.argv[1], "releasetools"))
import common, build_image
common.OPTIONS.search_path = sys.argv[1]
tfd, part, out, mode = sys.argv[2], sys.argv[3], sys.argv[4], sys.argv[5]
info = common.LoadInfoDict(tfd, repacking=True)
if mode == "sparse":
    info.pop(part + "_disable_sparse", None)
props = build_image.ImagePropFromGlobalDict(info, part)
props["timestamp"] = 1230768000
if mode == "full":                        # exactly as add_img builds system/vendor/product:
    props["block_list"] = out + ".map"    # AVB hashtree sizing + block list — where a
                                          # native mke2fs differed (2026-11-26)
fs = os.path.join(tfd, "META", part + "_filesystem_config.txt")
if os.path.exists(fs):
    props["fs_config"] = fs
build_image.BuildImage(os.path.join(tfd, part.upper()), props, out)
'''
    for part, mode in (("system_dlkm", "raw"), ("system_dlkm", "sparse"), ("system_ext", "full")):
        imgs = []
        # an already approved native fec on both sides: they differ only in the ext4
        # tools under test, and the AVB/FEC part stops costing minutes under QEMU
        extra = {"fec"} if "fec" in approved else set()
        for nat in (extra, native | extra):
            r = root(nat)
            out = os.path.join(work, f"pi-{part}-{mode}-{os.path.basename(r)}.img")
            if not (nat == extra and os.path.exists(out)):     # x86 reference: build once
                # the fec stand-in's fallback (--print-fec-size) = the x86 original,
                # which is still in bin/ here (xbin/ only after the swap)
                env = dict(os.environ, PATH=f"{r}/bin:{os.environ['PATH']}", FEC_X86=f"{XB}/fec")
                run(["python3", "-c", code, r, tfd, part, out, mode], env=env)
            imgs.append(out)
        same = same_files(*imgs) and (mode != "full" or same_files(imgs[0] + ".map", imgs[1] + ".map"))
        os.remove(imgs[1])
        if not same:
            log(f"{part} ({mode}) with native {sorted(native)}: DIFFERENT")
            return False
    return True


def fec_test(z):
    """avbtool's only expensive fec call: --encode --roots N <image> <out>, on real
    partition images (roots 2 = what this build uses, 4 = another parity)."""
    ok = True
    # raw images, and system_ext as stored (Android sparse: avbtool hands fec the
    # sparse file for system/system_ext/product; AOSP's fec expands it itself)
    for img in ("IMAGES/vendor_dlkm.img", "IMAGES/system_dlkm.img", "IMAGES/system_ext.img"):
        if img not in z.namelist():
            continue
        p = os.path.join(work, os.path.basename(img))
        with z.open(img) as s, open(p, "wb") as d:
            shutil.copyfileobj(s, d)
        for roots in ("2", "4"):
            a, b = p + f".x{roots}", p + f".n{roots}"
            run([f"{XB}/fec", "--encode", "--roots", roots, p, a])
            run([f"{NAT}/fec", "--encode", "--roots", roots, p, b])
            ok &= same_files(a, b)
        os.remove(p)
    if ok:
        approved.append("fec")
    log(f"fec: {'identical' if ok else 'DIFFERENT'} (vendor_dlkm, system_dlkm, sparse system_ext; roots 2 + 4)")


def cache_key():
    """Equivalence is a property of the tools, not of one build's content: key = the
    x86 tools under test + the native tools' store path + this script."""
    import hashlib
    h = hashlib.sha256()
    for t in ("soong_zip", "zip2zip", "merge_zips", "debugfs_static", "fec", "mke2fs",
              "e2fsdroid", "resize2fs", "deapexer", "apexer", "mkuserimg_mke2fs", "avbtool",
              "sefcontext_compile", "simg2img"):
        p = os.path.join(XB, t)
        if os.path.exists(p):
            with open(p, "rb") as f:
                h.update(t.encode() + hashlib.sha256(f.read()).digest())
    h.update(os.path.realpath(NAT).encode())
    with open(__file__, "rb") as f:
        h.update(f.read())
    return h.hexdigest()[:24]


def main():
    cache = os.path.join(os.environ.get("SIGN_SELFTEST_CACHE", os.path.expanduser("~/.cache/lineage-sign-selftest")))
    key = cache_key()
    hit = os.path.join(cache, key)
    if os.path.exists(hit):
        log(f"verdicts cached for these exact tools ({key}): {open(hit).read().split()}")
        shutil.rmtree(work, ignore_errors=True)
        print(open(hit).read().strip())
        return
    for name, f in (("go", go_tools), ):
        try:
            f()
        except Exception as e:
            log(f"{name} tools: test failed ({e}) — stay x86")
    try:
        files, z, names = apexes()
        try:
            debugfs(files)
        except Exception as e:
            log(f"debugfs_static: test failed ({e}) — stays x86")
        try:
            fec_test(z)
        except Exception as e:
            log(f"fec: test failed ({e}) — stays x86")
        try:
            ext4_tools(z, names)
        except subprocess.CalledProcessError as e:
            log(f"ext4 tools: test failed ({e}; {e.stderr.decode(errors='replace')[-300:] if e.stderr else ''}) — stay x86")
        except Exception as e:
            log(f"ext4 tools: test failed ({e}) — stay x86")
    except Exception as e:
        log(f"APEX tests skipped ({e}) — debugfs/ext4 tools stay x86")
    shutil.rmtree(work, ignore_errors=True)
    os.makedirs(cache, exist_ok=True)
    with open(hit, "w") as f:
        f.write("\n".join(approved) + "\n")
    print("\n".join(approved))


if __name__ == "__main__":
    main()
