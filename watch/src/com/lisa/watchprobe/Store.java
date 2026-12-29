package com.lisa.watchprobe;

import android.content.Context;
import android.content.SharedPreferences;

// 极简化后只保留 SharedPreferences 入口（Net 选路/地址覆盖用）。
// 心率/步数数据存储已于 2026-12-24 按用户决定去掉。
public final class Store {
    private Store() {}

    public static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences("lisawatch", Context.MODE_PRIVATE);
    }

    // ---- 消息历史：只存 Lisa 回复的文字，最多 50 条，新的在前 ----
    // 存储格式：每行 "tsMs\t文字"（文字里的换行/制表符已替换为空格）
    public static synchronized void addHistory(Context ctx, long ts, String text) {
        if (text == null) return;
        text = text.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ').trim();
        if (text.length() == 0) return;
        java.util.List<String> lines = historyLines(ctx);
        // 同一分钟内相同文字不重复存（重发/补 ack 场景）
        if (!lines.isEmpty()) {
            String[] first = lines.get(0).split("\t", 2);
            if (first.length == 2 && first[1].equals(text)
                    && ts - Long.parseLong(first[0]) < 120000) return;
        }
        lines.add(0, ts + "\t" + text);
        while (lines.size() > 50) lines.remove(lines.size() - 1);
        StringBuilder sb = new StringBuilder();
        for (String l : lines) sb.append(l).append('\n');
        prefs(ctx).edit().putString("history", sb.toString()).apply();
    }

    public static synchronized void clearHistory(Context ctx) {
        prefs(ctx).edit().remove("history").remove("ownHistory").apply();
    }

    // ---- 自己的话（常用短语等，聊天气泡靠右）：格式同 history ----
    public static synchronized void addOwnHistory(Context ctx, long ts, String text) {
        if (text == null) return;
        text = text.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ').trim();
        if (text.length() == 0) return;
        java.util.List<String> lines = ownHistoryLines(ctx);
        lines.add(0, ts + "\t" + text);
        while (lines.size() > 50) lines.remove(lines.size() - 1);
        StringBuilder sb = new StringBuilder();
        for (String l : lines) sb.append(l).append('\n');
        prefs(ctx).edit().putString("ownHistory", sb.toString()).apply();
    }

    public static java.util.List<String> ownHistoryLines(Context ctx) {
        java.util.List<String> out = new java.util.ArrayList<String>();
        String h = prefs(ctx).getString("ownHistory", "");
        if (h != null && h.length() > 0) {
            for (String l : h.split("\n")) if (l.trim().length() > 0) out.add(l);
        }
        return out;
    }

    public static synchronized void deleteHistoryLine(Context ctx, String line) {
        java.util.List<String> lines = historyLines(ctx);
        if (lines.remove(line)) {
            StringBuilder sb = new StringBuilder();
            for (String l : lines) sb.append(l).append('\n');
            prefs(ctx).edit().putString("history", sb.toString()).apply();
            return;
        }
        java.util.List<String> own = ownHistoryLines(ctx);
        if (own.remove(line)) {
            StringBuilder sb = new StringBuilder();
            for (String l : own) sb.append(l).append('\n');
            prefs(ctx).edit().putString("ownHistory", sb.toString()).apply();
        }
    }

    public static java.util.List<String> historyLines(Context ctx) {
        java.util.List<String> out = new java.util.ArrayList<String>();
        String h = prefs(ctx).getString("history", "");
        if (h != null && h.length() > 0) {
            for (String l : h.split("\n")) if (l.trim().length() > 0) out.add(l);
        }
        return out;
    }
}
