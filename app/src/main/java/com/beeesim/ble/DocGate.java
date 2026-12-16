package com.beeesim.ble;

/**
 * 页面代次闸门（纯 Java，供 BleBridge 使用，便于 JVM 单测）。
 * 每个桥接调用带着发出它的文档序号（见 LocalAssetServer.tokenFor）；闸门记着“当前有效的最小序号”，
 * 只升不降。序号小于下限的调用属于已经离开的文档，执行前一律拒绝。
 */
final class DocGate {
    private int min = 0;

    /** 把下限提到 doc；确实提高了才返回 true（调用方据此清理更早文档留下的资源，只清理一次） */
    synchronized boolean raise(int doc) {
        if (doc <= min) return false;
        min = doc;
        return true;
    }

    /** 序号为 doc 的文档仍是当前文档（或更新的文档）时返回 true */
    synchronized boolean admits(int doc) { return doc >= min; }

    synchronized int min() { return min; }

    /**
     * onPageStarted(url) 时应有的下限：url 是返回过首页的文档 → 该文档的序号；否则（404、直接打开的图片、
     * 错误页、外站页面——这些页面没有 bridge.js，不会自己报到）→ 比所有已返回的序号都大，让所有旧文档失效。
     */
    static int pageStartTarget(int servedDoc, int lastDoc) { return servedDoc >= 0 ? servedDoc : lastDoc + 1; }
}
