package com.beeesim.ble;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Rules of SiteRefs (same cases as tools/test/mirror_rules_test.py for tools/mirror.py). */
public class SiteRefsTest {
    private static Boolean strength(SiteRefs.Refs r, String path) { return r.paths.get(path); }

    @Test public void importsAndAttributesAreStrong() {
        SiteRefs.Refs r = SiteRefs.parse("import{a}from\"./vue-1.js\";import(\"./Page-2.js\");<link href=\"/ble/assets/s.css\">", "/ble/assets/index-x.js");
        assertEquals(Boolean.TRUE, strength(r, "/ble/assets/vue-1.js"));
        assertEquals(Boolean.TRUE, strength(r, "/ble/assets/Page-2.js"));
        assertEquals(Boolean.TRUE, strength(r, "/ble/assets/s.css"));
    }

    @Test public void bareStringIsWeakAndItsAbsenceIsNotCritical() {
        // N1: a library string like "worker.js" must not abort the sync when neither spelling exists
        SiteRefs.Refs r = SiteRefs.parse("var w=\"worker.js\";", "/ble/assets/libs-x.js");
        assertEquals(Boolean.FALSE, strength(r, "/ble/assets/worker.js"));
        assertEquals(Boolean.FALSE, strength(r, "/ble/worker.js"));
        Set<String> strong = strongOf(r);
        assertNull(SiteRefs.critical(List.of("/ble/assets/worker.js", "/ble/worker.js"), strong, r.alt, Collections.emptySet()));
    }

    @Test public void missingStrongScriptIsCritical() {
        SiteRefs.Refs r = SiteRefs.parse("import(\"./Page-9.js\")", "/ble/assets/index-x.js");
        assertEquals("/ble/assets/Page-9.js", SiteRefs.critical(List.of("/ble/assets/Page-9.js"), strongOf(r), r.alt, Collections.emptySet()));
    }

    @Test public void viteMapDepsAreStrongAndEitherSpellingIsEnough() {
        // B-R3: "assets/x.js" in __vite__mapDeps is relative to /ble/, so /ble/assets/assets/x.js 404s
        String js = "const __vite__mapDeps=(i,m=__vite__mapDeps,d=(m.f||(m.f=[\"assets/Page-1.js\",\"assets/s.css\"])))=>i.map(i=>d[i]);";
        SiteRefs.Refs r = SiteRefs.parse(js, "/ble/assets/index-x.js");
        assertEquals(Boolean.TRUE, strength(r, "/ble/assets/Page-1.js"));
        assertEquals(Boolean.TRUE, strength(r, "/ble/assets/assets/Page-1.js"));
        Set<String> ok = new HashSet<>(List.of("/ble/assets/Page-1.js", "/ble/assets/s.css"));
        assertNull(SiteRefs.critical(List.of("/ble/assets/assets/Page-1.js", "/ble/assets/assets/s.css"), strongOf(r), r.alt, ok));
        // ...but if neither spelling exists it is a real missing chunk
        assertEquals("/ble/assets/assets/Page-1.js",
                SiteRefs.critical(List.of("/ble/assets/assets/Page-1.js", "/ble/assets/Page-1.js"), strongOf(r), r.alt, Collections.emptySet()));
    }

    @Test public void queryStringIsStrippedFromEveryBranch() {
        // a root-relative reference ("/ble/...") must lose a cache-busting "?v=1" just like the
        // absolute-URL and relative-resolve branches already do via URI.getPath() - otherwise
        // SiteSync would save "x.js?v=1" on disk while LocalAssetServer looks up "x.js" (no query),
        // a guaranteed offline 404.
        SiteRefs.Refs r = SiteRefs.parse("<script src=\"/ble/assets/x.js?v=1\"></script>"
                + "<link href=\"https://beeesim.com/ble/assets/y.css?v=2\">", "/ble/index.html");
        assertEquals(Boolean.TRUE, strength(r, "/ble/assets/x.js"));
        assertEquals(Boolean.TRUE, strength(r, "/ble/assets/y.css"));
        for (String p : r.paths.keySet()) assertFalse(p, p.contains("?"));
    }

