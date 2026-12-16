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
 * 找出网站的页面 / 脚本 / 样式表引用了哪些文件（纯 Java，单元测试在 app/src/test）。
 * 规则与 tools/mirror.py 里的 candidates() 相同——两边要保持同步。
 *
 * 每个引用要么是强引用（STRONG），要么是弱引用（WEAK）：
 *  - 强引用：浏览器确实会加载它——src/href 属性、CSS url()、import / from / import()，
 *    以及任何写成显式路径的字符串（"./x.js"、"../x.css"、"/ble/x.js"、"https://..."）。
 *    Vite __vite__mapDeps 列表里的字符串（"assets/x.js"，相对于 base）也是强引用。
 *  - 弱引用：压缩代码里某处看起来像文件名的裸字符串（"worker.js"、"a/b.css"）。它可能是真实文件，
 *    也可能只是文本，所以存在就下载，不存在也不算错误。
 * 只有缺少强引用的脚本/样式才会让下载的副本不可用（见 {@link #critical}）。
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

    /** 在一个文件里找到的引用 */
    static final class Refs {
        /** 同源路径 -> 是否强引用 */
        final Map<String, Boolean> paths = new LinkedHashMap<>();
        /** 第三方绝对 URL（镜像到 site/ext/host/ 下） */
        final Set<String> external = new LinkedHashSet<>();
        /** 有歧义的相对引用的两种写法，双向记录 */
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
        Map<String, Boolean> raw = new LinkedHashMap<>();   // 候选 -> 是否强引用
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
                if (u.matches("(?i)https?://.*")) {   // 不能只看 startsWith("http")："http-utils.js" 是相对路径
                    URI x = URI.create(u);
                    String h = x.getHost() == null ? "" : x.getHost().toLowerCase(java.util.Locale.ROOT);
                    if (h.equals("beeesim.com") || h.equals("www.beeesim.com")) r.add(x.getPath(), strong);
                    else if (!h.isEmpty()) r.external.add(u);
                    continue;
                }
                // 下面是同源路径的几种形式：查询串和片段（fragment）都不属于文件名。byDir 经
                // URI.getPath() 会去掉两者，但根相对形式和 byBase 是直接拼字符串——否则 "/ble/x.js?v=1"
                // 或 url(/ble/i.svg#id) 会以 LocalAssetServer 只按路径查找时离线永远找不到的名字保存。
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

    /** "x.js?v=1#a" -> "x.js"（在第一个 '?' 或 '#' 处截断） */
    static String stripQueryAndFragment(String u) {
        int q = u.indexOf('?'), h = u.indexOf('#');
        int cut = q < 0 ? h : (h < 0 ? q : Math.min(q, h));
        return cut >= 0 ? u.substring(0, cut) : u;
    }

    /**
     * 第一个导致副本不可用的下载失败项，没有则为 null：即对 /ble/assets/ 下脚本或样式的强引用，
     * 且其另一种写法也没有下载到。
     */
    static String critical(Iterable<String> failed, Set<String> strong, Map<String, String> alt, Set<String> ok) {
        for (String f : failed) {
            if (!f.startsWith("/ble/assets/") || !(f.endsWith(".js") || f.endsWith(".css"))) continue;
            if (!strong.contains(f)) continue;                       // 只以裸字符串出现过
            String other = alt.get(f);
            if (other != null && ok.contains(other)) continue;       // 另一种写法已找到
            return f;
        }
        return null;
    }
}
