package com.lisa.watchprobe;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

// Lisa手表界面：第一页圆形按住说话按钮 + 状态胶囊，左滑第二页消息历史卡片。
// 通用安卓手表（API 27+ 标准 Android），按圆屏适配：内容留安全边距避开圆角裁切。
// 回复接收/朗读由 CollectService 负责，本界面只管录音与历史展示。
public class MainActivity extends Activity {
    private static final String TAG = "LisaWatch";
    private CircleButton btn;
    private TextView tvStatus;
    private LinearLayout historyList;
    private LinearLayout dots;
    private HorizontalScrollView pager;
    private int pageW;
    private android.media.MediaRecorder recorder;
    private java.io.File recFile;
    private long recStartMs;
    private final Handler ui = new Handler();
    private boolean autoMode; // 按键唤起自动录音：点按钮结束发送
    private boolean clearArmed; // 清空历史两段确认：第一次点变“确认清空？”

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (recorder != null) {
                btn.setRecSeconds((System.currentTimeMillis() - recStartMs) / 1000);
                ui.postDelayed(this, 250);
            }
        }
    };

    // 圆形按钮：深色底上的一颗渐变球——常态靛蓝→青渐变 + 高光 + 描边光环，
    // 按下/录音时变红橙渐变、放大并扩散波纹，秒数显示在麦克风下方。
    private class CircleButton extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        boolean recording;
        private long recSec;
        private float ripple;

        CircleButton(Context c) { super(c); }

        void setRecording(boolean r) {
            recording = r;
            recSec = 0;
            ripple = 0;
            invalidate();
            if (r) post(rippleRun);
        }

        void setRecSeconds(long s) {
            if (s != recSec) { recSec = s; invalidate(); }
        }

        private final Runnable rippleRun = new Runnable() {
            @Override public void run() {
                if (!recording) return;
                ripple += 0.035f;
                if (ripple > 1f) ripple = 0f;
                invalidate();
                postDelayed(this, 50);
            }
        };

        @Override
        protected void onDraw(Canvas cv) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            float base = Math.min(getWidth(), getHeight()) / 2f;
            float r = base * (recording ? 0.84f : 0.78f);

            // 录音波纹：两圈错相位扩散
            if (recording) {
                for (int i = 0; i < 2; i++) {
                    float ph = (ripple + i * 0.5f) % 1f;
                    p.setShader(null);
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeWidth(base * 0.035f);
                    p.setColor(Color.argb((int) (150 * (1 - ph)), 255, 90, 70));
                    cv.drawCircle(cx, cy, r + (base - r) * ph, p);
                }
            }

            // 投影
            p.setShader(null);
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.argb(140, 0, 0, 0));
            cv.drawCircle(cx, cy + base * 0.05f, r, p);

            // 球体径向渐变（高光偏左上）
            int[] colors = recording
                    ? new int[]{Color.rgb(255, 140, 90), Color.rgb(225, 45, 45), Color.rgb(140, 18, 30)}
                    : new int[]{Color.rgb(94, 234, 212), Color.rgb(56, 130, 246), Color.rgb(67, 56, 202)};
            p.setShader(new android.graphics.RadialGradient(
                    cx - r * 0.35f, cy - r * 0.4f, r * 1.55f,
                    colors, new float[]{0f, 0.55f, 1f},
                    android.graphics.Shader.TileMode.CLAMP));
            cv.drawCircle(cx, cy, r, p);
            p.setShader(null);

            // 外描边光环 + 内细描边
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(base * 0.028f);
            p.setColor(recording ? Color.argb(220, 255, 170, 150)
                    : Color.argb(200, 147, 197, 253));
            cv.drawCircle(cx, cy, r - base * 0.014f, p);
            p.setStrokeWidth(base * 0.012f);
            p.setColor(Color.argb(90, 255, 255, 255));
            cv.drawCircle(cx, cy, r * 0.92f, p);

            // 高光斑
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.argb(70, 255, 255, 255));
            cv.drawOval(cx - r * 0.55f, cy - r * 0.82f, cx + r * 0.05f, cy - r * 0.45f, p);

            // 麦克风图形
            float mw = r * 0.32f, mh = r * 0.5f;
            float mx = cx - mw / 2, my = cy - r * 0.55f;
            p.setColor(Color.WHITE);
            cv.drawRoundRect(mx, my, mx + mw, my + mh, mw / 2, mw / 2, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(r * 0.07f);
            p.setStrokeCap(Paint.Cap.ROUND);
            float arcR = r * 0.33f;
            cv.drawArc(cx - arcR, my + mh - arcR, cx + arcR, my + mh + arcR,
                    0, 180, false, p);
            cv.drawLine(cx, my + mh + arcR, cx, my + mh + arcR + r * 0.16f, p);

            // 文案
            p.setStyle(Paint.Style.FILL);
            p.setTextAlign(Paint.Align.CENTER);
            p.setFakeBoldText(true);
            p.setTextSize(r * 0.27f);
            p.setShadowLayer(r * 0.04f, 0, r * 0.02f, Color.argb(160, 0, 0, 0));
            cv.drawText(recording ? (recSec + " 秒") : "按住说话", cx, cy + r * 0.74f, p);
            p.clearShadowLayer();
            p.setFakeBoldText(false);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        pageW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        int dia = (int) (Math.min(pageW, screenH) * 0.62f);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackground(makeBg());
        root.setLayoutParams(new LinearLayout.LayoutParams(pageW,
                LinearLayout.LayoutParams.MATCH_PARENT));
        btn = new CircleButton(this);
        btn.setLayoutParams(new LinearLayout.LayoutParams(dia, dia));
        btn.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent ev) {
                if (ev.getAction() == MotionEvent.ACTION_DOWN) {
                    v.getParent().requestDisallowInterceptTouchEvent(true);
                    if (autoMode && recorder != null) {
                        autoMode = false;
                        stopRecord();
                    } else {
                        startRecord();
                    }
                } else if ((ev.getAction() == MotionEvent.ACTION_UP
                        || ev.getAction() == MotionEvent.ACTION_CANCEL)
                        && !autoMode) {
                    stopRecord();
                }
                return true;
            }
        });
        root.addView(btn);
        tvStatus = new TextView(this);
        tvStatus.setText("");
        tvStatus.setTextSize(13);
        tvStatus.setTextColor(Color.rgb(199, 210, 254));
        tvStatus.setGravity(Gravity.CENTER);
        tvStatus.setPadding(28, 10, 28, 10);
        tvStatus.setBackground(makePill());
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        statusLp.topMargin = (int) (screenH * 0.035f);
        tvStatus.setLayoutParams(statusLp);
        root.addView(tvStatus);

        // 第二页：消息历史（Lisa 回复的文字，新的在上，可上下滚动）
        LinearLayout page2 = new LinearLayout(this);
        page2.setOrientation(LinearLayout.VERTICAL);
        page2.setBackground(makeBg());
        // 圆屏安全区：左右各留屏宽 13%、顶部 10%，避免被圆角裁切
        int padH = (int) (pageW * 0.13f);
        page2.setPadding(padH, (int) (screenH * 0.10f), padH, (int) (screenH * 0.14f));
        TextView histTitle = new TextView(this);
        histTitle.setText("消息历史");
        histTitle.setTextSize(16);
        histTitle.getPaint().setFakeBoldText(true);
        histTitle.setTextColor(Color.rgb(94, 234, 212));
        histTitle.setGravity(Gravity.CENTER);
        histTitle.setPadding(0, 0, 0, 16);
        page2.addView(histTitle);
        historyList = new LinearLayout(this);
        historyList.setOrientation(LinearLayout.VERTICAL);
        page2.addView(historyList);
        ScrollView page2Scroll = new ScrollView(this);
        page2Scroll.setBackground(makeBg());
        page2Scroll.setLayoutParams(new LinearLayout.LayoutParams(pageW,
                LinearLayout.LayoutParams.MATCH_PARENT));
        page2Scroll.addView(page2);

        LinearLayout pages = new LinearLayout(this);
        pages.setOrientation(LinearLayout.HORIZONTAL);
        pages.addView(root);
        pages.addView(page2Scroll);
        pager = new HorizontalScrollView(this);
        pager.setHorizontalScrollBarEnabled(false);
        pager.setOverScrollMode(android.view.View.OVER_SCROLL_NEVER);
        pager.setBackground(makeBg());
        pager.addView(pages);
        pager.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent ev) {
                if (ev.getAction() == MotionEvent.ACTION_UP
                        || ev.getAction() == MotionEvent.ACTION_CANCEL) {
                    ui.postDelayed(snapRun, 60);
                }
                return false;
            }
        });
        android.widget.FrameLayout frame = new android.widget.FrameLayout(this);
        frame.setBackground(makeBg());
        frame.addView(pager);
        dots = new LinearLayout(this);
        dots.setOrientation(LinearLayout.HORIZONTAL);
        dots.setGravity(Gravity.CENTER);
        android.widget.FrameLayout.LayoutParams dotsLp =
                new android.widget.FrameLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        dotsLp.bottomMargin = (int) (screenH * 0.045f);
        dots.setLayoutParams(dotsLp);
        frame.addView(dots);
        updateDots(0);
        setContentView(frame);
        refreshHistory();

        // 麦克风 + 定位（API 27 旧模型下蓝牙功能需要，应用本身不定位）
        java.util.List<String> need = new java.util.ArrayList<String>();
        if (checkSelfPermission("android.permission.RECORD_AUDIO") != 0) {
            need.add("android.permission.RECORD_AUDIO");
        }
        if (checkSelfPermission("android.permission.ACCESS_FINE_LOCATION") != 0) {
            need.add("android.permission.ACCESS_FINE_LOCATION");
        }
        if (!need.isEmpty()) {
            requestPermissions(need.toArray(new String[0]), 1);
        }
        startSvc(null);
        handleAutoRecord(getIntent());
    }

    // 深蓝黑径向渐变背景（中心微亮，边缘沉下去，衬托按钮）
    private android.graphics.drawable.GradientDrawable makeBg() {
        android.graphics.drawable.GradientDrawable g =
                new android.graphics.drawable.GradientDrawable();
        g.setGradientType(android.graphics.drawable.GradientDrawable.RADIAL_GRADIENT);
        g.setGradientRadius(pageW * 0.85f);
        g.setColors(new int[]{Color.rgb(17, 24, 44), Color.rgb(4, 6, 12)});
        return g;
    }

    private android.graphics.drawable.GradientDrawable makePill() {
        android.graphics.drawable.GradientDrawable g =
                new android.graphics.drawable.GradientDrawable();
        g.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
        g.setCornerRadius(999f);
        g.setColor(Color.argb(200, 22, 30, 52));
        g.setStroke(2, Color.rgb(51, 65, 105));
        return g;
    }

    private android.graphics.drawable.GradientDrawable makeCard() {
        android.graphics.drawable.GradientDrawable g =
                new android.graphics.drawable.GradientDrawable();
        g.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
        g.setCornerRadius(28f);
        g.setColor(Color.argb(220, 18, 25, 44));
        g.setStroke(2, Color.rgb(38, 50, 80));
        return g;
    }

    private void updateDots(int page) {
        if (dots == null) return;
        dots.removeAllViews();
        for (int i = 0; i < 2; i++) {
            View dot = new View(this);
            int size = i == page ? 16 : 11;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
            lp.leftMargin = 7;
            lp.rightMargin = 7;
            dot.setLayoutParams(lp);
            android.graphics.drawable.GradientDrawable g =
                    new android.graphics.drawable.GradientDrawable();
            g.setShape(android.graphics.drawable.GradientDrawable.OVAL);
            g.setColor(i == page ? Color.rgb(94, 234, 212) : Color.rgb(71, 85, 115));
            dot.setBackground(g);
            dots.addView(dot);
        }
    }

    private final Runnable snapRun = new Runnable() {
        @Override public void run() {
            int page = pager.getScrollX() > pageW / 2 ? 1 : 0;
            pager.smoothScrollTo(page * pageW, 0);
            updateDots(page);
            if (page == 1) refreshHistory();
        }
    };

    @Override
    protected void onResume() {
        super.onResume();
        refreshHistory();
        if (recorder == null && tvStatus != null) {
            tvStatus.setText(CollectService.bleReadyForUi
                    ? "蓝牙已连接" : "蓝牙未连接（走 WiFi）");
        }
    }

    private void refreshHistory() {
        if (historyList == null) return;
        historyList.removeAllViews();
        java.util.List<String> lines = Store.historyLines(this);
        if (lines.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("还没有消息");
            empty.setTextSize(14);
            empty.setTextColor(Color.rgb(120, 130, 150));
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, 40, 0, 0);
            historyList.addView(empty);
            return;
        }
        // 清空全部：两段确认防误触；单条长按卡片删除
        TextView clear = new TextView(this);
        clear.setText(clearArmed ? "确认清空全部？" : "清空全部");
        clear.setTextSize(13);
        clear.setTextColor(clearArmed
                ? Color.rgb(248, 113, 113) : Color.rgb(120, 130, 150));
        clear.setGravity(Gravity.CENTER);
        clear.setPadding(0, 4, 0, 18);
        clear.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!clearArmed) {
                    clearArmed = true;
                    refreshHistory();
                    ui.postDelayed(new Runnable() {
                        @Override public void run() {
                            if (clearArmed) { clearArmed = false; refreshHistory(); }
                        }
                    }, 4000);
                } else {
                    clearArmed = false;
                    Store.clearHistory(MainActivity.this);
                    refreshHistory();
                }
            }
        });
        historyList.addView(clear);
        java.text.SimpleDateFormat fmt =
                new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US);
        for (final String line : lines) {
            String[] parts = line.split("\t", 2);
            String when = "";
            String text = line;
            if (parts.length == 2) {
                try { when = fmt.format(new java.util.Date(Long.parseLong(parts[0]))); }
                catch (Exception ignored) {}
                text = parts[1];
            }
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(makeCard());
            card.setPadding(26, 18, 26, 20);
            LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            cardLp.bottomMargin = 14;
            card.setLayoutParams(cardLp);
            TextView time = new TextView(this);
            time.setText(when);
            time.setTextSize(11);
            time.setTextColor(Color.rgb(94, 234, 212));
            time.setPadding(0, 0, 0, 6);
            card.addView(time);
            TextView body = new TextView(this);
            body.setText(text);
            body.setTextSize(15);
            body.setLineSpacing(0, 1.25f);
            body.setTextColor(Color.rgb(241, 245, 249));
            card.addView(body);
            card.setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) {
                    Store.deleteHistoryLine(MainActivity.this, line);
                    refreshHistory();
                    return true;
                }
            });
            historyList.addView(card);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleAutoRecord(intent);
    }

    // 按键唤起：打开即录，点圆形按钮结束发送
    private void handleAutoRecord(Intent intent) {
        if (intent == null) return;
        String auto = intent.getStringExtra("auto_record");
        if (auto != null) {
            Log.i(TAG, "auto_record=" + auto);
            if (pager != null) pager.scrollTo(0, 0);
            autoMode = true;
            startRecord();
            if (recorder != null) tvStatus.setText("录音中，说完点按钮发送");
            else autoMode = false;
        }
    }

    // 按住录音：只有按键才录（隐私：不做常开聆听）
    private void startRecord() {
        if (recorder != null) return;
        try {
            // 临时名录制（.part 不进上传队列扫描），stop/release 收尾完成
            // 并校验 moov 后才改名 .m4a 入队，防止 finalize 前被上传截断。
            recFile = new java.io.File(CollectService.voiceQueueDir(this),
                    System.currentTimeMillis() + "-voice.m4a.part");
            recorder = new android.media.MediaRecorder();
            recorder.setAudioSource(android.media.MediaRecorder.AudioSource.MIC);
            recorder.setOutputFormat(android.media.MediaRecorder.OutputFormat.MPEG_4);
            recorder.setAudioEncoder(android.media.MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioSamplingRate(16000);
            recorder.setAudioChannels(1);
            recorder.setAudioEncodingBitRate(32000);
            recorder.setOutputFile(recFile.getAbsolutePath());
            recorder.prepare();
            recorder.start();
            recStartMs = System.currentTimeMillis();
            btn.setRecording(true);
            tvStatus.setText("松手发送");
            ui.post(tick);
            Log.i(TAG, "record start");
        } catch (Exception e) {
            Log.e(TAG, "record start fail: " + e);
            tvStatus.setText("录音失败，检查麦克风权限");
            if (recFile != null) recFile.delete();
            recFile = null;
            recorder = null;
            autoMode = false;
        }
    }

    private void stopRecord() {
        if (recorder == null) return;
        ui.removeCallbacks(tick);
        btn.setRecording(false);
        boolean ok = false;
        try {
            recorder.stop(); // 同步收尾：写 moov 后才返回
            ok = true;
        } catch (Exception e) {
            Log.e(TAG, "record stop fail: " + e);
        } finally {
            try { recorder.release(); } catch (Exception ignored) {}
            recorder = null;
        }
        // release 完成、文件落盘后再校验改名入队
        if (ok && recFile != null && recFile.length() >= 1000
                && CollectService.hasMoov(recFile)) {
            String name = recFile.getName();
            java.io.File queued = new java.io.File(recFile.getParentFile(),
                    name.substring(0, name.length() - ".part".length()));
            if (recFile.renameTo(queued)) {
                Log.i(TAG, "record stop bytes=" + queued.length()
                        + " queued=" + queued.getName());
                tvStatus.setText("已发送，Lisa 会回你");
            } else {
                Log.e(TAG, "record rename fail " + name);
                tvStatus.setText("发送失败，再说一次");
            }
        } else {
            Log.e(TAG, "record invalid, delete "
                    + (recFile == null ? "null" : recFile.getName()
                    + " bytes=" + recFile.length()));
            if (recFile != null) recFile.delete();
            tvStatus.setText("太短了，再说一次");
        }
        recFile = null;
        startSvc(CollectService.ACTION_UPLOAD_VOICE);
    }

    private void startSvc(String action) {
        Intent s = new Intent(this, CollectService.class);
        if (action != null) s.setAction(action);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(s);
        else startService(s);
    }
}
