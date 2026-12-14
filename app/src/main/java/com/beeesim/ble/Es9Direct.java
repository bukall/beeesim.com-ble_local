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
 * "es9-direct" plugin: sends the website's ES9+ calls (SGP.22, LPA <-> SM-DP+) straight to the SM-DP+
 * server instead of the website's proxy (/fetch/v2/plugin/esim/rsp/es9plus/execute.do), so the
 * activation data never passes through beeesim.com.
 *
 * Runs natively (not as fetch() in the page): SM-DP+ servers send no CORS headers, and their TLS
 * certificates are usually issued by GSMA / operator certificate issuers that Android does not trust
 * (res/raw/esim_ci_roots.pem). Everything is logged to the Bluetooth log with the prefix "[eSIM直连]",
 * WITHOUT request/response bodies (they contain the eUICC identity / signed session data).
 */
final class Es9Direct {
    private static final String TAG = "[eSIM直连] ";
    private static final Set<String> ACTIONS = new HashSet<>(Arrays.asList(
            "initiateAuthentication", "authenticateClient", "getBoundProfilePackage", "handleNotification", "cancelSession"));
    /** FQDN (SGP.22: the SM-DP+ address is a domain name) with an alphabetic TLD, optional :port */
    private static final Pattern HOST = Pattern.compile("^(?=.{3,253}(:|$))(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,62}[A-Za-z0-9])?\\.)+[A-Za-z][A-Za-z0-9-]{0,61}[A-Za-z0-9](?::\\d{1,5})?$");
    private static final Pattern PROTOCOL = Pattern.compile("^gsma/rsp/v?(\\d+\\.\\d+\\.\\d+)$");
    private static final String DEFAULT_PROTOCOL = "gsma/rsp/v2.2.2";
    private static final int CONNECT_TIMEOUT_MS = 20_000, READ_TIMEOUT_MS = 60_000;
    private static final int MAX_RESPONSE = 4 << 20;   // a bound profile package is far below this

    private static X509Certificate[] ciRoots;

    private Es9Direct() { }

    /**
     * SM-DP+ address accepted for a direct connection: a public domain name only - no IP literal
     * (the page could otherwise POST to LAN addresses through the native side, outside CORS),
     * no localhost, and never beeesim.com itself (that would just be the official server again).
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

    /** special-use / common private DNS suffixes (RFC 6761, RFC 8375, ICANN .internal, common LAN names) */
    private static final String[] PRIVATE_SUFFIXES = {
            ".localhost", ".local", ".internal", ".lan", ".home.arpa", ".localdomain", ".intranet", ".corp", ".home", ".private", ".invalid", ".test", ".example"};

