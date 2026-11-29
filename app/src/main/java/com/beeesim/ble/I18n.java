package com.beeesim.ble;

import java.util.Locale;

/** Chinese / English texts of the native side (same rule as MainActivity / BleBridge t(zh, en)). */
final class I18n {
    private I18n() { }

    static boolean zh() { return Locale.getDefault().getLanguage().startsWith("zh"); }

    static String t(String zhText, String en) { return zh() ? zhText : en; }
}
