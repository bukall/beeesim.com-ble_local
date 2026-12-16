package com.beeesim.ble;

import android.content.Context;
import android.os.SystemClock;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * "es9-direct" 插件：把网站的 ES9+ 调用（SGP.22，LPA <-> SM-DP+）直接发往 SM-DP+ 服务器，
 * 而不经网站的代理（/fetch/v2/plugin/esim/rsp/es9plus/execute.do），因此激活数据从不经过 beeesim.com。
 *
 * 在原生侧运行（而不是页面里的 fetch()）：SM-DP+ 服务器不发送 CORS 头，且其 TLS 证书通常由
 * Android 不信任的 GSMA / 运营商证书颁发者签发（res/raw/esim_ci_roots.pem）。所有内容都以前缀
 * "[eSIM直连]" 记入蓝牙日志，但**不含**请求/响应体（其中包含 eUICC 身份 / 已签名的会话数据）。
 */
final class Es9Direct {
    private static final String TAG = "[eSIM直连] ";
    private static final Set<String> ACTIONS = new HashSet<>(Arrays.asList(
            "initiateAuthentication", "authenticateClient", "getBoundProfilePackage", "handleNotification", "cancelSession"));
    /** FQDN（SGP.22：SM-DP+ 地址是域名），TLD 须以字母开头，可带 :port */
    private static final Pattern HOST = Pattern.compile("^(?=.{3,253}(:|$))(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,62}[A-Za-z0-9])?\\.)+[A-Za-z][A-Za-z0-9-]{0,61}[A-Za-z0-9](?::\\d{1,5})?$");
    private static final Pattern PROTOCOL = Pattern.compile("^gsma/rsp/v?(\\d+\\.\\d+\\.\\d+)$");
    private static final String DEFAULT_PROTOCOL = "gsma/rsp/v2.2.2";
    private static final int CONNECT_TIMEOUT_MS = 20_000, READ_TIMEOUT_MS = 60_000;
    private static final int MAX_RESPONSE = 4 << 20;   // 一个 bound profile package 远小于此值

    private static X509Certificate[] ciRoots;

    private Es9Direct() { }

    /**
     * 直连可接受的 SM-DP+ 地址：只允许公网域名——不允许 IP 字面量
     * （否则页面可借原生侧绕开 CORS 向局域网地址 POST），不允许 localhost，
     * 也绝不允许 beeesim.com 本身（那又成了官方服务器）。
     */
    static boolean isValidHost(String host) {
        if (host == null || !HOST.matcher(host).matches()) return false;
        String h = host.toLowerCase(java.util.Locale.ROOT);
        int colon = h.indexOf(':');
        if (colon >= 0) {
            int port = Integer.parseInt(h.substring(colon + 1));
            if (port < 1 || port > 65535) return false;
            h = h.substring(0, colon);
        }
        if (h.equals("beeesim.com") || h.endsWith(".beeesim.com")) return false;
        for (String s : PRIVATE_SUFFIXES) if (h.endsWith(s)) return false;
        return true;
    }

    /** 特殊用途 / 常见私有 DNS 后缀（RFC 6761、RFC 8375、ICANN .internal、常见局域网名称） */
    private static final String[] PRIVATE_SUFFIXES = {
            ".localhost", ".local", ".internal", ".lan", ".home.arpa", ".localdomain", ".intranet", ".corp", ".home", ".private", ".invalid", ".test", ".example"};