    /** a public unicast address (not loopback / private / link-local / CGNAT / ULA / multicast / reserved) */
    static boolean isPublicAddress(java.net.InetAddress a) {
        if (a == null || a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress()
                || a.isSiteLocalAddress() || a.isMulticastAddress()) return false;
        byte[] b = a.getAddress();
        if (b.length == 4) {
            int b0 = b[0] & 0xff, b1 = b[1] & 0xff;
            if (b0 == 0 || b0 >= 224) return false;                     // "this network", multicast / reserved
            if (b0 == 100 && (b1 & 0xC0) == 64) return false;          // 100.64/10 CGNAT
            if (b0 == 198 && (b1 == 18 || b1 == 19)) return false;     // benchmarking
            if (b0 == 192 && b1 == 0 && (b[2] & 0xff) == 0) return false;      // IETF protocol assignments 192.0.0.0/24
            if (b0 == 192 && b1 == 0 && (b[2] & 0xff) == 2) return false;      // TEST-NET-1 192.0.2.0/24 (RFC 5737, never publicly routed)
            if (b0 == 198 && b1 == 51 && (b[2] & 0xff) == 100) return false;   // TEST-NET-2 198.51.100.0/24
            if (b0 == 203 && b1 == 0 && (b[2] & 0xff) == 113) return false;    // TEST-NET-3 203.0.113.0/24
            if (b0 == 192 && b1 == 88 && (b[2] & 0xff) == 99) return false;    // 192.88.99.0/24, deprecated 6to4 relay anycast (RFC 7526)
        } else if (b.length == 16) {
            if ((b[0] & 0xfe) == 0xfc) return false;                    // fc00::/7 unique local
            int w0 = ((b[0] & 0xff) << 8) | (b[1] & 0xff), w1 = ((b[2] & 0xff) << 8) | (b[3] & 0xff);
            if (w0 == 0x2001 && w1 == 0x0db8) return false;             // 2001:db8::/32 documentation
            if (w0 == 0x2001 && w1 == 0x0000) return false;             // 2001::/32 Teredo (tunnels to any IPv4)
            // addresses that carry an IPv4 address inside: judged by that IPv4 address, otherwise a
            // DNS answer like 64:ff9b::a00:1 (= 10.0.0.1 through NAT64) would pass as "public IPv6"
            byte[] v4 = null;
            if (w0 == 0x0064 && w1 == 0xff9b) v4 = java.util.Arrays.copyOfRange(b, 12, 16);   // 64:ff9b::/96 and 64:ff9b:1::/48 NAT64
            else if (w0 == 0x2002) v4 = java.util.Arrays.copyOfRange(b, 2, 6);               // 2002::/16 6to4
            else {
                boolean compat = true;                                                       // ::a.b.c.d (deprecated IPv4-compatible)
                for (int i = 0; i < 12; i++) if (b[i] != 0) { compat = false; break; }
                if (compat) v4 = java.util.Arrays.copyOfRange(b, 12, 16);
            }
            if (v4 != null) {
                try { return isPublicAddress(java.net.InetAddress.getByAddress(v4)); }
                catch (java.net.UnknownHostException e) { return false; }
            }
        }
        return true;
    }

