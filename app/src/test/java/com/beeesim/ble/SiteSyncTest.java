package com.beeesim.ble;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URL;

import org.junit.Test;

/** App 内同步的下载约束（纯函数部分），与 tools/test/mirror_rules_test.py 的 test_download_policy 对应。 */
public class SiteSyncTest {
    @Test public void onlyHttpsAndPublicTargets() throws Exception {
        SiteSync.checkTarget(new URL("https://beeesim.com/ble/"));        // 本站：不需要 DNS
        SiteSync.checkTarget(new URL("https://www.beeesim.com/ble/"));
        SiteSync.checkTarget(new URL("https://8.8.8.8/x.js"));             // 公网 IP 字面量：不需要 DNS
        for (String bad : new String[]{"http://beeesim.com/ble/", "https://127.0.0.1/x.js", "https://10.0.0.1/x.js",
                "https://192.168.1.1/x.js", "https://[::1]/x.js", "https://[64:ff9b::a00:1]/x.js"}) {
            try {
                SiteSync.checkTarget(new URL(bad));
                fail(bad);
            } catch (IOException expected) {
                // 拒绝即可
            }
        }
    }

    @Test public void redirectsOnlyWithinTheSite() {
        assertTrue(SiteSync.sameSite("at.alicdn.com", "at.alicdn.com"));
        assertTrue(SiteSync.sameSite("beeesim.com", "www.beeesim.com"));   // 本站两种写法互通
        assertTrue(SiteSync.sameSite("www.beeesim.com", "beeesim.com"));
        assertFalse(SiteSync.sameSite("beeesim.com", "evil.example"));
        assertFalse(SiteSync.sameSite("at.alicdn.com", "beeesim.com"));
    }

    @Test public void decodedSizeIsCapped() throws Exception {
        assertEquals(10, SiteSync.readCapped(new ByteArrayInputStream(new byte[10]), "u").length);
        assertEquals(SiteSync.MAX_FILE_BYTES, SiteSync.readCapped(new ByteArrayInputStream(new byte[SiteSync.MAX_FILE_BYTES]), "u").length);
        try {
            SiteSync.readCapped(new ByteArrayInputStream(new byte[SiteSync.MAX_FILE_BYTES + 1]), "u");
            fail("over the cap");
        } catch (IOException expected) {
            // 超过上限：拒绝
        }
    }
}