    /** 公网单播地址（非回环 / 私有 / 链路本地 / CGNAT / ULA / 组播 / 保留地址） */
    static boolean isPublicAddress(java.net.InetAddress a) {
        if (a == null || a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress()
                || a.isSiteLocalAddress() || a.isMulticastAddress()) return false;
        byte[] b = a.getAddress();
        if (b.length == 4) {
            int b0 = b[0] & 0xff, b1 = b[1] & 0xff;
            if (b0 == 0 || b0 >= 224) return false;                     // “本网络”、组播 / 保留
            if (b0 == 100 && (b1 & 0xC0) == 64) return false;          // 100.64/10 CGNAT
            if (b0 == 198 && (b1 == 18 || b1 == 19)) return false;     // 基准测试网段
            if (b0 == 192 && b1 == 0 && (b[2] & 0xff) == 0) return false;      // IETF 协议分配 192.0.0.0/24
            if (b0 == 192 && b1 == 0 && (b[2] & 0xff) == 2) return false;      // TEST-NET-1 192.0.2.0/24（RFC 5737，从不在公网路由）
            if (b0 == 198 && b1 == 51 && (b[2] & 0xff) == 100) return false;   // TEST-NET-2 198.51.100.0/24
            if (b0 == 203 && b1 == 0 && (b[2] & 0xff) == 113) return false;    // TEST-NET-3 203.0.113.0/24
            if (b0 == 192 && b1 == 88 && (b[2] & 0xff) == 99) return false;    // 192.88.99.0/24，已废弃的 6to4 中继任播（RFC 7526）
        } else if (b.length == 16) {
            if ((b[0] & 0xfe) == 0xfc) return false;                    // fc00::/7 唯一本地地址
            int w0 = ((b[0] & 0xff) << 8) | (b[1] & 0xff), w1 = ((b[2] & 0xff) << 8) | (b[3] & 0xff);
            if (w0 == 0x2001 && w1 == 0x0db8) return false;             // 2001:db8::/32 文档用地址
            if (w0 == 0x2001 && w1 == 0x0000) return false;             // 2001::/32 Teredo（可隧道到任意 IPv4）
            // 内嵌 IPv4 地址的地址：按内嵌的 IPv4 地址判断，否则像 64:ff9b::a00:1
            // （= 经 NAT64 的 10.0.0.1）这样的 DNS 应答会被当成“公网 IPv6”放行
            byte[] v4 = null;
            if (w0 == 0x0064 && w1 == 0xff9b) v4 = java.util.Arrays.copyOfRange(b, 12, 16);   // 64:ff9b::/96 与 64:ff9b:1::/48 NAT64
            else if (w0 == 0x2002) v4 = java.util.Arrays.copyOfRange(b, 2, 6);               // 2002::/16 6to4
            else {
                boolean zeros10 = true;                                                      // ::ffff:a.b.c.d（IPv4 映射）与 ::a.b.c.d（已废弃的 IPv4 兼容）
                for (int i = 0; i < 10; i++) if (b[i] != 0) { zeros10 = false; break; }
                if (zeros10 && (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff) v4 = java.util.Arrays.copyOfRange(b, 12, 16);
                else if (zeros10 && b[10] == 0 && b[11] == 0) v4 = java.util.Arrays.copyOfRange(b, 12, 16);
            }
            if (v4 != null) {
                try { return isPublicAddress(java.net.InetAddress.getByAddress(v4)); }
                catch (java.net.UnknownHostException e) { return false; }
            }
        }
        return true;
    }

    /** 拒绝对端不是公网地址的已连接 socket 的 SSLSocketFactory */
    static final class PublicPeerFactory extends javax.net.ssl.SSLSocketFactory {
        private final javax.net.ssl.SSLSocketFactory d;
        private final boolean check;
        PublicPeerFactory(javax.net.ssl.SSLSocketFactory d, boolean check) { this.d = d; this.check = check; }
        private java.net.Socket guard(java.net.Socket s) throws IOException {
            if (!check || s == null || !s.isConnected()) return s;
            java.net.InetAddress a = s.getInetAddress();
            if (!isPublicAddress(a)) {
                try { s.close(); } catch (IOException ignored) { }
                throw new IOException("SM-DP+ address resolves to a non-public IP " + (a == null ? "?" : a.getHostAddress()) + " - refused");
            }
            return s;
        }
        @Override public String[] getDefaultCipherSuites() { return d.getDefaultCipherSuites(); }
        @Override public String[] getSupportedCipherSuites() { return d.getSupportedCipherSuites(); }
        @Override public java.net.Socket createSocket(java.net.Socket s, String host, int port, boolean autoClose) throws IOException {
            guard(s);   // HttpsURLConnection 已连接好的明文 socket
            return d.createSocket(s, host, port, autoClose);
        }
        @Override public java.net.Socket createSocket(String host, int port) throws IOException { return guard(d.createSocket(host, port)); }
        @Override public java.net.Socket createSocket(String host, int port, java.net.InetAddress la, int lp) throws IOException { return guard(d.createSocket(host, port, la, lp)); }
        @Override public java.net.Socket createSocket(java.net.InetAddress h, int port) throws IOException { return guard(d.createSocket(h, port)); }
        @Override public java.net.Socket createSocket(java.net.InetAddress h, int port, java.net.InetAddress la, int lp) throws IOException { return guard(d.createSocket(h, port, la, lp)); }
    }

    /** SM-DP+ 期望的请求体（代理格式带有额外字段） */
    static String toEs9Body(String action, String siteBodyJson) throws Exception {
        JSONObject in = new JSONObject(siteBodyJson == null || siteBodyJson.isEmpty() ? "{}" : siteBodyJson);
        in.remove("protocol");                                   // 仅代理使用的字段（改作 X-Admin-Protocol 发送）
        if (!"initiateAuthentication".equals(action)) in.remove("smdpAddress");   // 只有 InitiateAuthentication 携带它（SGP.22 6.5.2.6）
        return in.toString();
    }

    static String normalizeProtocol(String p) {
        Matcher m = PROTOCOL.matcher(p == null ? "" : p.trim());
        return m.matches() ? "gsma/rsp/v" + m.group(1) : DEFAULT_PROTOCOL;
    }

    /**
     * 一次 ES9+ 调用。返回 {http, body, ms, error, tls, chain, host, action}；从不抛异常。
     * relaxed = 不校验服务器证书（eUICC 仍会校验 SM-DP+ 的签名）。
     */
    static JSONObject call(Context ctx, String host, String action, String siteBody, String protocol, boolean relaxed) {
        JSONObject r = new JSONObject();
        long t0 = SystemClock.elapsedRealtime();
        List<String> chain = new ArrayList<>();
        HttpsURLConnection c = null;   // 声明在 try 之外，以便下面的 finally 总能断开它
        try {
            r.put("host", host).put("action", action);
            if (!isValidHost(host)) throw new IllegalArgumentException("invalid SM-DP+ address: " + host);
            if (!ACTIONS.contains(action)) throw new IllegalArgumentException("unsupported ES9+ function: " + action);
            String proto = normalizeProtocol(protocol);
            byte[] body = toEs9Body(action, siteBody).getBytes(StandardCharsets.UTF_8);
            BleLog.esimI(TAG + "→ " + host + " " + action + " (" + body.length + " B, " + proto + (relaxed ? ", TLS 宽松" : "") + ")");

            c = (HttpsURLConnection) new URL("https://" + host + "/gsma/rsp2/es9plus/" + action).openConnection();
            URL url = c.getURL();
            // DNS 重绑定 / 内部名称：拒绝非公网的对端地址。在已连接的 socket（真正使用的地址）上、
            // 发送任何 TLS 字节之前检查。若有系统代理，socket 连的是代理而非 SM-DP+：此时不检查
            // （TLS 仍是端到端的）。
            java.util.List<java.net.Proxy> proxies = java.net.ProxySelector.getDefault() == null
                    ? java.util.Collections.emptyList() : java.net.ProxySelector.getDefault().select(url.toURI());
            // 空列表（配置了 selector 但没有返回任何选择）按 DIRECT 处理
            boolean direct = proxies.isEmpty() || proxies.get(0).type() == java.net.Proxy.Type.DIRECT;
            if (direct) {
                // 在打开任何 socket **之前**就解析并检查，而不仅是之后：下面 PublicPeerFactory 的
                // guard() 运行在已连接的明文 socket 上，若没有这一步，等发现非公网地址时，一次局域网
                // TCP 握手（连接/拒绝/超时——即一次端口探测）已经发生了。DNS 应答在这次解析与真正连接
                // 之间仍可能变化（TOCTOU）；guard() 保留为第二道、以实际使用的 socket 为准的权威检查。
                String hostOnly = host.contains(":") ? host.substring(0, host.indexOf(':')) : host;
                for (java.net.InetAddress ia : java.net.InetAddress.getAllByName(hostOnly)) {
                    if (!isPublicAddress(ia)) throw new IOException("SM-DP+ address resolves to a non-public IP " + ia.getHostAddress() + " - refused");
                }
            }
            c.setSSLSocketFactory(new PublicPeerFactory(sslContext(ctx, relaxed, chain).getSocketFactory(), direct));
            if (relaxed) {
                // 宽松模式下上面的 TrustManager 已完全跳过证书链校验；但 HttpsURLConnection 自带的
                // 默认 HostnameVerifier 仍独立运行，照样会拒绝 SAN 不匹配的证书，等于悄悄重新加上了
                // README.md 所说宽松模式不会施加的那条原生层限制。
                c.setHostnameVerifier((hostname, session) -> true);
            }
            c.setConnectTimeout(CONNECT_TIMEOUT_MS);
            c.setReadTimeout(READ_TIMEOUT_MS);
            c.setUseCaches(false);
            c.setInstanceFollowRedirects(false);   // ES9+ 端点从不重定向；不跟随跳转到未知主机
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json;charset=UTF-8");
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("User-Agent", "gsma-rsp-lpad");
            c.setRequestProperty("X-Admin-Protocol", proto);
            c.setFixedLengthStreamingMode(body.length);
            try (OutputStream os = c.getOutputStream()) { os.write(body); }
            int code = c.getResponseCode();
            String text;
            try (InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream()) { text = read(in); }
            long ms = SystemClock.elapsedRealtime() - t0;
            r.put("http", code).put("body", text).put("ms", ms);
            BleLog.esimI(TAG + "← " + action + " HTTP " + code + " " + summary(text) + " " + text.length() + " B " + ms + " ms");
        } catch (Throwable e) {
            long ms = SystemClock.elapsedRealtime() - t0;
            boolean tls = e instanceof SSLException || e.getCause() instanceof CertificateException;
            try {
                r.put("error", BleBridge.msg(e)).put("errorType", e.getClass().getSimpleName()).put("tls", tls).put("ms", ms);
                if (!chain.isEmpty()) r.put("chain", new JSONArray(chain));
            } catch (Exception ignored) { }
            BleLog.esimE(TAG + "✗ " + host + " " + action + " " + e.getClass().getSimpleName() + ": " + BleBridge.msg(e)
                    + (e.getCause() != null ? " ← " + BleBridge.msg(e.getCause()) : "") + " (" + ms + " ms)");
            for (String s : chain) BleLog.esimE(TAG + "  证书链 " + s);
        } finally {
            // 从内层 try 移出：以前写请求体或 getResponseCode() 失败时会完全跳过
            // disconnect()，连接一直泄漏到被 GC 回收
            if (c != null) c.disconnect();
        }
        return r;
    }

    /** "Executed-Success" / "Failed 8.1.1/3.8 message" / "(not JSON)" 等——不含任何负载数据 */
    static String summary(String text) {
        try {
            if (text == null || text.isEmpty()) return "(empty)";
            JSONObject fes = new JSONObject(text).optJSONObject("header");
            fes = fes == null ? null : fes.optJSONObject("functionExecutionStatus");
            if (fes == null) return "(no header)";
            String s = fes.optString("status");
            JSONObject sc = fes.optJSONObject("statusCodeData");
            if (sc != null) s += " " + sc.optString("subjectCode") + "/" + sc.optString("reasonCode") + " " + sc.optString("message");
            return s;
        } catch (Exception e) {
            return "(not JSON)";
        }
    }

    private static String read(InputStream in) throws IOException {
        if (in == null) return "";
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) {
            b.write(buf, 0, n);
            if (b.size() > MAX_RESPONSE) throw new IOException("response too large");
        }
        return b.toString(StandardCharsets.UTF_8.name());
    }