    /** SSLSocketFactory that refuses a connected socket whose peer is not a public address */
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
            guard(s);   // the plain socket HttpsURLConnection already connected
            return d.createSocket(s, host, port, autoClose);
        }
        @Override public java.net.Socket createSocket(String host, int port) throws IOException { return guard(d.createSocket(host, port)); }
        @Override public java.net.Socket createSocket(String host, int port, java.net.InetAddress la, int lp) throws IOException { return guard(d.createSocket(host, port, la, lp)); }
        @Override public java.net.Socket createSocket(java.net.InetAddress h, int port) throws IOException { return guard(d.createSocket(h, port)); }
        @Override public java.net.Socket createSocket(java.net.InetAddress h, int port, java.net.InetAddress la, int lp) throws IOException { return guard(d.createSocket(h, port, la, lp)); }
    }

    /** the request body the SM-DP+ expects (the proxy format carries extra fields) */
    static String toEs9Body(String action, String siteBodyJson) throws Exception {
        JSONObject in = new JSONObject(siteBodyJson == null || siteBodyJson.isEmpty() ? "{}" : siteBodyJson);
        in.remove("protocol");                                   // proxy-only field (sent as X-Admin-Protocol)
        if (!"initiateAuthentication".equals(action)) in.remove("smdpAddress");   // only InitiateAuthentication carries it (SGP.22 6.5.2.6)
        return in.toString();
    }

    static String normalizeProtocol(String p) {
        Matcher m = PROTOCOL.matcher(p == null ? "" : p.trim());
        return m.matches() ? "gsma/rsp/v" + m.group(1) : DEFAULT_PROTOCOL;
    }

    /**
     * One ES9+ call. Returns {http, body, ms, error, tls, chain, host, action}; never throws.
     * relaxed = do not verify the server certificate (the eUICC still verifies the SM-DP+ signatures).
     */
    static JSONObject call(Context ctx, String host, String action, String siteBody, String protocol, boolean relaxed) {
        JSONObject r = new JSONObject();
        long t0 = SystemClock.elapsedRealtime();
        List<String> chain = new ArrayList<>();
        HttpsURLConnection c = null;   // declared outside the try so the finally below can always disconnect it
        try {
            r.put("host", host).put("action", action);
            if (!isValidHost(host)) throw new IllegalArgumentException("invalid SM-DP+ address: " + host);
            if (!ACTIONS.contains(action)) throw new IllegalArgumentException("unsupported ES9+ function: " + action);
            String proto = normalizeProtocol(protocol);
            byte[] body = toEs9Body(action, siteBody).getBytes(StandardCharsets.UTF_8);
            BleLog.esimI(TAG + "→ " + host + " " + action + " (" + body.length + " B, " + proto + (relaxed ? ", TLS 宽松" : "") + ")");

            c = (HttpsURLConnection) new URL("https://" + host + "/gsma/rsp2/es9plus/" + action).openConnection();
            URL url = c.getURL();
            // DNS rebinding / internal names: refuse a non-public peer address. Checked on the connected
            // socket (the address really used), before any TLS byte is sent. With a system proxy the
            // socket goes to the proxy, which is not the SM-DP+: no check then (TLS still end to end).
            java.util.List<java.net.Proxy> proxies = java.net.ProxySelector.getDefault() == null
                    ? java.util.Collections.emptyList() : java.net.ProxySelector.getDefault().select(url.toURI());
            // an empty list (selector configured but returned no choice) is treated the same as DIRECT
            boolean direct = proxies.isEmpty() || proxies.get(0).type() == java.net.Proxy.Type.DIRECT;
            if (direct) {
                // resolve and check BEFORE opening any socket, not only after: PublicPeerFactory's
                // guard() below runs on the already-connected plain socket, so without this a LAN
                // TCP handshake (connect/refuse/timeout - a port probe) would already have happened
                // by the time a non-public address is caught. A DNS answer can still change between
                // this resolve and the real connect (TOCTOU); guard() stays as the second, authoritative
                // check on the socket that is actually used.
                String hostOnly = host.contains(":") ? host.substring(0, host.indexOf(':')) : host;
                for (java.net.InetAddress ia : java.net.InetAddress.getAllByName(hostOnly)) {
                    if (!isPublicAddress(ia)) throw new IOException("SM-DP+ address resolves to a non-public IP " + ia.getHostAddress() + " - refused");
                }
            }
            c.setSSLSocketFactory(new PublicPeerFactory(sslContext(ctx, relaxed, chain).getSocketFactory(), direct));
            if (relaxed) {
                // the TrustManager above already skips the certificate chain entirely in relaxed
                // mode; HttpsURLConnection's own DEFAULT HostnameVerifier still runs independently of
                // it and would reject a mismatched-SAN cert anyway, silently re-adding exactly the
                // native-layer restriction README.md says relaxed mode does not impose.
                c.setHostnameVerifier((hostname, session) -> true);
            }
            c.setConnectTimeout(CONNECT_TIMEOUT_MS);
            c.setReadTimeout(READ_TIMEOUT_MS);
            c.setUseCaches(false);
            c.setInstanceFollowRedirects(false);   // an ES9+ endpoint never redirects; do not follow to unknown hosts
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
            // moved out of the inner try: a write-body or getResponseCode() failure used to skip
            // disconnect() entirely, leaking the connection until GC finalizes it
            if (c != null) c.disconnect();
        }
        return r;
    }

    /** "Executed-Success" / "Failed 8.1.1/3.8 message" / "no JSON" - no payload data */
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
    private static X509TrustManager strictTm;   // platform trust manager over system CAs + eSIM CIs
    private static long strictTmAt;
    private static final long STRICT_TM_TTL_MS = 5 * 60 * 1000;   // a CA the user disables applies within 5 min

    /**
     * Strict: ONE platform X509TrustManager whose key store holds the SYSTEM CAs ("system:" aliases of
     * AndroidCAStore - certificates the user disabled are not listed) plus res/raw/esim_ci_roots.pem.
     * User-installed CAs ("user:" aliases) are NOT trusted - same as the platform default for apps with
     * targetSdk >= 24 and for the WebView, so a CA installed for debugging / by an MDM / by a malicious
     * prompt cannot read the direct download. The validation itself is Android's, not ours.
     * Relaxed (explicit, one-off user choice): no certificate check at all.
     * The wrapper only records the chain for the log, then delegates.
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

    // delegating wrapper (records the chain for the log); strict validation is the platform's, relaxed is an explicit opt-in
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
