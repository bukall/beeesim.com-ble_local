package com.beeesim.ble;

import java.util.Locale;

/** 原生端的中文 / 英文文本（规则与 MainActivity / BleBridge 的 t(zh, en) 相同）。 */
final class I18n {
    private I18n() { }

    static boolean zh() { return Locale.getDefault().getLanguage().startsWith("zh"); }

    static String t(String zhText, String en) { return zh() ? zhText : en; }
}
