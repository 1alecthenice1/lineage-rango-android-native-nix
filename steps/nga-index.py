#!/usr/bin/env python3
"""Art feed: compact lists of the National Gallery of Art's open-access works.

The NGA has no search API, only its open data on GitHub (CC0, updated daily,
~175 MB for the two tables we need) — too much for the phone. This keeps, per kind
of work, the accessioned objects whose primary image is open access, one line each
(tab-separated: objectid, image uuid, width, height, title, attribution, date,
medium), gzipped into extras/ArtFeed/res/raw/nga_<kind>.gz. First line: the count.
The feed picks random lines and loads the image from the NGA's IIIF server.

  steps/nga-index.py              download the tables (to a temp dir) and rewrite the lists
  steps/nga-index.py DIR          use objects.csv + published_images.csv already in DIR
Run it now and then before a build (the lists are committed); works removed from
the NGA's open access later just fail to load and are skipped by the feed.
"""
import csv, gzip, os, sys, tempfile, urllib.request

BASE = "https://github.com/NationalGalleryOfArt/opendata/raw/main/data/"
OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "extras", "ArtFeed", "res", "raw")
# visualbrowserclassification → list name (portfolio, volume, technical material left out:
# covers, bindings and lab images rather than works)
KINDS = {"painting": "painting", "drawing": "drawing", "print": "print",
         "photograph": "photograph", "sculpture": "object", "decorative art": "object"}


def clean(s, n):
    s = " ".join((s or "").split())
    return s if len(s) <= n else s[: n - 1].rstrip() + "…"


def main():
    src = sys.argv[1] if len(sys.argv) > 1 else None
    tmp = None
    if src is None:
        tmp = tempfile.TemporaryDirectory()
        src = tmp.name
        for f in ("published_images.csv", "objects.csv"):
            print("downloading", f, file=sys.stderr)
            req = urllib.request.Request(BASE + f, headers={"User-Agent": "lineage-rango nga-index"})
            with urllib.request.urlopen(req, timeout=300) as r, open(os.path.join(src, f), "wb") as o:
                while chunk := r.read(1 << 20):
                    o.write(chunk)
    csv.field_size_limit(1 << 30)
    img = {}
    with open(os.path.join(src, "published_images.csv"), encoding="utf-8", newline="") as f:
        for r in csv.DictReader(f):
            if r["viewtype"] == "primary" and r["openaccess"] == "1":
                img[r["depictstmsobjectid"]] = r
    rows = {k: [] for k in set(KINDS.values())}
    with open(os.path.join(src, "objects.csv"), encoding="utf-8", newline="") as f:
        for r in csv.DictReader(f):
            i = img.get(r["objectid"])
            kind = KINDS.get(r["visualbrowserclassification"])
            if i is None or kind is None or r["accessioned"] != "1":
                continue
            w, h = int(i["width"] or 0), int(i["height"] or 0)
            if max(w, h) < 960:
                continue
            rows[kind].append("\t".join([
                r["objectid"], i["uuid"], str(w), str(h), clean(r["title"], 200),
                clean(r["attribution"], 120), clean(r["displaydate"], 40), clean(r["medium"], 120)]))
    total = 0
    for kind, lines in sorted(rows.items()):
        lines.sort(key=lambda l: int(l.split("\t", 1)[0]))   # stable output → small diffs
        path = os.path.join(OUT, f"nga_{kind}.gz")
        data = (f"{len(lines)}\n" + "".join(l + "\n" for l in lines)).encode()
        with open(path, "wb") as o:   # mtime 0: same input → same bytes
            with gzip.GzipFile(fileobj=o, mode="wb", mtime=0, compresslevel=9) as g:
                g.write(data)
        total += len(lines)
        print(f"{kind:11s} {len(lines):6d} works  {os.path.getsize(path) // 1024:5d} KB  {path}")
    print(f"{total} works")
    if tmp:
        tmp.cleanup()


if __name__ == "__main__":
    main()
