package io.github.spingday97.xingzhizc;

import android.content.Context;
import android.content.SharedPreferences;

public final class XingzhiConfig {
    private static final String PREF_NAME = "xingzhi_zc_prefs";
    public static final String KEY_ZERO_COPY = "zero_copy_enabled";
    public static final String KEY_CAPTURE_2K = "capture_2k_enabled";
    public static final String KEY_ENHANCE = "enhance_enabled";
    public static final String KEY_UID = "xingzhi_uid";

    private static volatile boolean sZeroCopy = true;
    private static volatile boolean sCapture2k = false;
    private static volatile boolean sEnhance = false;
    private static volatile String sUid = "";

    private XingzhiConfig() {}

    public static void init(Context ctx) {
        if (ctx == null) return;
        SharedPreferences sp = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        sZeroCopy = sp.getBoolean(KEY_ZERO_COPY, true);
        sCapture2k = sp.getBoolean(KEY_CAPTURE_2K, false);
        sEnhance = sp.getBoolean(KEY_ENHANCE, false);
        sUid = sp.getString(KEY_UID, "");
    }

    public static boolean isZeroCopyEnabled() { return sZeroCopy; }
    public static boolean isCapture2kEnabled() { return sCapture2k; }
    public static boolean isEnhanceEnabled() { return sEnhance; }

    public static void setZeroCopyEnabled(Context ctx, boolean v) {
        sZeroCopy = v;
        if (ctx != null) ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_ZERO_COPY, v).apply();
    }

    public static void setCapture2kEnabled(Context ctx, boolean v) {
        sCapture2k = v;
        if (ctx != null) ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_CAPTURE_2K, v).apply();
    }

    public static void setEnhanceEnabled(Context ctx, boolean v) {
        sEnhance = v;
        if (ctx != null) ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENHANCE, v).apply();
    }

    public static String getUid(Context ctx) {
        if (sUid != null && !sUid.isEmpty()) return sUid;
        if (ctx != null) {
            sUid = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getString(KEY_UID, "");
        }
        return sUid != null ? sUid : "";
    }

    public static void setUid(Context ctx, String uid) {
        sUid = uid != null ? uid : "";
        if (ctx != null) ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit().putString(KEY_UID, sUid).apply();
    }

    public static String getScriptRaw(Context ctx) {
        if (ctx == null) return "";
        return ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getString("xingzhi_script_raw", "");
    }

    public static void setScriptRaw(Context ctx, String raw) {
        if (ctx == null) return;
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit().putString("xingzhi_script_raw", raw != null ? raw : "").apply();
    }
}
