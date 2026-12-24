package com.lisa.watchprobe;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.net.HttpURLConnection;
import java.net.URL;

// HTTP 回退通道选路（BLE 已连接时不走这里，见 CollectService / BleServer）：
// 在家优先局域网（快、省电），外面走公网 HTTPS 地址。
// 策略：永远先探局域网，失败再探公网；结果缓存 5 分钟，避免每 20 秒轮询都探活。
// 广播设置的 baseUrlOverride 存在时只用它（调试用，见 AlarmReceiver）。
public final class Net {
    private static final String TAG = "LisaWatch";
    private static final long CACHE_MS = 5 * 60 * 1000L;
    private static String cachedBase = null;
    private static long cachedAt = 0;

    private Net() {}

    public static synchronized String baseUrl(Context ctx) {
        String override = Store.prefs(ctx).getString("baseUrlOverride", null);
        if (override != null && override.length() > 0) return override;

        long now = System.currentTimeMillis();
        if (cachedBase != null && now - cachedAt < CACHE_MS) return cachedBase;

        String lan = Config.LAN_BASE;
        String pub = Config.PUBLIC_BASE;
        SharedPreferences p = Store.prefs(ctx);
        String lastGood = p.getString("lastGoodBase", lan);
        // 永远先试局域网：公网一旦成功会被 lastGood 粘住，之后在家也绕公网（慢、易超时）
        String[] order = new String[]{lan, pub};
        for (String base : order) {
            if (probe(base)) {
                cachedBase = base;
                cachedAt = now;
                p.edit().putString("lastGoodBase", base).apply();
                Log.i(TAG, "net base selected " + base);
                return base;
            }
        }
        // 两条都不通：返回上次成功的，让调用方失败后走自己的重试/排队逻辑；
        // 不写缓存，下次调用重新探活。
        Log.i(TAG, "net probe both failed, fallback lastGood=" + lastGood);
        return lastGood;
    }

    // 请求失败时调用，清掉缓存以便下次重新选路
    public static synchronized void invalidate() {
        cachedBase = null;
        cachedAt = 0;
    }

    private static boolean probe(String base) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(base + "/health").openConnection();
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            conn.setRequestMethod("GET");
            int code = conn.getResponseCode();
            return code >= 200 && code < 300;
        } catch (Exception e) {
            Log.i(TAG, "net probe fail " + base + ": " + e.getMessage());
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
