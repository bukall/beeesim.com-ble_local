# -*- coding: utf-8 -*-
"""
Mirror https://beeesim.com/ble/ (a Vite SPA) into a NEW bundled source version:

    app/src/main/assets/versions/<webVersion>-<entryHash>/
        version.json
        site/ble/...            (index.html, assets/*.js|css, imgs, favicons)
        site/static/...         ($toStaticUrl() resources)
        site/ext/<host>/...     (third-party files, e.g. icon fonts)

Existing versions are kept, so the app can switch back to any of them.
The website files are stored exactly as downloaded – plugins are injected at runtime.

Usage:
    python tools/mirror.py            # download; skip if this version already exists
    python tools/mirror.py --force    # re-download even if it exists
    python tools/mirror.py --prune 3  # afterwards keep only the 3 newest bundled versions

NOTE: the server stores most files gzip-only, so "Accept-Encoding: gzip" is REQUIRED.
"""
import os, re, sys, json, gzip, time, shutil, urllib.request, urllib.error, urllib.parse

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
VERSIONS = os.path.join(ROOT, "app", "src", "main", "assets", "versions")
ORIGIN = "https://beeesim.com"
BASE = "/ble/"
UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"
TEXT_EXT = (".html", ".js", ".mjs", ".css", ".json", ".webmanifest", ".svg", ".txt", ".xml")
ASSET_EXT = r"(?:js|mjs|css|json|webmanifest|png|jpe?g|gif|webp|svg|ico|woff2?|ttf|otf|eot|mp3|wav|ogg|mp4|webm|wasm|bin|txt|xml)"

seen, failed, saved, external = set(), [], [], set()
OUT = None   # tmp site dir, set in main


def fetch(url):
    headers = {"User-Agent": UA, "Accept": "*/*", "Accept-Encoding": "gzip",
               "Accept-Language": "zh-CN,zh;q=0.9,en;q=0.8", "Referer": ORIGIN + BASE}
    err = None
    for i in range(4):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers=headers), timeout=60) as r:
                data = r.read()
                if (r.headers.get("Content-Encoding") or "").lower() == "gzip" or data[:2] == b"\x1f\x8b":
                    data = gzip.decompress(data)
                return r.status, data, r.headers.get("Content-Type", "")
        except urllib.error.HTTPError as e:
            return e.code, b"", ""
        except Exception as e:
            err = e
            time.sleep(1.0 + i)
    raise err


def local_path(path):
    p = urllib.parse.unquote(path.split("?")[0].split("#")[0])
    if p.endswith("/"):
        p += "index.html"
    return os.path.join(OUT, p.lstrip("/").replace("/", os.sep))


def candidates(text, cur_path):
    cur_dir = cur_path.rsplit("/", 1)[0] + "/"
    out = set()
    for m in re.finditer(r'(?:src|href)\s*=\s*["\']([^"\'#]+)["\']', text):
        out.add(m.group(1))
    for m in re.finditer(r'url\(\s*["\']?([^"\')]+?)["\']?\s*\)', text):
        out.add(m.group(1))
    for m in re.finditer(r'["\'`]((?:https?:)?(?://[A-Za-z0-9.\-]+)?(?:\.{0,2}/)?[A-Za-z0-9_@\-./%]+\.' + ASSET_EXT + r')(?:\?[^"\'`]*)?["\'`]', text):
        out.add(m.group(1))
    res = set()
    for u in out:
        u = u.strip()
        if not u or "${" in u or u.startswith(("data:", "blob:", "javascript:", "mailto:", "#", "about:")):
            continue
        if u.startswith("//"):
            u = "https:" + u
        if u.startswith("http"):
            pu = urllib.parse.urlparse(u)
            if pu.netloc not in ("beeesim.com", "www.beeesim.com"):
                external.add(u)
                continue
            res.add(pu.path)
            continue
        if u.startswith("/"):
            res.add(u)
        else:
            res.add(urllib.parse.urljoin(ORIGIN + cur_dir, u)[len(ORIGIN):])
            if not u.startswith("."):
                res.add(BASE + u)
    return res


