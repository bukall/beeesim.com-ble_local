package com.beeesim.ble;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** BleBridge 的页面代次隔离（DocGate），按两种内核的回调顺序逐步模拟。 */
public class DocGateTest {
    @Test public void boundOnlyRises() {
        DocGate g = new DocGate();
        assertTrue(g.admits(0));
        assertTrue(g.raise(3));
        assertFalse(g.raise(2));
        assertFalse(g.raise(3));   // 同一个序号只清理一次
        assertEquals(3, g.min());
        assertFalse(g.admits(2));
        assertTrue(g.admits(3));
        assertTrue(g.admits(4));
    }

    @Test public void newKernelHelloArrivesBeforeOnPageStarted() {
        // 正在显示文档 5；刷新返回了文档 6，提交后新文档的 hello 先到，onPageStarted 后到
        DocGate g = new DocGate();
        g.raise(5);
        assertTrue(g.raise(6));                                    // hello：在这里清理文档 5 的资源
        assertFalse(g.admits(5));                                  // 文档 5 还在排队的调用被拒绝
        assertFalse(g.raise(DocGate.pageStartTarget(6, 6)));       // onPageStarted：新文档已报到，不再清理一次
        assertTrue(g.admits(6));                                   // 新文档最早的调用不受影响
    }

    @Test public void oldKernelOnPageStartedAtNavigationStart() {
        // 旧内核在导航开始时就触发 onPageStarted，新首页还没返回
        DocGate g = new DocGate();
        g.raise(5);
        assertFalse(g.raise(DocGate.pageStartTarget(5, 5)));       // 同一 URL 刷新：旧文档此时还在，不提前作废
        assertTrue(g.admits(5));
        assertTrue(g.raise(6));                                    // 新文档报到时才清理
        assertFalse(g.admits(5));
    }

    @Test public void pageWithoutBridgeInvalidatesEverything() {
        // 新页面是 404 / 直接打开的图片 / 错误页：没有 bridge.js，不会报到
        DocGate g = new DocGate();
        g.raise(5);
        assertTrue(g.raise(DocGate.pageStartTarget(-1, 5)));
        assertFalse(g.admits(5));
        assertTrue(g.admits(6));                                   // 之后真正返回的下一个首页
    }
}
