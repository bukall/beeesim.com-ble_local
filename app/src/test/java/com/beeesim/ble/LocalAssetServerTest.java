package com.beeesim.ble;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** 页面令牌 `<密钥>.<文档序号>` 的解析（BleBridge 的页面代次隔离依赖它）。 */
public class LocalAssetServerTest {
    @Test public void validTokenYieldsItsDocument() {
        assertEquals(0, LocalAssetServer.tokenDoc(LocalAssetServer.tokenFor(0)));
        assertEquals(7, LocalAssetServer.tokenDoc(LocalAssetServer.tokenFor(7)));
        assertEquals(Integer.MAX_VALUE, LocalAssetServer.tokenDoc(LocalAssetServer.tokenFor(Integer.MAX_VALUE)));
    }

    @Test public void servedDocumentsAreLookedUpByUrl() {
        LocalAssetServer.rememberServed("https://beeesim.com/ble/#x", 4);
        LocalAssetServer.rememberServed("https://beeesim.com/ble/Personal", 5);
        LocalAssetServer.rememberServed("https://beeesim.com/ble/", 6);   // 同一 URL 再次返回：记最新的
        assertEquals(6, LocalAssetServer.servedDoc("https://beeesim.com/ble/"));
        assertEquals(6, LocalAssetServer.servedDoc("https://beeesim.com/ble/#y"));   // 片段不算
        assertEquals(5, LocalAssetServer.servedDoc("https://beeesim.com/ble/Personal"));
        assertEquals(-1, LocalAssetServer.servedDoc("https://beeesim.com/ble/x.png"));
        assertEquals(-1, LocalAssetServer.servedDoc(null));
        for (int i = 0; i < 40; i++) LocalAssetServer.rememberServed("https://beeesim.com/ble/p" + i, 100 + i);
        assertEquals(-1, LocalAssetServer.servedDoc("https://beeesim.com/ble/Personal"));   // 只保留最近的
        assertEquals(139, LocalAssetServer.servedDoc("https://beeesim.com/ble/p39"));
    }

    @Test public void pageStartTargetNeverOvershootsTheDocumentBeingServed() {
        // forget 之后、登记之前送达的 onPageStarted：下限最多提到即将分配的那个序号，不会更高
        String url = "https://beeesim.com/ble/atomic";
        LocalAssetServer.forgetServed(url);
        int before = LocalAssetServer.pageStartTarget(url);
        int doc = LocalAssetServer.newDocFor(url);
        assertEquals(LocalAssetServer.lastDoc(), doc);
        org.junit.Assert.assertTrue("target " + before + " > next doc " + doc, before <= doc);
        assertEquals(doc, LocalAssetServer.pageStartTarget(url));       // 登记之后：正好是该文档
        assertEquals(doc, LocalAssetServer.servedDoc(url));
    }

    @Test public void mainFrameRequestForgetsTheOldRecord() {
        // 同一 URL 这次没有返回首页（404 等）：旧序号不能再被 onPageStarted 查到
        LocalAssetServer.rememberServed("https://beeesim.com/ble/again", 8);
        LocalAssetServer.forgetServed("https://beeesim.com/ble/again#frag");
        assertEquals(-1, LocalAssetServer.servedDoc("https://beeesim.com/ble/again"));
        LocalAssetServer.rememberServed("https://beeesim.com/ble/again", 9);   // 真的返回首页时重新登记
        assertEquals(9, LocalAssetServer.servedDoc("https://beeesim.com/ble/again"));
    }

    @Test public void documentEndScriptIsNotInsertedInsideInlineScript() {
        String html = "<html><body><script>var s = '</BODY>';</script><p>x</p></BODY></html>";
        assertEquals(html.lastIndexOf("</BODY>"), LocalAssetServer.lastBodyClose(html));
        assertEquals(-1, LocalAssetServer.lastBodyClose("<html><body><script>var s = '</body>';</script>"));
    }

    @Test public void malformedOrForeignTokensAreRejected() {
        String good = LocalAssetServer.tokenFor(3);
        String key = good.substring(0, good.lastIndexOf('.'));
        String tampered = (key.charAt(0) == 'a' ? 'b' : 'a') + key.substring(1);
        for (String bad : new String[]{null, "", ".", "3", key, key + ".", key + ".abc", key + ".-1", key + ".1.2",
                key + ".99999999999", key + ". 3", "." + 3, tampered + ".3", key + "x.3", key.substring(1) + ".3"})
            assertEquals(String.valueOf(bad), -1, LocalAssetServer.tokenDoc(bad));
    }
}