def crawl(path):
    path = path.split("?")[0].split("#")[0]
    if path in seen:
        return
    seen.add(path)
    if not path.startswith((BASE, "/static/")) and not re.search(r"\." + ASSET_EXT + "$", path):
        return
    status, body, ctype = fetch(ORIGIN + urllib.parse.quote(path))
    if status != 200 or not body:
        failed.append((path, status))
        return
    if not path.endswith((".html", "/")) and "text/html" in ctype:
        failed.append((path, "spa-fallback(html)"))
        return
    lp = local_path(path)
    os.makedirs(os.path.dirname(lp), exist_ok=True)
    with open(lp, "wb") as f:
        f.write(body)
    saved.append((path, len(body)))
    print(f"[ok] {path}  {len(body)}")
    if path.endswith("/") or path.lower().endswith(TEXT_EXT):
        text = body.decode("utf-8", "replace")
        cur = path + "index.html" if path.endswith("/") else path
        for p in sorted(candidates(text, cur)):
            crawl(p)


def main():
    global OUT
    force = "--force" in sys.argv
    prune = None
    if "--prune" in sys.argv:
        prune = int(sys.argv[sys.argv.index("--prune") + 1])
    os.makedirs(VERSIONS, exist_ok=True)
    tmp = os.path.join(VERSIONS, ".tmp-%d" % int(time.time()))
    OUT = os.path.join(tmp, "site")
    try:
        for s in [BASE, BASE + "favicon@32x32.jpg", BASE + "favicon@48x48.jpg"]:
            crawl(s)
        # $toStaticUrl(`/imgs/...`) -> https://beeesim.com/static/...
        asset_dir = os.path.join(OUT, "ble", "assets")
        static_paths = set()
        for fn in os.listdir(asset_dir):
            if fn.endswith(".js"):
                t = open(os.path.join(asset_dir, fn), encoding="utf-8", errors="replace").read()
                static_paths.update(re.findall(r'\$toStaticUrl\(\s*[`"\']([^`"\']+)[`"\']', t))
        for sp in sorted(static_paths):
            crawl("/static" + sp)
        for u in sorted(external):
            pu = urllib.parse.urlparse(u)
            st, body, _ = fetch(u)
            if st == 200 and body:
                lp = os.path.join(OUT, "ext", pu.netloc, pu.path.lstrip("/").replace("/", os.sep))
                os.makedirs(os.path.dirname(lp), exist_ok=True)
                open(lp, "wb").write(body)
                saved.append((u, len(body)))
                print(f"[ok] {u}  {len(body)}")
            else:
                failed.append((u, st))
        bad = [f for f, _ in failed if f.startswith("/ble/assets/") and f.endswith((".js", ".css"))]
        if bad:
            raise SystemExit("incomplete download, missing: %s" % bad)

        idx = open(os.path.join(OUT, "ble", "index.html"), encoding="utf-8").read()
        entry = re.search(r"/ble/assets/index-([\w-]+)\.js", idx).group(1)
        webv = "0.0.0"
        for fn in os.listdir(asset_dir):
            m = re.search(r"BeeSIM Web v([\d.]+)", open(os.path.join(asset_dir, fn), encoding="utf-8", errors="replace").read())
            if m:
                webv = m.group(1)
                break
        vid = f"{webv}-{entry}"
        dst = os.path.join(VERSIONS, vid)
        if os.path.exists(dst):
            if not force:
                print(f"\nversion {vid} already bundled – website unchanged, nothing to do.")
                return
            shutil.rmtree(dst)
        meta = {"id": vid, "webVersion": webv, "entry": entry, "source": "bundled",
                "syncedAt": int(time.time() * 1000), "files": len(saved), "bytes": sum(s for _, s in saved),
                "url": ORIGIN + BASE}
        json.dump(meta, open(os.path.join(tmp, "version.json"), "w", encoding="utf-8"), indent=1)
        os.rename(tmp, dst)
        tmp = None
        with open(os.path.join(ROOT, "tools", "mirror_report.json"), "w", encoding="utf-8") as f:
            json.dump({"version": meta, "saved": saved, "failed": failed, "external_urls": sorted(external)}, f, indent=1, ensure_ascii=False)
        print(f"\nNEW VERSION {vid}: {len(saved)} files, {meta['bytes']} bytes")
        print("Failed/missing (non critical):", failed)
    finally:
        if tmp and os.path.exists(tmp):
            shutil.rmtree(tmp, ignore_errors=True)

    if prune:
        vs = []
        for d in os.listdir(VERSIONS):
            vj = os.path.join(VERSIONS, d, "version.json")
            if os.path.isfile(vj):
                vs.append((json.load(open(vj, encoding="utf-8")).get("syncedAt", 0), d))
        for _, d in sorted(vs, reverse=True)[prune:]:
            print("prune", d)
            shutil.rmtree(os.path.join(VERSIONS, d))


if __name__ == "__main__":
    main()
