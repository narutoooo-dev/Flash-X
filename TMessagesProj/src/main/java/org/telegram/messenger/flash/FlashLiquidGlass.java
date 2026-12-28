package org.telegram.messenger.flash;

import android.content.SharedPreferences;
import android.os.Build;

import org.telegram.messenger.LiteMode;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.utils.glass.GlassEngine;

/** Per-account Liquid Glass preference; device performance caps intensity. */
public final class FlashLiquidGlass {
    private FlashLiquidGlass() {}

    private static SharedPreferences prefs() {
        return MessagesController.getGlobalMainSettings();
    }
    private static String key(int account, String suffix) {
        return "flash_liquid_glass_" + account + "_" + suffix;
    }
    public static boolean isEnabled(int account) {
        SharedPreferences p = prefs();
        if (p != null && p.contains(key(account, "enabled"))) {
            return p.getBoolean(key(account, "enabled"), false);
        }
        return LiteMode.isEnabled(LiteMode.FLAG_LIQUID_GLASS);
    }
    public static float maxIntensity() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return 0f;
        int perf = SharedConfig.getDevicePerformanceClass();
        if (perf == SharedConfig.PERFORMANCE_CLASS_LOW) return 0.65f;
        if (perf == SharedConfig.PERFORMANCE_CLASS_AVERAGE) return 0.85f;
        return 1f;
    }
    /** User-selected degree, full 0..1 range so the slider and preview always move visibly. */
    public static float intensity(int account) {
        SharedPreferences p = prefs();
        float value = p == null ? 0.55f : p.getFloat(key(account, "intensity"), 0.55f);
        return Math.max(0f, Math.min(1f, value));
    }
    /** Degree actually fed to the glass engine, capped only for device performance. */
    public static float effectiveIntensity(int account) {
        return Math.min(maxIntensity(), intensity(account));
    }
    public static void setEnabled(int account, boolean enabled) {
        SharedPreferences p = prefs();
        if (p != null) p.edit().putBoolean(key(account, "enabled"), enabled).apply();
        apply(account);
    }
    public static void setIntensity(int account, float value) {
        float capped = Math.max(0f, Math.min(1f, value));
        SharedPreferences p = prefs();
        if (p != null) p.edit().putFloat(key(account, "intensity"), capped).apply();
        GlassEngine.getCurrentGlassSettings();
    }
    public static void apply(int account) {
        boolean enabled = isEnabled(account) && maxIntensity() > 0f;
        LiteMode.toggleFlag(LiteMode.FLAG_LIQUID_GLASS, enabled);
        if (enabled) LiteMode.toggleFlag(LiteMode.FLAG_CHAT_BLUR, true);
        GlassEngine.getCurrentGlassSettings();
    }
    public static int accentColor(int account) {
        SharedPreferences p = prefs();
        return p == null ? 0xFF7C4DFF : p.getInt(key(account, "accent"), 0xFF7C4DFF);
    }
    public static void setAccentColor(int account, int color) {
        SharedPreferences p = prefs();
        if (p != null) p.edit().putInt(key(account, "accent"), color).apply();
    }
    public static void applySelected() {
        apply(UserConfig.selectedAccount);
    }
}

