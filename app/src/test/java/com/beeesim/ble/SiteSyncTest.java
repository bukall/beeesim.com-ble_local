package com.beeesim.ble;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.File;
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

    private static void write(File f, String s) throws IOException {
        //noinspection ResultOfMethodCallIgnored
        f.getParentFile().mkdirs();
        try (java.io.FileOutputStream os = new java.io.FileOutputStream(f)) {
            os.write(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    private static String read(File f) throws IOException {
        return VersionManager.readString(new java.io.FileInputStream(f));
    }

    @Test public void repairSyncsByContentAndCleansLeftovers() throws Exception {
        File base = java.nio.file.Files.createTempDirectory("siterepair").toFile();
        try {
            File src = new File(base, "src"), dst = new File(base, "dst");
            write(new File(src, "site/ble/index.html"), "new-index");
            write(new File(src, "site/ble/assets/a.js"), "same");
            write(new File(src, "site/ble/assets/b.js"), "changed");
            write(new File(src, "version.json"), "SRC-VERSION");
            write(new File(dst, "site/ble/index.html"), "old-index");
            write(new File(dst, "site/ble/assets/a.js"), "same");
            write(new File(dst, "site/ble/assets/b.js"), "old");
            write(new File(dst, "version.json"), "DST-VERSION");
            write(new File(dst, "site/ble/assets/leftover.js.tmp"), "x");
            write(new File(dst, "site/ble/assets/old.js.old"), "x");
            int n = SiteSync.repair(src, dst, src);
            assertEquals(2, n);   // 首页 + 内容变化的 b.js；相同内容不重写
            assertEquals("new-index", read(new File(dst, "site/ble/index.html")));
            assertEquals("changed", read(new File(dst, "site/ble/assets/b.js")));
            assertEquals("DST-VERSION", read(new File(dst, "version.json")));   // 版本元数据不被源覆盖
            org.junit.Assert.assertFalse(new File(dst, "site/ble/assets/leftover.js.tmp").exists());
            org.junit.Assert.assertFalse(new File(dst, "site/ble/assets/old.js.old").exists());
            // 残留的临时文件不计入版本统计
            write(new File(dst, "site/ble/assets/z.js.tmp"), "12345");
            write(new File(dst, "site/ble/assets/z.js.old"), "12345");
            long[] counts = SiteSync.countFilesAndBytes(new File(dst, "site"));
            assertEquals(3, counts[0]);   // index.html、a.js、b.js
            assertEquals("new-index".length() + "same".length() + "changed".length(), counts[1]);
        } finally {
            VersionManager.deleteRecursive(base);
        }
    }
}
