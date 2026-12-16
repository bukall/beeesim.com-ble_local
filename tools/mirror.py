# -*- coding: utf-8 -*-
"""
把 https://beeesim.com/ble/（一个 Vite SPA）镜像为一个新的内置源码版本：

    app/src/main/assets/versions/<webVersion>-<entryHash>/
        version.json
        site/ble/...            （index.html、assets/*.js|css、图片、favicon）
        site/static/...         （$toStaticUrl() 引用的资源）
        site/ext/<host>/...     （第三方文件，例如图标字体）

已有版本会保留，所以应用可以切回其中任何一个。
网站文件按下载原样保存——插件在运行时注入。
规则（什么算缺失、版本 id 如何计算）与应用内同步（SiteSync.java）相同——两边要保持一致。

用法：
    python tools/mirror.py            # 下载；该版本已存在则跳过
    python tools/mirror.py --force    # 即使已存在也重新下载
    python tools/mirror.py --prune 3  # 完成后只保留最新的 3 个内置版本

注意：服务器上大多数文件只存了 gzip 版本，所以必须带 "Accept-Encoding: gzip"。
"""
import os, io, re, sys, json, gzip, time, shutil, socket, ipaddress, urllib.request, urllib.error, urllib.parse

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
VERSIONS = os.path.join(ROOT, "app", "src", "main", "assets", "versions")
ORIGIN = "https://beeesim.com"
BASE = "/ble/"
UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"
TEXT_EXT = (".html", ".js", ".mjs", ".css", ".json", ".webmanifest", ".svg", ".txt", ".xml")
ASSET_EXT = r"(?:js|mjs|css|json|webmanifest|png|jpe?g|gif|webp|svg|ico|woff2?|ttf|otf|eot|mp3|wav|ogg|mp4|webm|wasm|bin|txt|xml)"

seen, failed, saved, external = set(), [], [], set()
# 与 SiteRefs.java 规则相同（详见该文件）：浏览器真正会加载的引用为 STRONG（强引用）
# （src/href、css url()、import/from、显式的 ./ ../ / https:// 路径、__vite__mapDeps "assets/..."），
# 只是看起来像文件名的裸字符串为 WEAK（弱引用）。只有缺失的 STRONG /ble/assets/ js|css 才是
# 致命的。相对路径 "x/y.js" 会同时按当前文件和 /ble/ 两种基准尝试；其中一种写法失败，只有在
# 另一种也没下载到时才算失败。
alt = {}
strong = set()
OUT = None   # 临时站点目录，在 main 中设置


def vkey(v):
    """数字版本键："2.3.10" > "2.3.9"，且 "2.3" == "2.3.0"（与 VersionManager.compareVersion 相同）。
    补齐到固定的最小长度：若用普通的变长 tuple，Python 自身“公共前缀相等时较短 tuple 更小”的规则
    会与 VersionManager.compareVersion 所用的 Java“缺失的尾段默认为 0”规则不一致。"""
    # 取每段开头的数字（"6-beta1" 取 "6"），而不是把所有数字拼起来——与
    # VersionManager.parseInt() 的修正相同
    parts = [int(re.match(r"\d*", x).group() or 0) for x in str(v).split(".")]
    return tuple(parts) + (0,) * max(0, 6 - len(parts))


MAX_FILE_BYTES = 32 << 20      # 与应用内同步的限制相同（SiteSync.MAX_FILE_BYTES / MAX_TOTAL_BYTES）
MAX_TOTAL_BYTES = 256 << 20
_total = [0]


class PolicyError(Exception):
    """因策略被拒绝的下载（跳转到站外、非 https、过大）——不重试"""


def _own(h):
    return h in ("beeesim.com", "www.beeesim.com")


_V4_BLOCKED = [ipaddress.ip_network(n) for n in (
    "0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16", "172.16.0.0/12",
    "192.0.0.0/24", "192.0.2.0/24", "192.88.99.0/24", "192.168.0.0/16", "198.18.0.0/15",
    "198.51.100.0/24", "203.0.113.0/24", "224.0.0.0/3")]
_V6_BLOCKED = [ipaddress.ip_network(n) for n in (
    "fe80::/10", "fec0::/10", "fc00::/7", "ff00::/8", "2001:db8::/32", "2001::/32")]


