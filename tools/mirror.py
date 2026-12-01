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
The rules (what counts as missing, how the version id is computed) are the same as in the app's
in-app sync (SiteSync.java) – keep both in step.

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
# Same rules as SiteRefs.java (see there): a reference is STRONG when the browser really loads it
# (src/href, css url(), import/from, explicit ./ ../ / https:// paths, __vite__mapDeps "assets/..."),
# WEAK when it is only a bare file-name-looking string. Only a missing STRONG /ble/assets/ js|css is
# fatal. A relative "x/y.js" is tried relative to the current file AND to /ble/; a failure of one
# spelling only counts when the other one was not downloaded either.
alt = {}
strong = set()
OUT = None   # tmp site dir, set in main


def vkey(v):
    """numeric version key: "2.3.10" > "2.3.9", and "2.3" == "2.3.0" (same as VersionManager.compareVersion).
    Padded to a fixed minimum width: a plain variable-length tuple would make Python's own
    "shorter tuple < longer tuple once the common prefix is equal" rule disagree with Java's
    "missing trailing segment defaults to 0" rule used by VersionManager.compareVersion."""
    # leading digits of each segment ("6" of "6-beta1"), not all digits concatenated - same fix as
    # VersionManager.parseInt()
    parts = [int(re.match(r"\d*", x).group() or 0) for x in str(v).split(".")]
    return tuple(parts) + (0,) * max(0, 6 - len(parts))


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
            if e.code in (404, 410):
                return e.code, b"", ""
            err = e                      # 5xx / 429: retried like any network error
        except Exception as e:
            err = e
        if i < 3:
            time.sleep(1.0 + i)
    raise err


def local_path(path, base=None):
    p = urllib.parse.unquote(path.split("?")[0].split("#")[0])
    if p.endswith("/"):
        p += "index.html"
    base = os.path.normpath(base or OUT)
    lp = os.path.normpath(os.path.join(base, p.lstrip("/").replace("/", os.sep)))
    # same rule as the app (SiteSync.save): never write outside the target directory
    if os.path.commonpath([lp, base]) != base:
        raise ValueError("path escapes the mirror: %r" % path)
    return lp


def candidates(text, cur_path):
    """{same-origin path: strong?} referenced by one file (updates the globals external / alt / strong)"""
    cur_dir = cur_path.rsplit("/", 1)[0] + "/"
    raw = {}
    for pat in (r'(?:src|href)\s*=\s*["\']([^"\'#]+)["\']',
                r'url\(\s*["\']?([^"\')]+?)["\']?\s*\)',
                r'(?:\bimport\s*\(\s*|\bimport\s*|\bfrom\s*)["\'`]([^"\'`]+\.' + ASSET_EXT + r')["\'`]'):
        for m in re.finditer(pat, text):
            raw[m.group(1).strip()] = True
    map_deps = "__vite__mapDeps" in text
    for m in re.finditer(r'["\'`]((?:https?:)?(?://[A-Za-z0-9.\-]+)?(?:\.{0,2}/)?[A-Za-z0-9_@\-./%]+\.' + ASSET_EXT + r')(?:\?[^"\'`]*)?["\'`]', text):
        u = m.group(1).strip()
        is_strong = u.startswith(("./", "../", "/")) or bool(re.match(r"(?i)https?://", u)) or (map_deps and u.startswith("assets/"))
        raw[u] = raw.get(u, False) or is_strong
    res = {}

    def add(p, s):
        if p:
            res[p] = res.get(p, False) or s

    for u, s in raw.items():
        if not u or "${" in u or u.startswith(("data:", "blob:", "javascript:", "mailto:", "#", "about:")):
            continue
        if u.startswith("//"):
            u = "https:" + u
        if re.match(r"(?i)https?://", u):   # "http-utils.js" is a relative file, not a URL
            pu = urllib.parse.urlparse(u)
            if pu.netloc.lower() not in ("beeesim.com", "www.beeesim.com"):
                if pu.netloc:
                    external.add(u)
                continue
            add(pu.path, s)
            continue
        if u.startswith("/"):
            add(u, s)
        else:
            by_dir = urllib.parse.urljoin(ORIGIN + cur_dir, u)[len(ORIGIN):]
            add(by_dir, s)
            if not u.startswith("."):
                by_base = BASE + u
                add(by_base, s)
                if by_base != by_dir:
                    alt[by_dir] = by_base
                    alt[by_base] = by_dir
    for p, s in res.items():
        if s:
            strong.add(p)
    return res


