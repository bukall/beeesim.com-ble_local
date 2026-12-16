package com.beeesim.ble;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

/** eSIM 直连下载中的纯逻辑部分（请求体、协议头、主机检查、日志摘要）。 */
public class Es9DirectTest {
    @Test public void bodyKeepsOnlyWhatTheSmdpExpects() throws Exception {
        String site = "{\"smdpAddress\":\"rsp.example.com\",\"euiccChallenge\":\"AA\",\"euiccInfo1\":\"BB\",\"protocol\":\"gsma/rsp/v2.2.2\"}";
        JSONObject ia = new JSONObject(Es9Direct.toEs9Body("initiateAuthentication", site));
        assertEquals("rsp.example.com", ia.getString("smdpAddress"));   // 只有 InitiateAuthentication 携带它
        assertEquals("AA", ia.getString("euiccChallenge"));
        assertFalse(ia.has("protocol"));                                // 改作 X-Admin-Protocol 头发送
        for (String fn : new String[]{"authenticateClient", "getBoundProfilePackage", "handleNotification", "cancelSession"}) {
            JSONObject o = new JSONObject(Es9Direct.toEs9Body(fn, "{\"transactionId\":\"T\",\"smdpAddress\":\"rsp.example.com\",\"protocol\":\"x\"}"));
            assertEquals(fn, "T", o.getString("transactionId"));
            assertFalse(fn, o.has("smdpAddress"));
            assertFalse(fn, o.has("protocol"));
        }
        assertEquals("{}", Es9Direct.toEs9Body("handleNotification", ""));
    }

    @Test public void protocolHeader() {
        assertEquals("gsma/rsp/v2.2.2", Es9Direct.normalizeProtocol("gsma/rsp/v2.2.2"));
        assertEquals("gsma/rsp/v2.3.0", Es9Direct.normalizeProtocol(" gsma/rsp/2.3.0 "));
        assertEquals("gsma/rsp/v2.2.2", Es9Direct.normalizeProtocol(null));
        assertEquals("gsma/rsp/v2.2.2", Es9Direct.normalizeProtocol("gsma/rsp/vundefined"));
        assertEquals("gsma/rsp/v2.2.2", Es9Direct.normalizeProtocol("x\r\nInjected: 1"));
    }

    @Test public void hostCheck() {
        for (String ok : new String[]{"rsp-eu.redteamobile.com", "rsp.truphone.com", "consumer.rsp.world", "smdp.example.co.uk:443", "a-b.c1.io"})
            assertTrue(ok, Es9Direct.isValidHost(ok));
        for (String bad : new String[]{null, "", "localhost", "192.168.1.1", "10.0.0.1:8443", "[::1]", "beeesim.com", "api.beeesim.com",
                "printer.local", "x.localhost", "host", "rsp.example.com/evil", "rsp.example.com:0", "rsp.example.com:70000",
                "rsp.example.com?x", "user@rsp.example.com", "-bad.example.com", "rsp.example.123"})
            assertFalse(String.valueOf(bad), Es9Direct.isValidHost(bad));
    }

    @Test public void privateDnsNamesRefused() {
        for (String bad : new String[]{"smdp.internal", "router.lan", "nas.home.arpa", "x.localdomain", "a.corp", "b.home", "c.test"})
            assertFalse(bad, Es9Direct.isValidHost(bad));
    }

    @Test public void onlyPublicPeerAddresses() throws Exception {
        for (String ok : new String[]{"8.8.8.8", "34.120.1.2", "2001:4860:4860::8888",
                "64:ff9b::808:808", "2002:808:808::1"})                                    // 公网 IPv4 的 NAT64 / 6to4 形式
            assertTrue(ok, Es9Direct.isPublicAddress(java.net.InetAddress.getByName(ok)));
        for (String bad : new String[]{"127.0.0.1", "10.1.2.3", "172.16.5.5", "192.168.1.1", "169.254.1.1", "100.64.0.1", "0.0.0.0",
                "224.0.0.1", "198.18.0.1", "::1", "fe80::1", "fd00::1", "::ffff:192.168.1.1",
                "192.0.2.1", "198.51.100.1", "203.0.113.1", "192.88.99.1",                        // 文档用地址 / 6to4 中继
                "64:ff9b::a00:1", "64:ff9b:1::c0a8:101", "2002:c0a8:101::1", "::a00:1",            // 以 NAT64 / 6to4 / IPv4 兼容形式包装的私有 IPv4
                "2001:db8::1", "2001:0:4136:e378:8000:63bf:3fff:fdd2"})                            // 文档用地址 / Teredo
            assertFalse(bad, Es9Direct.isPublicAddress(java.net.InetAddress.getByName(bad)));
        // 显式构造 IPv4 映射的 IPv6 地址（getByName 可能把它归一化成 Inet4Address，测不到 IPv6 分支）
        byte[] mappedPriv = new byte[16];
        mappedPriv[10] = (byte) 0xff; mappedPriv[11] = (byte) 0xff;
        mappedPriv[12] = 10; mappedPriv[13] = 0; mappedPriv[14] = 0; mappedPriv[15] = 1;
        assertFalse("::ffff:10.0.0.1", Es9Direct.isPublicAddress(java.net.InetAddress.getByAddress(mappedPriv)));
        byte[] mappedPub = new byte[16];
        mappedPub[10] = (byte) 0xff; mappedPub[11] = (byte) 0xff;
        mappedPub[12] = 8; mappedPub[13] = 8; mappedPub[14] = 8; mappedPub[15] = 8;
        assertTrue("::ffff:8.8.8.8", Es9Direct.isPublicAddress(java.net.InetAddress.getByAddress(mappedPub)));
    }

    @Test public void onlySystemCasTrusted() {
        assertTrue(Es9Direct.trustedSystemAlias("system:a1b2c3d4.0"));
        assertFalse(Es9Direct.trustedSystemAlias("user:a1b2c3d4.0"));   // 用户安装的 CA
        assertFalse(Es9Direct.trustedSystemAlias(null));
    }

    @Test public void logSummaryNeverContainsPayload() {
        String ok = "{\"header\":{\"functionExecutionStatus\":{\"status\":\"Executed-Success\"}},\"transactionId\":\"SECRET-TX\",\"serverSigned1\":\"SECRET\"}";
        assertEquals("Executed-Success", Es9Direct.summary(ok));
        String failed = "{\"header\":{\"functionExecutionStatus\":{\"status\":\"Failed\",\"statusCodeData\":{\"subjectCode\":\"8.2.6\",\"reasonCode\":\"3.8\",\"message\":\"Refused\"}}}}";
        assertEquals("Failed 8.2.6/3.8 Refused", Es9Direct.summary(failed));
        assertEquals("(empty)", Es9Direct.summary(""));
        assertEquals("(not JSON)", Es9Direct.summary("<html>"));
        assertEquals("(no header)", Es9Direct.summary("{\"transactionId\":\"SECRET\"}"));
    }
}