    // ------------------------------------------------------------------ TLS
    private static X509TrustManager strictTm;   // 基于系统 CA + eSIM CI 的平台 trust manager
    private static long strictTmAt;
    private static final long STRICT_TM_TTL_MS = 5 * 60 * 1000;   // 用户停用某个 CA 后 5 分钟内生效

    /**
     * 严格：**一个**平台 X509TrustManager，其 key store 包含**系统** CA（AndroidCAStore 的 "system:"
     * 别名——用户停用的证书不会列出）以及 res/raw/esim_ci_roots.pem。
     * 用户安装的 CA（"user:" 别名）**不**信任——与 targetSdk >= 24 的应用及 WebView 的平台默认行为一致，
     * 这样为调试安装的 / MDM 安装的 / 被恶意提示诱导安装的 CA 都无法读取直连下载内容。校验本身由 Android 完成，不是我们自己实现。
     * 宽松（用户明确的一次性选择）：完全不校验证书。
     * 包装层只为日志记录证书链，然后委托处理。
     */
    static boolean trustedSystemAlias(String alias) { return alias != null && alias.startsWith("system:"); }

    private static synchronized X509TrustManager strictTrustManager(Context ctx) throws Exception {
        long now = SystemClock.elapsedRealtime();
        if (strictTm != null && now - strictTmAt < STRICT_TM_TTL_MS) return strictTm;
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        KeyStore sys = KeyStore.getInstance("AndroidCAStore");
        sys.load(null, null);
        int n = 0, skipped = 0;
        for (java.util.Enumeration<String> e = sys.aliases(); e.hasMoreElements(); ) {
            String a = e.nextElement();
            if (!trustedSystemAlias(a)) { skipped++; continue; }
            java.security.cert.Certificate c = sys.getCertificate(a);
            if (c != null) { ks.setCertificateEntry("sys" + (n++), c); }
        }
        int i = 0;
        for (X509Certificate c : ciRoots(ctx)) ks.setCertificateEntry("esim" + (i++), c);
        TrustManagerFactory f = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        f.init(ks);
        strictTm = firstX509(f.getTrustManagers());
        strictTmAt = now;
        BleLog.esimI(TAG + "证书校验：" + n + " 个系统根证书 + " + i + " 个 eSIM 根证书" + (skipped > 0 ? "（不信任 " + skipped + " 个用户安装的证书）" : ""));
        return strictTm;
    }

