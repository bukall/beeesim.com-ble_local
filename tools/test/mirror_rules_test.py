# -*- coding: utf-8 -*-
"""tools/mirror.py 的参考规则——用例与 app/src/test/.../SiteRefsTest.java 相同。
运行：python tools/test/mirror_rules_test.py   （core 测试套件也会运行它）"""
import os, sys, unittest, importlib.util

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
spec = importlib.util.spec_from_file_location("mirror", os.path.join(ROOT, "tools", "mirror.py"))
M = importlib.util.module_from_spec(spec)
spec.loader.exec_module(M)


def fresh():
    M.alt.clear(); M.strong.clear(); M.external.clear()


class Rules(unittest.TestCase):
    def setUp(self):
        fresh()

    def test_imports_and_attributes_are_strong(self):
        r = M.candidates('import{a}from"./vue-1.js";import("./Page-2.js");<link href="/ble/assets/s.css">', "/ble/assets/index-x.js")
        self.assertTrue(r["/ble/assets/vue-1.js"] and r["/ble/assets/Page-2.js"] and r["/ble/assets/s.css"])

    def test_bare_string_is_weak_and_not_critical(self):
        r = M.candidates('var w="worker.js";', "/ble/assets/libs-x.js")
        self.assertFalse(r["/ble/assets/worker.js"]) ; self.assertFalse(r["/ble/worker.js"])
        self.assertIsNone(M.critical(["/ble/assets/worker.js", "/ble/worker.js"], set()))

    def test_missing_strong_script_is_critical(self):
        M.candidates('import("./Page-9.js")', "/ble/assets/index-x.js")
        self.assertEqual(M.critical(["/ble/assets/Page-9.js"], set()), "/ble/assets/Page-9.js")

    def test_vite_mapdeps_either_spelling(self):
        js = 'const __vite__mapDeps=(i,m=__vite__mapDeps,d=(m.f||(m.f=["assets/Page-1.js","assets/s.css"])))=>i.map(i=>d[i]);'
        r = M.candidates(js, "/ble/assets/index-x.js")
        self.assertTrue(r["/ble/assets/Page-1.js"] and r["/ble/assets/assets/Page-1.js"])
        self.assertIsNone(M.critical(["/ble/assets/assets/Page-1.js", "/ble/assets/assets/s.css"], {"/ble/assets/Page-1.js", "/ble/assets/s.css"}))
        self.assertEqual(M.critical(["/ble/assets/assets/Page-1.js", "/ble/assets/Page-1.js"], set()), "/ble/assets/assets/Page-1.js")

    def test_http_named_file_and_about(self):
        r = M.candidates('import"./http-utils.js";a{background:url(about:blank)}', "/ble/assets/x.js")
        self.assertTrue(r["/ble/assets/http-utils.js"])
        self.assertFalse(M.external)
        self.assertFalse(any("about:" in p for p in r))

    def test_external_and_same_origin(self):
        r = M.candidates('url(//at.alicdn.com/t/font.woff) "https://beeesim.com/static/a.png"', "/ble/assets/s.css")
        self.assertIn("https://at.alicdn.com/t/font.woff", M.external)
        self.assertTrue(r["/static/a.png"])

    def test_bundled_mirror_has_every_strong_reference(self):
        vdir = os.path.join(ROOT, "app", "src", "main", "assets", "versions")
        versions = [d for d in os.listdir(vdir) if not d.startswith(".") and os.path.isdir(os.path.join(vdir, d))]
        self.assertTrue(versions)
        for v in versions:
            fresh()
            site = os.path.join(vdir, v, "site")
            seen, ok, failed, todo = set(), set(), [], ["/ble/index.html"]
            while todo:
                p = todo.pop()
                if p in seen:
                    continue
                seen.add(p)
                f = os.path.join(site, p.lstrip("/").replace("/", os.sep))
                if not os.path.isfile(f):
                    failed.append(p); continue
                ok.add(p)
                if p.lower().endswith((".html", ".js", ".css")):
                    with open(f, encoding="utf-8", errors="replace") as fh:
                        todo.extend(x for x in M.candidates(fh.read(), p) if x.startswith("/ble/"))
            self.assertIsNone(M.critical(failed, ok), v)
            self.assertGreaterEqual(len(ok), 15, v)


    def test_download_policy(self):
        # 只允许 https；第三方主机必须是公网地址；只允许同站内重定向
        for bad in ("http://beeesim.com/ble/", "https://127.0.0.1/x.js", "https://10.0.0.1/x.js", "https://[::1]/x.js"):
            with self.assertRaises(M.PolicyError, msg=bad):
                M._check_target(bad)
        M._check_target("https://beeesim.com/ble/")      # 自家主机：无需 DNS 查询
        h = M._SameSiteRedirects()

        class Req:
            full_url = "https://beeesim.com/ble/a.js"
        for bad in ("https://evil.example/a.js", "http://beeesim.com/ble/a.js"):
            with self.assertRaises(M.PolicyError, msg=bad):
                h.redirect_request(Req, None, 302, "", {}, bad)
        # 超过上限的数据会被拒绝
        import io
        with self.assertRaises(M.PolicyError):
            M._read_capped(io.BytesIO(b"x" * (M.MAX_FILE_BYTES + 1)), "u")
        self.assertEqual(len(M._read_capped(io.BytesIO(b"x" * 10), "u")), 10)

    def test_public_address_rule_matches_java(self):
        # 与 Es9DirectTest.onlyPublicPeerAddresses 同一组用例（两边规则必须一致）
        import ipaddress
        for ok in ("8.8.8.8", "34.120.1.2", "2001:4860:4860::8888", "64:ff9b::808:808", "2002:808:808::1"):
            self.assertTrue(M._is_public(ipaddress.ip_address(ok)), ok)
        for bad in ("127.0.0.1", "10.1.2.3", "172.16.5.5", "192.168.1.1", "169.254.1.1", "100.64.0.1", "0.0.0.0",
                    "224.0.0.1", "198.18.0.1", "::1", "fe80::1", "fd00::1", "::ffff:192.168.1.1",
                    "192.0.2.1", "198.51.100.1", "203.0.113.1", "192.88.99.1",
                    "64:ff9b::a00:1", "64:ff9b:1::c0a8:101", "2002:c0a8:101::1", "::a00:1",
                    "2001:db8::1", "2001:0:4136:e378:8000:63bf:3fff:fdd2"):
            self.assertFalse(M._is_public(ipaddress.ip_address(bad)), bad)

    def test_vkey_matches_java_compareVersion_on_unequal_length(self):
        # Java 的 compareVersion 把缺失的末尾段补 0，所以在那边 "2.3" == "2.3.0"；
        # 而普通的变长 Python tuple 会把较短的那个排为严格更小
        # （tuple 比较把缺失元素视为“更小”，而不是“等于零”）。
        self.assertEqual(M.vkey("2.3"), M.vkey("2.3.0"))
        self.assertEqual(M.vkey("2.3.0.0"), M.vkey("2.3"))
        self.assertLess(M.vkey("2.3.9"), M.vkey("2.3.10"))
        self.assertLess(M.vkey("2.3"), M.vkey("2.4"))

if __name__ == "__main__":
    r = unittest.main(exit=False, verbosity=1).result
    sys.exit(0 if r.wasSuccessful() and r.testsRun > 0 else 1)