def _is_public(ip):
    """与 Es9Direct.isPublicAddress 完全相同的判断（不用 ipaddress.is_global：两者对 NAT64 等内嵌
    私网 IPv4 的地址结论不同）。内嵌 IPv4 的 IPv6 地址（IPv4 映射、NAT64 64:ff9b::/96 与 64:ff9b:1::/48、
    6to4 2002::/16、已废弃的 IPv4 兼容 ::a.b.c.d）按内嵌的 IPv4 判断；Teredo 与文档段一律拒绝。"""
    if ip.version == 6:
        if ip.ipv4_mapped:
            return _is_public(ip.ipv4_mapped)
        p = ip.packed
        if p[:4] == b"\x00\x64\xff\x9b":
            return _is_public(ipaddress.IPv4Address(p[12:16]))
        if p[:2] == b"\x20\x02":
            return _is_public(ipaddress.IPv4Address(p[2:6]))
        if p[:12] == bytes(12):
            return _is_public(ipaddress.IPv4Address(p[12:16]))
        return not any(ip in n for n in _V6_BLOCKED)
    return not any(ip in n for n in _V4_BLOCKED)


def _check_target(url):
    """只允许 https；第三方主机必须只解析到公网地址（与
    SiteSync.checkTarget / Es9Direct.isPublicAddress 规则相同：站点文件里出现的 URL 不能让
    本工具去访问局域网 / localhost 服务）"""
    p = urllib.parse.urlsplit(url)
    h = (p.hostname or "").lower()
    if p.scheme != "https" or not h:
        raise PolicyError("not an https URL: " + url)
    if _own(h):
        return
    for info in socket.getaddrinfo(h, 443, proto=socket.IPPROTO_TCP):
        ip = ipaddress.ip_address(info[4][0].split("%")[0])
        if not _is_public(ip):
            raise PolicyError("%s resolves to non-public %s, refused" % (h, ip))


class _SameSiteRedirects(urllib.request.HTTPRedirectHandler):
    """只跟随跳转到同一主机（或在我方主机的两种写法之间）的重定向，且只允许 https"""
    max_redirections = 3

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        a = (urllib.parse.urlsplit(req.full_url).hostname or "").lower()
        b = urllib.parse.urlsplit(newurl)
        bh = (b.hostname or "").lower()
        if b.scheme != "https" or not (a == bh or (_own(a) and _own(bh))):
            raise PolicyError("redirect to another host refused: %s -> %s" % (req.full_url, newurl))
        _check_target(newurl)
        return super().redirect_request(req, fp, code, msg, headers, newurl)


_opener = urllib.request.build_opener(_SameSiteRedirects())


def _read_capped(stream, url):
    data = stream.read(MAX_FILE_BYTES + 1)
    if len(data) > MAX_FILE_BYTES:
        raise PolicyError("larger than %d MB: %s" % (MAX_FILE_BYTES >> 20, url))
    return data


def fetch(url):
    _check_target(url)
    headers = {"User-Agent": UA, "Accept": "*/*", "Accept-Encoding": "gzip",
               "Accept-Language": "zh-CN,zh;q=0.9,en;q=0.8", "Referer": ORIGIN + BASE}
    err = None
    for i in range(4):
        try:
            with _opener.open(urllib.request.Request(url, headers=headers), timeout=60) as r:
                data = _read_capped(r, url)
                if (r.headers.get("Content-Encoding") or "").lower() == "gzip" or data[:2] == b"\x1f\x8b":
                    with gzip.GzipFile(fileobj=io.BytesIO(data)) as g:
                        data = _read_capped(g, url)   # 解压后的大小上限：也能挡住 gzip 炸弹
                _total[0] += len(data)
                if _total[0] > MAX_TOTAL_BYTES:
                    raise SystemExit("download exceeds the %d MB limit, aborted" % (MAX_TOTAL_BYTES >> 20))
                return r.status, data, r.headers.get("Content-Type", "")
        except PolicyError:
            raise
        except urllib.error.HTTPError as e:
            if e.code in (404, 410):
                return e.code, b"", ""
            if 300 <= e.code < 400:
                # 同站重定向超过 max_redirections：与 SiteSync.PolicyException 一样不重试
                raise PolicyError("redirect failed or too many redirects: %s (%s)" % (url, e))
            err = e                      # 5xx / 429：与其他网络错误一样重试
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
    # 与应用规则相同（SiteSync.save）：绝不写到目标目录之外
    if os.path.commonpath([lp, base]) != base:
        raise ValueError("path escapes the mirror: %r" % path)
    return lp