    // 委托包装（为日志记录证书链）；严格校验由平台完成，宽松模式需用户明确开启
    @android.annotation.SuppressLint({"CustomX509TrustManager", "TrustAllX509TrustManager"})
    private static SSLContext sslContext(Context ctx, boolean relaxed, List<String> chainOut) throws Exception {
        final X509TrustManager platform = relaxed ? null : strictTrustManager(ctx);
        final X509Certificate[] cis = ciRoots(ctx);
        X509TrustManager tm = new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] c, String a) throws CertificateException { throw new CertificateException("no client auth"); }
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                chainOut.clear();
                for (X509Certificate x : chain) chainOut.add(x.getSubjectX500Principal().getName() + "  ← " + x.getIssuerX500Principal().getName());
                if (platform == null) {
                    BleLog.esimW(TAG + "TLS 宽松模式：未校验服务器证书 " + (chain.length > 0 ? chain[0].getSubjectX500Principal().getName() : ""));
                    return;
                }
                try {
                    platform.checkServerTrusted(chain, authType);
                } catch (CertificateException e) {
                    throw new CertificateException("证书不受系统或 GSMA eSIM 根证书信任", e);
                }
                if (chain.length > 0) {
                    javax.security.auth.x500.X500Principal top = chain[chain.length - 1].getIssuerX500Principal();
                    for (X509Certificate ci : cis)
                        if (ci.getSubjectX500Principal().equals(top)) { BleLog.esimI(TAG + "TLS 证书由 eSIM 根证书签发：" + top.getName()); break; }
                }
            }
            @Override public X509Certificate[] getAcceptedIssuers() {
                return platform == null ? new X509Certificate[0] : platform.getAcceptedIssuers();
            }
        };
        SSLContext s = SSLContext.getInstance("TLS");
        s.init(null, new TrustManager[]{tm}, null);
        return s;
    }

    private static X509TrustManager firstX509(TrustManager[] tms) {
        for (TrustManager t : tms) if (t instanceof X509TrustManager) return (X509TrustManager) t;
        throw new IllegalStateException("no X509TrustManager");
    }

    private static synchronized X509Certificate[] ciRoots(Context ctx) throws Exception {
        if (ciRoots != null) return ciRoots;
        String pem;
        try (InputStream in = ctx.getResources().openRawResource(R.raw.esim_ci_roots)) { pem = read(in); }
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        List<X509Certificate> out = new ArrayList<>();
        Matcher m = Pattern.compile("-----BEGIN CERTIFICATE-----([A-Za-z0-9+/=\\s]+)-----END CERTIFICATE-----").matcher(pem);
        while (m.find()) {
            byte[] der = Base64.decode(m.group(1).replaceAll("\\s", ""), Base64.DEFAULT);
            out.add((X509Certificate) cf.generateCertificate(new java.io.ByteArrayInputStream(der)));
        }
        ciRoots = out.toArray(new X509Certificate[0]);
        BleLog.esimI(TAG + "已加载 " + ciRoots.length + " 个 eSIM 根证书");
        return ciRoots;
    }

}
