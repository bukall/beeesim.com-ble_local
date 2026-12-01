# -*- coding: utf-8 -*-
"""Reference rules of tools/mirror.py - same cases as app/src/test/.../SiteRefsTest.java.
Run: python tools/test/mirror_rules_test.py   (also run by the core suite)"""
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


    def test_vkey_matches_java_compareVersion_on_unequal_length(self):
        # Java's compareVersion pads a missing trailing segment with 0, so "2.3" == "2.3.0" there;
        # a plain variable-length Python tuple would instead rank the shorter one as strictly less
        # (tuple comparison treats a missing element as "less", not "equal to zero").
        self.assertEqual(M.vkey("2.3"), M.vkey("2.3.0"))
        self.assertEqual(M.vkey("2.3.0.0"), M.vkey("2.3"))
        self.assertLess(M.vkey("2.3.9"), M.vkey("2.3.10"))
        self.assertLess(M.vkey("2.3"), M.vkey("2.4"))

if __name__ == "__main__":
    r = unittest.main(exit=False, verbosity=1).result
    sys.exit(0 if r.wasSuccessful() and r.testsRun > 0 else 1)