def critical(failed_paths, ok):
    """first missing STRONG /ble/assets/ js|css whose other spelling was not downloaded, else None"""
    for f in failed_paths:
        if f.startswith("/ble/assets/") and f.endswith((".js", ".css")) and f in strong and alt.get(f) not in ok:
            return f
    return None


def crawl(start):
    # iterative: no recursion limit for big sites
    todo = [start]
    while todo:
        path = todo.pop().split("?")[0].split("#")[0]
        if path in seen:
            continue
        seen.add(path)
        if not path.startswith((BASE, "/static/")) and not re.search(r"\." + ASSET_EXT + "$", path):
            continue
        # keep existing %xx escapes (plain quote() would encode the "%" again)
        try:
            status, body, ctype = fetch(ORIGIN + urllib.parse.quote(path, safe="/%@:+,;=&$!*'()~"))
        except Exception as e:
            failed.append((path, "network: %s" % e))
            continue
        if status != 200 or not body:
            failed.append((path, status))
            continue
        if not path.endswith((".html", "/")) and "text/html" in ctype:
            failed.append((path, "spa-fallback(html)"))
            continue
        try:
            lp = local_path(path)
        except ValueError as e:
            failed.append((path, str(e)))
            continue
        os.makedirs(os.path.dirname(lp), exist_ok=True)
        with open(lp, "wb") as f:
            f.write(body)
        saved.append((path, len(body)))
        print(f"[ok] {path}  {len(body)}")
        if path.endswith("/") or path.lower().endswith(TEXT_EXT):
            text = body.decode("utf-8", "replace")
            cur = path + "index.html" if path.endswith("/") else path
            todo.extend(sorted(candidates(text, cur), reverse=True))