def candidates(text, cur_path):
    """一个文件引用的 {同源路径: 是否强引用}（会更新全局变量 external / alt / strong）"""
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
        if re.match(r"(?i)https?://", u):   # "http-utils.js" 是相对文件，不是 URL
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
    """返回第一个缺失、且另一种写法也没下载到的 STRONG /ble/assets/ js|css，否则返回 None"""
    for f in failed_paths:
        if f.startswith("/ble/assets/") and f.endswith((".js", ".css")) and f in strong and alt.get(f) not in ok:
            return f
    return None


def crawl(start):
    # 迭代实现：大站点也不受递归深度限制
    todo = [start]
    while todo:
        path = todo.pop().split("?")[0].split("#")[0]
        if path in seen:
            continue
        seen.add(path)
        if not path.startswith((BASE, "/static/")) and not re.search(r"\." + ASSET_EXT + "$", path):
            continue
        # 保留已有的 %xx 转义（直接用 quote() 会把 "%" 再编码一次）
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
        # 扫描范围与应用内同步（SiteSync.java）相同：所有下载到的文本文件，而不只是
        # assets/*.js——静态引用同样可能出现在 index.html 或 CSS 文件里。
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
                    # 只用主机名、不带端口：与 SiteSync.java / LocalAssetServer.java 一致，二者都以
                    # Uri.getHost()（不含端口）为键——让 mirror.py 的目录名保持一致，可避免第三方资源
                    # 日后从非默认端口提供时出现不匹配。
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
        # 取所有文件中最高的 "BeeSIM Web vX"（与应用内 SiteSync 规则相同）
        found = set()
        for dirpath, _, filenames in os.walk(OUT):
            for fn in filenames:
                if fn.lower().endswith(TEXT_EXT):
                    with open(os.path.join(dirpath, fn), encoding="utf-8", errors="replace") as fh:
                        found.update(re.findall(r"BeeSIM Web v([\d.]+)", fh.read()))
        if not found:
            # 与 SiteSync.java 规则相同：版本为 "0.0.0" 会让所有受 minWeb 限制的插件悄悄自行禁用，
            # 而不是把真正的问题（无法识别的页面结构）暴露出来
            raise SystemExit("cannot detect the website version (BeeSIM Web vX not found anywhere) - site layout may have changed")
        webv = max(found, key=vkey)
        vid = f"{webv}-{entry}"
        dst = os.path.join(VERSIONS, vid)
        already_bundled = False
        if os.path.exists(dst):
            if not force:
                with open(os.path.join(OUT, "ble", "index.html"), "rb") as fh:
                    live_index = fh.read()
                old_index = os.path.join(dst, "site", "ble", "index.html")
                same_index = False
                if os.path.isfile(old_index):
                    with open(old_index, "rb") as fh:
                        same_index = fh.read() == live_index
                if same_index:
                    print(f"\nversion {vid} already bundled – website unchanged, nothing to do.")
                else:
                    # 与 App 内同步同一规则：入口相同但首页不同（meta、title、favicon 链接等）不算“没变化”
                    print(f"\nversion {vid} already bundled, but its index.html differs from the live site: "
                          f"rerun with --force to replace the bundled copy.")
                # 注意：这里不要 `return`——即使网站没有变化，下面的 --prune 也必须执行，否则对未变化的
                # 站点运行 `python tools/mirror.py --prune N` 会悄悄什么都不做（多位审阅者指出过的 bug）。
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
                # 网站版本最新的排前面（与应用一致）；同步时间只用于打破平局
                vs.append((vkey(meta.get("webVersion", "0")), meta.get("syncedAt", 0), d))
        for _, _, d in sorted(vs, reverse=True)[prune:]:
            print("prune", d)
            shutil.rmtree(os.path.join(VERSIONS, d))


if __name__ == "__main__":
    main()