    @Test public void fragmentAndBaseJoinedQueryAreStrippedToo() {
        // url(/ble/x.svg#icon) (CSS sprite) and the byBase spelling of a bare relative reference
        // ("assets/z.js?v=3" -> /ble/assets/z.js) must not keep '#' / '?' in the saved file name
        SiteRefs.Refs r = SiteRefs.parse("a{background:url(/ble/assets/i.svg#icon)} b{background:url(img/p.png?v=3)}", "/ble/assets/s.css");
        assertEquals(Boolean.TRUE, strength(r, "/ble/assets/i.svg"));
        assertEquals(Boolean.TRUE, strength(r, "/ble/assets/img/p.png"));
        assertEquals(Boolean.TRUE, strength(r, "/ble/img/p.png"));   // byBase spelling
        for (String p : r.paths.keySet()) assertFalse(p, p.contains("?") || p.contains("#"));
        assertEquals("x.js", SiteRefs.stripQueryAndFragment("x.js#a?b"));
    }

    @Test public void relativeHttpNamedFileIsNotAnUrl_andAboutIsIgnored() {
        SiteRefs.Refs r = SiteRefs.parse("import\"./http-utils.js\";a{background:url(about:blank)}", "/ble/assets/x.js");
        assertEquals(Boolean.TRUE, strength(r, "/ble/assets/http-utils.js"));
        assertTrue(r.external.isEmpty());
        for (String p : r.paths.keySet()) assertFalse(p, p.contains("about:"));
    }

    @Test public void externalAndSameOriginAbsoluteUrls() {
        SiteRefs.Refs r = SiteRefs.parse("url(//at.alicdn.com/t/font.woff) \"https://beeesim.com/static/a.png\"", "/ble/assets/s.css");
        assertTrue(r.external.contains("https://at.alicdn.com/t/font.woff"));
        assertEquals(Boolean.TRUE, strength(r, "/static/a.png"));
    }

    /**
     * Regression guard on the REAL bundled mirror: crawling it with these rules, every strong
     * /ble/assets/ reference must exist locally - otherwise a sync of this very site would fail.
     */
    @Test public void bundledMirrorHasEveryStrongScriptAndStyle() throws Exception {
        File versions = new File("src/main/assets/versions");
        File[] dirs = versions.listFiles(File::isDirectory);
        assertTrue("no bundled version found in " + versions.getAbsolutePath(), dirs != null && dirs.length > 0);
        for (File v : dirs) {
            if (v.getName().startsWith(".")) continue;
            File site = new File(v, "site");
            Set<String> seen = new HashSet<>(), strong = new HashSet<>(), ok = new HashSet<>();
            List<String> failed = new ArrayList<>();
            Map<String, String> alt = new HashMap<>();
            ArrayDeque<String> q = new ArrayDeque<>(List.of("/ble/index.html"));
            while (!q.isEmpty()) {
                String p = q.poll();
                if (!seen.add(p)) continue;
                File f = new File(site, p.substring(1));
                if (!f.isFile()) { failed.add(p); continue; }
                ok.add(p);
                String lower = p.toLowerCase(java.util.Locale.ROOT);
                if (!(lower.endsWith(".html") || lower.endsWith(".js") || lower.endsWith(".css"))) continue;
                SiteRefs.Refs r = SiteRefs.parse(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8), p);
                alt.putAll(r.alt);
                for (Map.Entry<String, Boolean> e : r.paths.entrySet()) {
                    if (e.getValue()) strong.add(e.getKey());
                    if (e.getKey().startsWith("/ble/")) q.add(e.getKey());
                }
            }
            assertNull(v.getName() + ": strong reference missing in the mirror", SiteRefs.critical(failed, strong, alt, ok));
            assertTrue(v.getName() + ": crawl found too few files (" + ok.size() + ")", ok.size() >= 15);
        }
    }

    private static Set<String> strongOf(SiteRefs.Refs r) {
        Set<String> s = new HashSet<>();
        for (Map.Entry<String, Boolean> e : r.paths.entrySet()) if (e.getValue()) s.add(e.getKey());
        return s;
    }
}
