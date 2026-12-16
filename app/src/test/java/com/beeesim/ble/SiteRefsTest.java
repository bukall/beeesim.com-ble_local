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

/** SiteRefs 的规则（与 tools/test/mirror_rules_test.py 对 tools/mirror.py 的用例相同）。 */
public class SiteRefsTest {
    private static Boolean strength(SiteRefs.Refs r, String path) { return r.paths.get(path); }

    @Test public void importsAndAttributesAreStrong() {
        SiteRefs.Refs r = SiteRefs.parse("import{a}from\"./vue-1.js\";import(\"./Page-2.js\");<link href=\"/ble/assets/s.css\">", "/ble/assets/index-x.js");
        assertEquals(Boolean.TRUE, strength(r, "/ble/assets/vue-1.js"));
        assertEquals(Boolean.TRUE, strength(r, "/ble/assets/Page-2.js"));
        assertEquals(Boolean.TRUE, strength(r, "/ble/assets/s.css"));
    }

    @Test public void bareStringIsWeakAndItsAbsenceIsNotCritical() {
        // N1：两种写法都不存在时，像 "worker.js" 这样的库字符串不能中止同步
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
        // B-R3：__vite__mapDeps 里的 "assets/x.js" 相对于 /ble/，所以 /ble/assets/assets/x.js 会 404
        String js = "const __vite__mapDeps=(i,m=__vite__mapDeps,d=(m.f||(m.f=[\"assets/Page-1.js\",\"assets/s.css\"])))=>i.map(i=>d[i]);";
        SiteRefs.Refs r = SiteRefs.parse(js, "/ble/assets/index-x.js");
        assertEquals(Boolean.TRUE, strength(r, "/ble/assets/Page-1.js"));
        assertEquals(Boolean.TRUE, strength(r, "/ble/assets/assets/Page-1.js"));
        Set<String> ok = new HashSet<>(List.of("/ble/assets/Page-1.js", "/ble/assets/s.css"));
        assertNull(SiteRefs.critical(List.of("/ble/assets/assets/Page-1.js", "/ble/assets/assets/s.css"), strongOf(r), r.alt, ok));
        // ……但如果两种写法都不存在，就是真的缺了 chunk
        assertEquals("/ble/assets/assets/Page-1.js",
                SiteRefs.critical(List.of("/ble/assets/assets/Page-1.js", "/ble/assets/Page-1.js"), strongOf(r), r.alt, Collections.emptySet()));
    }

    @Test public void queryStringIsStrippedFromEveryBranch() {
        // 根相对引用（"/ble/..."）也必须去掉防缓存的 "?v=1"，就像绝对 URL 和相对解析分支
        // 已经通过 URI.getPath() 做到的那样——否则 SiteSync 会在磁盘上保存 "x.js?v=1"，
        // 而 LocalAssetServer 查找的是 "x.js"（不带查询串），离线必然 404。
        SiteRefs.Refs r = SiteRefs.parse("<script src=\"/ble/assets/x.js?v=1\"></script>"
                + "<link href=\"https://beeesim.com/ble/assets/y.css?v=2\">", "/ble/index.html");
        assertEquals(Boolean.TRUE, strength(r, "/ble/assets/x.js"));
        assertEquals(Boolean.TRUE, strength(r, "/ble/assets/y.css"));
        for (String p : r.paths.keySet()) assertFalse(p, p.contains("?"));
    }

    @Test public void fragmentAndBaseJoinedQueryAreStrippedToo() {
        // url(/ble/x.svg#icon)（CSS 雪碧图）以及裸相对引用的 byBase 写法
        // （"assets/z.js?v=3" -> /ble/assets/z.js）保存的文件名里都不能保留 '#' / '?'
        SiteRefs.Refs r = SiteRefs.parse("a{background:url(/ble/assets/i.svg#icon)} b{background:url(img/p.png?v=3)}", "/ble/assets/s.css");
        assertEquals(Boolean.TRUE, strength(r, "/ble/assets/i.svg"));
        assertEquals(Boolean.TRUE, strength(r, "/ble/assets/img/p.png"));
        assertEquals(Boolean.TRUE, strength(r, "/ble/img/p.png"));   // byBase 写法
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
     * 针对真实内置镜像的回归保护：用这些规则爬取它，每个指向 /ble/assets/ 的强引用都必须在本地存在——
     * 否则同步这个网站本身就会失败。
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