def main():
    global OUT
    force = "--force" in sys.argv
    prune = None
    if "--prune" in sys.argv:
        i = sys.argv.index("--prune") + 1
        if i >= len(sys.argv) or not sys.argv[i].isdigit() or int(sys.argv[i]) < 1:
            raise SystemExit("usage: --prune <N>   (keeps the N >= 1 newest bundled versions)")
        prune = int(sys.argv[i])
    os.makedirs(VERSIONS, exist_ok=True)
    tmp = os.path.join(VERSIONS, ".tmp-%d" % int(time.time()))
    OUT = os.path.join(tmp, "site")
    try:
        for s in [BASE, BASE + "favicon@32x32.jpg", BASE + "favicon@48x48.jpg"]:
            crawl(s)
        if not os.path.isfile(os.path.join(OUT, "ble", "index.html")):
            raise SystemExit("cannot download %s%s: %s" % (ORIGIN, BASE, failed[:1]))
        # $toStaticUrl(`/imgs/...`) -> https://beeesim.com/static/...
        # same scan scope as the in-app sync (SiteSync.java): every downloaded text file, not just
        # assets/*.js - a static reference can just as well sit in index.html or a CSS file.
        asset_dir = os.path.join(OUT, "ble", "assets")
        static_paths = set()
        for dirpath, _, filenames in os.walk(OUT):
            for fn in filenames:
                if fn.lower().endswith(TEXT_EXT):
                    with open(os.path.join(dirpath, fn), encoding="utf-8", errors="replace") as fh:
                        static_paths.update(re.findall(r'\$toStaticUrl\(\s*[`"\']([^`"\']+)[`"\']', fh.read()))
        for sp in sorted(static_paths):
            crawl("/static" + (sp if sp.startswith("/") else "/" + sp))
        for u in sorted(external):
            pu = urllib.parse.urlparse(u)
            if not pu.path or pu.path.endswith("/"):
                continue
            try:
                st, body, _ = fetch(u)
            except Exception as e:
                st, body = "network: %s" % e, b""
            if st == 200 and body:
                try:
                    # host only, no port: matches SiteSync.java / LocalAssetServer.java, which both key
                    # by Uri.getHost() (no port) - keeping mirror.py's folder name in step avoids a
                    # mismatch if a third-party resource is ever served from a non-default port.
                    lp = local_path(pu.path, os.path.join(OUT, "ext", pu.hostname or pu.netloc))
                except ValueError as e:
                    failed.append((u, str(e)))
                    continue
                os.makedirs(os.path.dirname(lp), exist_ok=True)
                with open(lp, "wb") as fh:
                    fh.write(body)
                saved.append((u, len(body)))
                print(f"[ok] {u}  {len(body)}")
            else:
                failed.append((u, st))
        bad = critical([f for f, _ in failed], {p for p, _ in saved})
        if bad:
            raise SystemExit("incomplete download, missing: %s" % bad)

        with open(os.path.join(OUT, "ble", "index.html"), encoding="utf-8") as fh:
            m = re.search(r"/ble/assets/index-([\w-]+)\.js", fh.read())
        if not m:
            raise SystemExit("cannot find the entry script (index-*.js) in index.html - site layout changed?")
        entry = m.group(1)
        # highest "BeeSIM Web vX" of all files (same rule as SiteSync in the app)
        found = set()
        for dirpath, _, filenames in os.walk(OUT):
            for fn in filenames:
                if fn.lower().endswith(TEXT_EXT):
                    with open(os.path.join(dirpath, fn), encoding="utf-8", errors="replace") as fh:
                        found.update(re.findall(r"BeeSIM Web v([\d.]+)", fh.read()))
        if not found:
            # same rule as SiteSync.java: a "0.0.0" version would make every minWeb-gated plugin
            # silently disable itself instead of making the real problem (unrecognized layout) visible
            raise SystemExit("cannot detect the website version (BeeSIM Web vX not found anywhere) - site layout may have changed")
        webv = max(found, key=vkey)
        vid = f"{webv}-{entry}"
        dst = os.path.join(VERSIONS, vid)
        already_bundled = False
        if os.path.exists(dst):
            if not force:
                print(f"\nversion {vid} already bundled – website unchanged, nothing to do.")
                # NOTE: do not `return` here - --prune below must still run even when the website
                # has not changed, otherwise `python tools/mirror.py --prune N` on an unchanged site
                # silently does nothing (the bug multiple reviewers flagged).
                already_bundled = True
            else:
                shutil.rmtree(dst)
        if not already_bundled:
            meta = {"id": vid, "webVersion": webv, "entry": entry, "source": "bundled",
                    "syncedAt": int(time.time() * 1000), "files": len(saved), "bytes": sum(s for _, s in saved),
                    "url": ORIGIN + BASE}
            with open(os.path.join(tmp, "version.json"), "w", encoding="utf-8") as fh:
                json.dump(meta, fh, indent=1)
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
            if not d.startswith(".") and os.path.isfile(vj):
                with open(vj, encoding="utf-8") as fh:
                    meta = json.load(fh)
                # newest WEB version first (like the app); sync time only breaks ties
                vs.append((vkey(meta.get("webVersion", "0")), meta.get("syncedAt", 0), d))
        for _, _, d in sorted(vs, reverse=True)[prune:]:
            print("prune", d)
            shutil.rmtree(os.path.join(VERSIONS, d))


if __name__ == "__main__":
    main()
