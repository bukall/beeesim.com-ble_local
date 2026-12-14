package com.beeesim.ble;

import java.net.URI;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the files a page / script / stylesheet of the website refers to (pure Java, unit-tested in
 * app/src/test). Same rules as candidates() in tools/mirror.py - keep both in step.
 *
 * Every reference is either STRONG or WEAK:
 *  - strong: the browser will really load it - src/href attributes, CSS url(), import / from / import(),
 *    and any string written as an explicit path ("./x.js", "../x.css", "/ble/x.js", "https://...").
 *    Strings inside a Vite __vite__mapDeps list ("assets/x.js", relative to the base) are strong too.
 *  - weak: a bare file-name-looking string somewhere in minified code ("worker.js", "a/b.css"). It may
 *    be a real file or just text, so it is downloaded if it exists, and its absence is NOT an error.
 * Only a missing STRONG script/style makes a downloaded copy unusable (see {@link #critical}).
 */
final class SiteRefs {
    static final String ORIGIN = "https://beeesim.com";
    static final String BASE = "/ble/";
    static final String ASSET_EXT = "(?:js|mjs|css|json|webmanifest|png|jpe?g|gif|webp|svg|ico|woff2?|ttf|otf|eot|mp3|wav|ogg|mp4|webm|wasm|bin|txt|xml)";

    private static final Pattern P_ATTR = Pattern.compile("(?:src|href)\\s*=\\s*[\"']([^\"'#]+)[\"']");
    private static final Pattern P_URL = Pattern.compile("url\\(\\s*[\"']?([^\"')]+?)[\"']?\\s*\\)");
    private static final Pattern P_IMPORT = Pattern.compile("(?:\\bimport\\s*\\(\\s*|\\bimport\\s*|\\bfrom\\s*)[\"'`]([^\"'`]+\\." + ASSET_EXT + ")[\"'`]");
    private static final Pattern P_STR = Pattern.compile("[\"'`]((?:https?:)?(?://[A-Za-z0-9.\\-]+)?(?:\\.{0,2}/)?[A-Za-z0-9_@\\-./%]+\\." + ASSET_EXT + ")(?:\\?[^\"'`]*)?[\"'`]");
    private static final Pattern P_MAPDEPS = Pattern.compile("__vite__mapDeps");

    /** references found in one file */
    static final class Refs {
        /** same-origin path -> strong? */
        final Map<String, Boolean> paths = new LinkedHashMap<>();
        /** third-party absolute URLs (mirrored under site/ext/host/) */
        final Set<String> external = new LinkedHashSet<>();
        /** the two spellings of an ambiguous relative reference, both directions */
        final Map<String, String> alt = new HashMap<>();

        void add(String path, boolean strong) {
            if (path == null || path.isEmpty()) return;
            Boolean was = paths.get(path);
            paths.put(path, (was != null && was) || strong);
        }
    }

    private SiteRefs() { }

    private static boolean explicitPath(String u) {
        return u.startsWith("./") || u.startsWith("../") || u.startsWith("/") || u.matches("(?i)https?://.*");
    }

    static Refs parse(String text, String curPath) {
        Map<String, Boolean> raw = new LinkedHashMap<>();   // candidate -> strong
        for (Pattern p : new Pattern[]{P_ATTR, P_URL, P_IMPORT}) {
            Matcher m = p.matcher(text);
            while (m.find()) raw.put(m.group(1).trim(), true);
        }
        boolean mapDeps = P_MAPDEPS.matcher(text).find();
        Matcher m = P_STR.matcher(text);
        while (m.find()) {
            String u = m.group(1).trim();
            boolean strong = explicitPath(u) || u.startsWith("//") || (mapDeps && u.startsWith("assets/"));
            Boolean was = raw.get(u);
            raw.put(u, (was != null && was) || strong);
        }
        Refs r = new Refs();
        String curDir = curPath.substring(0, curPath.lastIndexOf('/') + 1);
        for (Map.Entry<String, Boolean> e : raw.entrySet()) {
            String u = e.getKey();
            boolean strong = e.getValue();
            if (u.isEmpty() || u.contains("${") || u.startsWith("data:") || u.startsWith("blob:") || u.startsWith("about:")
                    || u.startsWith("javascript:") || u.startsWith("mailto:") || u.startsWith("#")) continue;
            try {
                if (u.startsWith("//")) u = "https:" + u;
                if (u.matches("(?i)https?://.*")) {   // not just startsWith("http"): "http-utils.js" is relative
                    URI x = URI.create(u);
                    String h = x.getHost() == null ? "" : x.getHost().toLowerCase(java.util.Locale.ROOT);
                    if (h.equals("beeesim.com") || h.equals("www.beeesim.com")) r.add(x.getPath(), strong);
                    else if (!h.isEmpty()) r.external.add(u);
                    continue;
                }
                // same-origin path forms below: the query string AND the fragment are never part of
                // the file name. URI.getPath() drops both for byDir, but the root-relative form and
                // byBase are raw string joins - "/ble/x.js?v=1" or url(/ble/i.svg#id) would otherwise be
                // saved under a name LocalAssetServer's path-only lookup can never find offline.
                u = stripQueryAndFragment(u);
                if (u.isEmpty()) continue;
                if (u.startsWith("/")) {
                    r.add(u, strong);
                    continue;
                }
                String byDir = URI.create(ORIGIN + curDir).resolve(u).getPath();
                r.add(byDir, strong);
                if (!u.startsWith(".")) {
                    String byBase = BASE + u;
                    r.add(byBase, strong);
                    if (!byBase.equals(byDir)) { r.alt.put(byDir, byBase); r.alt.put(byBase, byDir); }
                }
            } catch (Exception ignored) { }
        }
        return r;
    }

    /** "x.js?v=1#a" -> "x.js" (cut at the first '?' or '#') */
    static String stripQueryAndFragment(String u) {
        int q = u.indexOf('?'), h = u.indexOf('#');
        int cut = q < 0 ? h : (h < 0 ? q : Math.min(q, h));
        return cut >= 0 ? u.substring(0, cut) : u;
    }

    /**
     * The first failed download that makes the copy unusable, or null: a STRONG reference to a
     * /ble/assets/ script or style whose alternative spelling was not downloaded either.
     */
    static String critical(Iterable<String> failed, Set<String> strong, Map<String, String> alt, Set<String> ok) {
        for (String f : failed) {
            if (!f.startsWith("/ble/assets/") || !(f.endsWith(".js") || f.endsWith(".css"))) continue;
            if (!strong.contains(f)) continue;                       // only seen as a bare string
            String other = alt.get(f);
            if (other != null && ok.contains(other)) continue;       // the other spelling was found
            return f;
        }
        return null;
    }
}
