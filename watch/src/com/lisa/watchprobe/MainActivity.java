package com.lisa.watchprobe;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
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

// Lisa手表界面 v3.0.0：第一页全屏 Muse 默认头像 Jolly（模仿官方 Muse 手表界面：
// 大头像、右上角时间、底部电话/消息/麦克风三图标），待机呼吸、录音波纹随音量、
// 录音大号秒数计时牌、朗读可点 X/点头像打断。
// 交互不变：按住麦克风说话、左滑（或点消息图标）看历史。回复接收/朗读由
// CollectService 负责，本界面只管录音、头像动画与历史展示。
public class MainActivity extends Activity {
    private static final String TAG = "LisaWatch";
    private AvatarView avatar;
    private TextView tvStatus;
    private LinearLayout historyList;
    private LinearLayout dots;
    private HorizontalScrollView pager;
    private int pageW;
    private android.media.MediaRecorder recorder;
    private java.io.File recFile;
    private long recStartMs;
    private int recMaxAmp;
    private boolean silenceHintShown;
    private final Handler ui = new Handler();
    private boolean autoMode; // 按键唤起自动录音：点麦克风结束发送
    private boolean clearArmed; // 清空历史两段确认：第一次点变“确认清空？”
    private long lastShownVoiceResultAt; // 已显示过的语音发送结果时间戳
    private LinearLayout phrasePanel;
    private TextView chatStatus;
    private TextView chatTime;
    private ScrollView chatScroll;
    private android.widget.FrameLayout voicePage;
    private TextView voiceStatus;
    private AvatarView voiceAvatar;

    // 录音/朗读状态轮询：振幅喂给头像嘴型，静音超 2 秒轻提示（不自动结束）
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (recorder != null) {
                int amp = 0;
                try { amp = recorder.getMaxAmplitude(); } catch (Exception ignored) {}
                if (amp > recMaxAmp) recMaxAmp = amp;
                // 振幅 0..32767，对数归一化到 0..1 驱动嘴型/波纹
                float level = amp <= 0 ? 0f
                        : Math.min(1f, (float) (Math.log10(amp + 1) / 4.5));
                avatar.setRecLevel(level,
                        (System.currentTimeMillis() - recStartMs) / 1000);
                if (!silenceHintShown
                        && System.currentTimeMillis() - recStartMs > 2000
                        && recMaxAmp < 600) {
                    silenceHintShown = true;
                    tvStatus.setText("没听到声音，靠近一点说");
                }
            }
            avatar.setSpeaking(CollectService.playingReply);
            // 语音发送结果（发送中…/已送达 ✓/发送失败…/已过期丢弃）：
            // CollectService 更新后界面立刻跟上，录音中不打断录音提示
            if (recorder == null && tvStatus != null
                    && CollectService.voiceResultText != null
                    && CollectService.voiceResultAtMs > lastShownVoiceResultAt) {
                lastShownVoiceResultAt = CollectService.voiceResultAtMs;
                tvStatus.setText(CollectService.voiceResultText);
            }
            ui.postDelayed(this, 100);
        }
    };

    // 全屏头像 v2.9.3：Muse 默认头像 Jolly 图片（白底已抠透明，res/drawable-nodpi/jolly.webp），
    // 深色底全屏展示，模仿官方界面。动画轻量版：待机呼吸缩放、录音波纹随音量、
    // 朗读时轻微律动 + 点 X/点头像打断；不再在图片上叠画五官。
    private class AvatarView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bmpPaint = new Paint(Paint.ANTI_ALIAS_FLAG
                | Paint.FILTER_BITMAP_FLAG);
        private final java.util.Random rnd = new java.util.Random();
        private android.graphics.Bitmap jolly;
        boolean recording;
        private boolean speaking;
        private float level;        // 录音音量 0..1（平滑后）
        private float envelope;     // 律动包络
        private long recSec;
        private boolean animRunning;
        private long speakStartAt;
        private final long bornAt = System.currentTimeMillis();

        AvatarView(Context c) {
            super(c);
            try {
                int id = c.getResources().getIdentifier("jolly", "drawable",
                        c.getPackageName());
                if (id != 0) {
                    jolly = android.graphics.BitmapFactory.decodeResource(
                            c.getResources(), id);
                }
            } catch (Exception e) {
                Log.e(TAG, "jolly decode fail: " + e);
            }
        }

        void setRecording(boolean r) {
            recording = r;
            recSec = 0;
            level = 0;
            envelope = 0;
            invalidate();
        }

        void setRecLevel(float lv, long sec) {
            level += (lv - level) * (lv > level ? 0.6f : 0.35f);
            recSec = sec;
        }

        void setSpeaking(boolean s) {
            if (s && !speaking) speakStartAt = System.currentTimeMillis();
            speaking = s;
        }

        boolean isSpeaking() { return speaking; }

        void startAnim() {
            if (animRunning) return;
            animRunning = true;
            post(animRun);
        }

        void stopAnim() {
            animRunning = false;
            removeCallbacks(animRun);
        }

        private final Runnable animRun = new Runnable() {
            @Override public void run() {
                if (!animRunning) return;
                stepAnimation(System.currentTimeMillis());
                invalidate();
                postDelayed(this, (recording || speaking) ? 80 : 150);
            }
        };

        private void stepAnimation(long now) {
            float target = 0f;
            if (recording) {
                target = level;
            } else if (speaking) {
                double t = (now - speakStartAt) / 1000.0;
                target = (float) Math.max(0, Math.min(1,
                        0.45 + 0.35 * Math.sin(t * 11.0)
                                + 0.25 * Math.sin(t * 23.7 + 1.3)));
                if (rnd.nextInt(12) == 0) target *= 0.25f;
            }
            envelope += (target - envelope) * (target > envelope ? 0.6f : 0.35f);
        }

        @Override
        protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight();
            float cx = w / 2f;
            long now = System.currentTimeMillis();
            // 深色背景（径向微亮）
            p.setShader(new android.graphics.RadialGradient(cx, h * 0.42f, w * 0.85f,
                    new int[]{Color.rgb(23, 30, 52), Color.rgb(3, 5, 10)},
                    null, android.graphics.Shader.TileMode.CLAMP));
            p.setStyle(Paint.Style.FILL);
            cv.drawRect(0, 0, w, h, p);
            p.setShader(null);

            // 待机呼吸：4 秒周期轻微缩放+上下浮动；录音/朗读叠加律动
            double bt = (now - bornAt) / 1000.0;
            float breathe = (float) Math.sin(bt * Math.PI / 2.0);
            float scale = 1f + breathe * 0.012f + envelope * 0.025f;
            float bob = breathe * h * 0.006f;

            // 录音波纹：随音量扩散的红圈（在角色身后）
            float ringCy = h * 0.40f + bob;
            if (recording) {
                p.setStyle(Paint.Style.STROKE);
                for (int i = 0; i < 2; i++) {
                    float ph = ((now / 900f) + i * 0.5f) % 1f;
                    p.setStrokeWidth(w * 0.012f);
                    p.setColor(Color.argb((int) (170 * (1 - ph)), 255, 90, 70));
                    float rr = w * 0.36f * (1.02f + ph * (0.14f + level * 0.20f));
                    cv.drawOval(cx - rr, ringCy - rr * 0.94f,
                            cx + rr, ringCy + rr * 0.94f, p);
                }
                p.setStyle(Paint.Style.FILL);
            }

            // Jolly 大图：占屏高约 78%，脚部没入底部图标区之后
            if (jolly != null) {
                float dh = h * 0.78f * scale;
                float dw = dh * jolly.getWidth() / (float) jolly.getHeight();
                float left = cx - dw / 2f;
                float top = h * 0.035f + bob - (dh - h * 0.78f) / 2f;
                cv.drawBitmap(jolly, null,
                        new android.graphics.RectF(left, top, left + dw, top + dh),
                        bmpPaint);
            } else {
                p.setColor(Color.rgb(240, 228, 205));
                cv.drawCircle(cx, h * 0.40f, w * 0.30f, p);
            }

            // 右上角时间（模仿参考图）
            java.util.Calendar cal = java.util.Calendar.getInstance();
            String time = String.format(java.util.Locale.US, "%d:%02d",
                    cal.get(java.util.Calendar.HOUR_OF_DAY),
                    cal.get(java.util.Calendar.MINUTE));
            p.setColor(Color.WHITE);
            p.setTextAlign(Paint.Align.RIGHT);
            p.setFakeBoldText(true);
            p.setTextSize(w * 0.085f);
            p.setShadowLayer(6f, 0, 2f, Color.argb(180, 0, 0, 0));
            cv.drawText(time, w * 0.90f, h * 0.135f, p);
            p.clearShadowLayer();
            p.setFakeBoldText(false);

            // 朗读中：左上角 X 停止按钮
            if (speaking) {
                float bx = w * 0.155f, by = h * 0.115f, br = w * 0.062f;
                p.setColor(Color.argb(210, 30, 36, 52));
                cv.drawCircle(bx, by, br, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(w * 0.016f);
                p.setColor(Color.WHITE);
                float d = br * 0.45f;
                cv.drawLine(bx - d, by - d, bx + d, by + d, p);
                cv.drawLine(bx - d, by + d, bx + d, by - d, p);
                p.setStyle(Paint.Style.FILL);
            }

            drawBottomIcons(cv, w, h);
        }

        // 底部：麦克风居中大圆钮（用户反馈 v2.8 按钮太小不好按），
        // 电话/消息缩小退到两侧。麦克风直径约屏宽 1/3，热区见 onTouch。
        private void drawBottomIcons(Canvas cv, float w, float h) {
            float iy = h * 0.845f;
            float[] xs = {w * 0.20f, w * 0.80f};
            for (int i = 0; i < 2; i++) {
                p.setStyle(Paint.Style.FILL);
                p.setColor(Color.argb(190, 26, 32, 48));
                cv.drawCircle(xs[i], iy, w * 0.105f, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(w * 0.008f);
                p.setColor(Color.argb(160, 148, 180, 220));
                cv.drawCircle(xs[i], iy, w * 0.105f, p);
            }
            p.setStyle(Paint.Style.FILL);
            drawPhoneIcon(cv, xs[0], iy, w * 0.052f);
            drawChatIcon(cv, xs[1], iy, w * 0.055f);
            // 麦克风：大圆钮，录音时变红并略放大
            float mx = w * 0.5f;
            float mr = w * (recording ? 0.125f : 0.115f);
            p.setShader(new android.graphics.RadialGradient(
                    mx - mr * 0.35f, iy - mr * 0.4f, mr * 1.6f,
                    recording
                            ? new int[]{Color.rgb(255, 140, 90), Color.rgb(225, 45, 45),
                                    Color.rgb(140, 18, 30)}
                            : new int[]{Color.rgb(94, 234, 212), Color.rgb(56, 130, 246),
                                    Color.rgb(67, 56, 202)},
                    new float[]{0f, 0.55f, 1f},
                    android.graphics.Shader.TileMode.CLAMP));
            cv.drawCircle(mx, iy, mr, p);
            p.setShader(null);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(w * 0.01f);
            p.setColor(recording ? Color.argb(220, 255, 170, 150)
                    : Color.argb(200, 147, 197, 253));
            cv.drawCircle(mx, iy, mr - w * 0.005f, p);
            p.setStyle(Paint.Style.FILL);
            drawMicIcon(cv, mx, iy, mr * 0.52f);
            if (recording) {
                // 大号录音计时牌（v2.9.4，用户要看清录了几秒）：麦克风按钮上方、
                // Jolly 肚子位置，不挡脸和按钮。深色胶囊+红描边+闪烁红点+大字
                // 0:03，每秒更新（tick 100ms 喂 recSec，动画 80ms 重绘），
                // 松手 recording=false 即消失。
                String t = String.format(java.util.Locale.US, "%d:%02d",
                        recSec / 60, recSec % 60);
                p.setFakeBoldText(true);
                p.setTextSize(w * 0.115f);
                float tw = p.measureText(t);
                float dotR = w * 0.026f;
                float padX = w * 0.055f;
                float pillW = padX * 2 + dotR * 2 + w * 0.035f + tw;
                float pillH = w * 0.17f;
                float pillCy = iy - mr - h * 0.115f;
                float pillL = mx - pillW / 2f;
                float pillT = pillCy - pillH / 2f;
                p.setStyle(Paint.Style.FILL);
                p.setColor(Color.argb(225, 12, 16, 28));
                cv.drawRoundRect(pillL, pillT, pillL + pillW, pillT + pillH,
                        pillH / 2f, pillH / 2f, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(w * 0.009f);
                p.setColor(Color.rgb(248, 113, 113));
                cv.drawRoundRect(pillL, pillT, pillL + pillW, pillT + pillH,
                        pillH / 2f, pillH / 2f, p);
                p.setStyle(Paint.Style.FILL);
                // 红点 1 秒周期闪烁
                boolean dotOn = (System.currentTimeMillis() / 500) % 2 == 0;
                p.setColor(dotOn ? Color.rgb(255, 70, 60)
                        : Color.argb(110, 255, 70, 60));
                float dotCx = pillL + padX + dotR;
                cv.drawCircle(dotCx, pillCy, dotR, p);
                p.setColor(Color.WHITE);
                p.setTextAlign(Paint.Align.LEFT);
                Paint.FontMetrics fm = p.getFontMetrics();
                float baseline = pillCy - (fm.ascent + fm.descent) / 2f;
                cv.drawText(t, dotCx + dotR + w * 0.035f, baseline, p);
                p.setFakeBoldText(false);
            }
        }

        private void drawPhoneIcon(Canvas cv, float cx, float cy, float s) {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(s * 0.34f);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setColor(Color.WHITE);
            // 听筒弧线
            cv.drawArc(cx - s, cy - s, cx + s, cy + s, 130, 200, false, p);
            p.setStyle(Paint.Style.FILL);
            cv.drawCircle(cx - s * 0.82f, cy - s * 0.55f, s * 0.30f, p);
            cv.drawCircle(cx + s * 0.82f, cy - s * 0.55f, s * 0.30f, p);
        }

        private void drawChatIcon(Canvas cv, float cx, float cy, float s) {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(s * 0.26f);
            p.setColor(Color.WHITE);
            cv.drawRoundRect(cx - s, cy - s * 0.78f, cx + s, cy + s * 0.55f,
                    s * 0.45f, s * 0.45f, p);
            p.setStyle(Paint.Style.FILL);
            Path tail = new Path();
            tail.moveTo(cx - s * 0.45f, cy + s * 0.5f);
            tail.lineTo(cx - s * 0.45f, cy + s * 1.0f);
            tail.lineTo(cx + s * 0.1f, cy + s * 0.5f);
            tail.close();
            cv.drawPath(tail, p);
            for (int i = -1; i <= 1; i++) {
                cv.drawCircle(cx + i * s * 0.48f, cy - s * 0.12f, s * 0.13f, p);
            }
        }

        private void drawMicIcon(Canvas cv, float cx, float cy, float s) {
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.WHITE);
            float mw = s * 0.62f, mh = s * 1.05f;
            cv.drawRoundRect(cx - mw / 2, cy - s * 0.95f, cx + mw / 2,
                    cy - s * 0.95f + mh, mw / 2, mw / 2, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(s * 0.20f);
            p.setStrokeCap(Paint.Cap.ROUND);
            float arcR = s * 0.62f;
            cv.drawArc(cx - arcR, cy - arcR * 0.35f, cx + arcR, cy + arcR * 1.65f,
                    0, 180, false, p);
            cv.drawLine(cx, cy + arcR * 1.3f, cx, cy + s * 1.05f, p);
            p.setStyle(Paint.Style.FILL);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        pageW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;

        // 第一页：全屏头像 + 状态胶囊（底部图标之上）
        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.setBackground(makeBg());
        root.setLayoutParams(new LinearLayout.LayoutParams(pageW,
                LinearLayout.LayoutParams.MATCH_PARENT));
        avatar = new AvatarView(this);
        avatar.setLayoutParams(new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        avatar.setOnTouchListener(new View.OnTouchListener() {
            private float downX, downY;
            private int zone; // 0 头像区，1 电话，2 消息，3 麦克风，4 停止X
            @Override public boolean onTouch(View v, MotionEvent ev) {
                float w = v.getWidth(), h = v.getHeight();
                float x = ev.getX(), y = ev.getY();
                if (ev.getAction() == MotionEvent.ACTION_DOWN) {
                    downX = x; downY = y;
                    if (avatar.isSpeaking() && x < w * 0.30f && y < h * 0.22f) {
                        zone = 4;
                    } else if (y > h * 0.66f && x > w * 0.35f && x < w * 0.65f) {
                        zone = 3; // 麦克风热区：底部中央
                    } else if (y > h * 0.72f) {
                        zone = x < w * 0.5f ? 1 : 2;
                    } else {
                        zone = 0;
                    }
                    if (zone == 3) {
                        // 麦克风按住说话：不让横滑翻页抢走手势
                        v.getParent().requestDisallowInterceptTouchEvent(true);
                        if (autoMode && recorder != null) {
                            autoMode = false;
                            stopRecord();
                        } else {
                            startRecord();
                        }
                    } else if (zone != 0) {
                        v.getParent().requestDisallowInterceptTouchEvent(true);
                    }
                    return true;
                } else if (ev.getAction() == MotionEvent.ACTION_UP) {
                    boolean tap = Math.abs(x - downX) < w * 0.06f
                            && Math.abs(y - downY) < h * 0.06f;
                    if (zone == 3) {
                        if (!autoMode) stopRecord();
                    } else if (tap && zone == 4) {
                        stopSpeaking();
                    } else if (tap && zone == 1) {
                        showVoicePage();
                    } else if (tap && zone == 2) {
                        pager.smoothScrollTo(pageW, 0);
                        updateDots(1);
                        refreshHistory();
                    } else if (tap && zone == 0 && avatar.isSpeaking()) {
                        stopSpeaking(); // 点头像也能打断朗读
                    }
                    zone = 0;
                    return true;
                } else if (ev.getAction() == MotionEvent.ACTION_CANCEL) {
                    if (zone == 3 && !autoMode) stopRecord();
                    zone = 0;
                    return true;
                }
                return true;
            }
        });
        root.addView(avatar);
        tvStatus = new TextView(this);
        tvStatus.setText("");
        tvStatus.setTextSize(13);
        tvStatus.setTextColor(Color.rgb(199, 210, 254));
        tvStatus.setGravity(Gravity.CENTER);
        tvStatus.setPadding(28, 10, 28, 10);
        tvStatus.setBackground(makePill());
        android.widget.FrameLayout.LayoutParams statusLp =
                new android.widget.FrameLayout.LayoutParams(
                        android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                        android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        statusLp.bottomMargin = (int) (screenH * 0.235f);
        tvStatus.setLayoutParams(statusLp);
        root.addView(tvStatus);

        // 第二页：聊天气泡页（仿官方：自己棕色靠右、Lisa 深色靠左、右上角时间，
        // 底部左键盘/中头像/右麦克风）。左滑进入，历史数据来自 Store。
        LinearLayout page2 = new LinearLayout(this);
        page2.setOrientation(LinearLayout.VERTICAL);
        page2.setBackgroundColor(Color.BLACK);
        page2.setPadding((int)(pageW*0.07f),(int)(screenH*0.045f),(int)(pageW*0.07f),0);
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        TextView histTitle = new TextView(this);
        histTitle.setText("Lisa");
        histTitle.setTextSize(15);
        histTitle.getPaint().setFakeBoldText(true);
        histTitle.setTextColor(Color.WHITE);
        histTitle.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        topBar.addView(histTitle);
        chatTime = new TextView(this);
        chatTime.setTextSize(15);
        chatTime.getPaint().setFakeBoldText(true);
        chatTime.setTextColor(Color.WHITE);
        chatTime.setGravity(Gravity.RIGHT);
        topBar.addView(chatTime);
        page2.addView(topBar);
        historyList = new LinearLayout(this);
        historyList.setOrientation(LinearLayout.VERTICAL);
        historyList.setPadding(0, 12, 0, 12);
        chatScroll = new ScrollView(this);
        chatScroll.setBackgroundColor(Color.BLACK);
        chatScroll.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        chatScroll.addView(historyList);
        page2.addView(chatScroll);
        chatStatus = new TextView(this);
        chatStatus.setTextSize(11);
        chatStatus.setTextColor(Color.rgb(160,170,190));
        chatStatus.setGravity(Gravity.CENTER);
        page2.addView(chatStatus);
        // 常用短语面板（键盘按钮开关）
        phrasePanel = new LinearLayout(this);
        phrasePanel.setOrientation(LinearLayout.VERTICAL);
        phrasePanel.setVisibility(View.GONE);
        String[] phrases = {"今天天气怎么样", "提醒我喝水", "现在几点了",
                "讲个笑话", "今天有什么安排", "晚安"};
        for (final String ph : phrases) {
            TextView item = new TextView(this);
            item.setText(ph);
            item.setTextSize(14);
            item.setTextColor(Color.WHITE);
            item.setGravity(Gravity.CENTER);
            item.setPadding(20, 14, 20, 14);
            android.graphics.drawable.GradientDrawable bg =
                    new android.graphics.drawable.GradientDrawable();
            bg.setCornerRadius(999f);
            bg.setColor(Color.rgb(38,42,52));
            item.setBackground(bg);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            ilp.bottomMargin = 10;
            item.setLayoutParams(ilp);
            item.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { sendPhrase(ph); }
            });
            phrasePanel.addView(item);
        }
        page2.addView(phrasePanel);
        // 底部栏：键盘 / 头像 / 麦克风
        LinearLayout bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.HORIZONTAL);
        bottomBar.setGravity(Gravity.CENTER);
        bottomBar.setPadding(0, 8, 0, (int)(screenH*0.07f));
        IconView kbBtn = new IconView(this, 1);
        kbBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                phrasePanel.setVisibility(phrasePanel.getVisibility() == View.VISIBLE
                        ? View.GONE : View.VISIBLE);
            }
        });
        bottomBar.addView(kbBtn);
        android.widget.ImageView face = new android.widget.ImageView(this);
        int jid = getResources().getIdentifier("jolly", "drawable", getPackageName());
        if (jid != 0) face.setImageResource(jid);
        int faceSize = (int)(pageW * 0.26f);
        LinearLayout.LayoutParams faceLp = new LinearLayout.LayoutParams(faceSize, faceSize);
        faceLp.leftMargin = (int)(pageW*0.045f);
        faceLp.rightMargin = (int)(pageW*0.045f);
        face.setLayoutParams(faceLp);
        face.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        android.graphics.drawable.GradientDrawable faceBg =
                new android.graphics.drawable.GradientDrawable();
        faceBg.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        faceBg.setColor(Color.rgb(30,34,46));
        face.setBackground(faceBg);
        int facePad = (int)(pageW*0.018f);
        face.setPadding(facePad, facePad, facePad, facePad);
        bottomBar.addView(face);
        IconView micBtn = new IconView(this, 2);
        micBtn.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent ev) {
                if (ev.getAction() == MotionEvent.ACTION_DOWN) {
                    v.getParent().requestDisallowInterceptTouchEvent(true);
                    startRecord();
                    return true;
                } else if (ev.getAction() == MotionEvent.ACTION_UP
                        || ev.getAction() == MotionEvent.ACTION_CANCEL) {
                    stopRecord();
                    return true;
                }
                return true;
            }
        });
        bottomBar.addView(micBtn);
        page2.addView(bottomBar);
        LinearLayout page2Wrap = new LinearLayout(this);
        page2Wrap.setOrientation(LinearLayout.VERTICAL);
        page2Wrap.setBackgroundColor(Color.BLACK);
        page2Wrap.setLayoutParams(new LinearLayout.LayoutParams(pageW,
                LinearLayout.LayoutParams.MATCH_PARENT));
        page2Wrap.addView(page2, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT));
        LinearLayout pages = new LinearLayout(this);
        pages.setOrientation(LinearLayout.HORIZONTAL);
        pages.addView(root);
        pages.addView(page2Wrap);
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
        dotsLp.bottomMargin = (int) (screenH * 0.028f);
        dots.setLayoutParams(dotsLp);
        frame.addView(dots);
        updateDots(0);
        // 语音模式页（电话按钮）：大形象 + 状态 + 按住说话，点左上 X 返回
        voicePage = new android.widget.FrameLayout(this);
        voicePage.setBackgroundColor(Color.BLACK);
        voicePage.setVisibility(View.GONE);
        voiceAvatar = new AvatarView(this);
        voicePage.addView(voiceAvatar, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        voiceStatus = new TextView(this);
        voiceStatus.setText("按住麦克风说话");
        voiceStatus.setTextSize(14);
        voiceStatus.setTextColor(Color.WHITE);
        voiceStatus.setGravity(Gravity.CENTER);
        android.widget.FrameLayout.LayoutParams vsLp =
                new android.widget.FrameLayout.LayoutParams(
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                        android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        vsLp.topMargin = (int)(screenH * 0.06f);
        voiceStatus.setLayoutParams(vsLp);
        voicePage.addView(voiceStatus);
        TextView closeBtn = new TextView(this);
        closeBtn.setText("\u00D7");
        closeBtn.setTextSize(26);
        closeBtn.setTextColor(Color.WHITE);
        closeBtn.setGravity(Gravity.CENTER);
        int cbSize = (int)(pageW * 0.16f);
        android.widget.FrameLayout.LayoutParams cbLp =
                new android.widget.FrameLayout.LayoutParams(cbSize, cbSize,
                        Gravity.TOP | Gravity.LEFT);
        cbLp.leftMargin = (int)(pageW * 0.05f);
        cbLp.topMargin = (int)(screenH * 0.04f);
        closeBtn.setLayoutParams(cbLp);
        closeBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { voicePage.setVisibility(View.GONE); }
        });
        voicePage.addView(closeBtn);
        voiceAvatar.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent ev) {
                float w = v.getWidth(), h = v.getHeight();
                if (ev.getAction() == MotionEvent.ACTION_DOWN
                        && ev.getY() > h * 0.66f && ev.getX() > w * 0.35f
                        && ev.getX() < w * 0.65f) {
                    voiceStatus.setText("松手发送");
                    startRecord();
                    return true;
                } else if (ev.getAction() == MotionEvent.ACTION_UP
                        || ev.getAction() == MotionEvent.ACTION_CANCEL) {
                    if (recorder != null) {
                        stopRecord();
                        voiceStatus.setText("已发送，等 Lisa 回复");
                    }
                    return true;
                }
                return true;
            }
        });
        frame.addView(voicePage, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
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


    private void showVoicePage() {
        if (voicePage != null) {
            voicePage.setVisibility(View.VISIBLE);
            voiceAvatar.startAnim();
            voiceStatus.setText("按住麦克风说话");
        }
    }

    // 常用短语：现有链路只有语音上传队列，没有文本发送通道（网关/BLE 协议未动）。
    // 先存本地自己的气泡并如实提示，通道打通后在此处接发送。
    private void sendPhrase(String text) {
        Store.addOwnHistory(this, System.currentTimeMillis(), text);
        phrasePanel.setVisibility(View.GONE);
        chatStatus.setText("已记录（文字发送通道待打通）");
        refreshHistory();
    }

    // 底部圆形图标按钮（程序绘制，不依赖 emoji 字体）：1=键盘 2=麦克风
    private class IconView extends View {
        private final int type;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        IconView(Context c, int type) {
            super(c);
            this.type = type;
            int size = (int) (pageW * 0.185f);
            setLayoutParams(new LinearLayout.LayoutParams(size, size));
        }
        @Override protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight(), cx = w/2f, cy = h/2f;
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.rgb(30,34,46));
            cv.drawCircle(cx, cy, w*0.48f, p);
            p.setColor(Color.WHITE);
            float s = w * 0.26f;
            if (type == 1) { // 键盘
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(w*0.045f);
                cv.drawRoundRect(cx-s, cy-s*0.62f, cx+s, cy+s*0.62f, s*0.25f, s*0.25f, p);
                p.setStyle(Paint.Style.FILL);
                for (int r = 0; r < 2; r++)
                    for (int i = -1; i <= 1; i++)
                        cv.drawCircle(cx + i*s*0.55f, cy - s*0.28f + r*s*0.52f, w*0.035f, p);
                cv.drawRoundRect(cx-s*0.55f, cy+s*0.30f, cx+s*0.55f, cy+s*0.45f, 4, 4, p);
            } else { // 麦克风
                float mw = s*0.72f;
                cv.drawRoundRect(cx-mw/2, cy-s*1.05f, cx+mw/2, cy+s*0.25f, mw/2, mw/2, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(w*0.055f);
                p.setStrokeCap(Paint.Cap.ROUND);
                cv.drawArc(cx-s*0.85f, cy-s*0.55f, cx+s*0.85f, cy+s*1.15f, 0, 180, false, p);
                cv.drawLine(cx, cy+s*0.85f, cx, cy+s*1.25f, p);
                p.setStyle(Paint.Style.FILL);
            }
        }
    }

    // 打断朗读：通知 CollectService 停 TTS/音频并 ack，界面立即复位
    private void stopSpeaking() {
        startSvc(CollectService.ACTION_STOP_SPEAK);
        avatar.setSpeaking(false);
        tvStatus.setText("已停止朗读");
    }

    // 深蓝黑径向渐变背景（中心微亮，边缘沉下去，衬托头像）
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
        if (avatar != null) avatar.startAnim();
        ui.removeCallbacks(tick);
        ui.post(tick);
        if (recorder == null && tvStatus != null) {
            // 5 分钟内的发送结果优先显示（息屏期间送达/失败，亮屏能看到结果）
            if (CollectService.voiceResultText != null
                    && System.currentTimeMillis() - CollectService.voiceResultAtMs
                            < 5 * 60 * 1000L) {
                lastShownVoiceResultAt = CollectService.voiceResultAtMs;
                tvStatus.setText(CollectService.voiceResultText);
            } else {
                tvStatus.setText(CollectService.bleReadyForUi
                        ? "蓝牙已连接" : "蓝牙未连接（走 WiFi）");
            }
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        // 息屏/后台停动画和轮询，省电
        if (avatar != null) avatar.stopAnim();
        ui.removeCallbacks(tick);
    }

    private void refreshHistory() {
        if (historyList == null) return;
        if (chatTime != null) {
            java.util.Calendar cal = java.util.Calendar.getInstance();
            chatTime.setText(String.format(java.util.Locale.US, "%d:%02d",
                    cal.get(java.util.Calendar.HOUR_OF_DAY),
                    cal.get(java.util.Calendar.MINUTE)));
        }
        historyList.removeAllViews();
        // 合并 Lisa 回复（深色靠左）与自己的话（棕色靠右），按时间从旧到新
        java.util.List<String[]> msgs = new java.util.ArrayList<String[]>();
        for (String l : Store.historyLines(this)) {
            String[] pt = l.split("\t", 2);
            if (pt.length == 2) msgs.add(new String[]{pt[0], "0", pt[1], l});
        }
        for (String l : Store.ownHistoryLines(this)) {
            String[] pt = l.split("\t", 2);
            if (pt.length == 2) msgs.add(new String[]{pt[0], "1", pt[1], l});
        }
        java.util.Collections.sort(msgs, new java.util.Comparator<String[]>() {
            @Override public int compare(String[] a, String[] b) {
                return Long.compare(Long.parseLong(a[0]), Long.parseLong(b[0]));
            }
        });
        if (msgs.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("还没有消息，按住麦克风跟 Lisa 说话");
            empty.setTextSize(13);
            empty.setTextColor(Color.rgb(140,150,170));
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, 40, 0, 0);
            historyList.addView(empty);
            return;
        }
        TextView clear = new TextView(this);
        clear.setText(clearArmed ? "确认清空全部？" : "清空全部");
        clear.setTextSize(12);
        clear.setTextColor(clearArmed
                ? Color.rgb(248, 113, 113) : Color.rgb(120, 130, 150));
        clear.setGravity(Gravity.CENTER);
        clear.setPadding(0, 2, 0, 14);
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
        for (final String[] m : msgs) {
            boolean mine = "1".equals(m[1]);
            TextView bubble = new TextView(this);
            bubble.setText(m[2]);
            bubble.setTextSize(15);
            bubble.setLineSpacing(0, 1.25f);
            bubble.setTextColor(Color.WHITE);
            bubble.setPadding(26, 16, 26, 18);
            android.graphics.drawable.GradientDrawable bg =
                    new android.graphics.drawable.GradientDrawable();
            bg.setCornerRadius(34f);
            bg.setColor(mine ? Color.rgb(166, 110, 66) : Color.rgb(36, 40, 52));
            bubble.setBackground(bg);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(mine ? Gravity.RIGHT : Gravity.LEFT);
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            rowLp.bottomMargin = 14;
            row.setLayoutParams(rowLp);
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            bubble.setMaxWidth((int) (pageW * 0.72f));
            bubble.setLayoutParams(bLp);
            final String rawLine = m[3];
            bubble.setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) {
                    Store.deleteHistoryLine(MainActivity.this, rawLine);
                    refreshHistory();
                    return true;
                }
            });
            row.addView(bubble);
            historyList.addView(row);
        }
        if (chatScroll != null) {
            chatScroll.post(new Runnable() {
                @Override public void run() {
                    chatScroll.fullScroll(View.FOCUS_DOWN);
                }
            });
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleAutoRecord(intent);
    }

    // 按键唤起：打开即录，点麦克风结束发送
    private void handleAutoRecord(Intent intent) {
        if (intent == null) return;
        String auto = intent.getStringExtra("auto_record");
        if (auto != null) {
            Log.i(TAG, "auto_record=" + auto);
            if (pager != null) pager.scrollTo(0, 0);
            autoMode = true;
            startRecord();
            if (recorder != null) tvStatus.setText("录音中，说完点麦克风发送");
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
            recorder.setAudioEncodingBitRate(16000);
            recorder.setOutputFile(recFile.getAbsolutePath());
            recorder.prepare();
            recorder.start();
            recStartMs = System.currentTimeMillis();
            recMaxAmp = 0;
            silenceHintShown = false;
            avatar.setRecording(true);
            tvStatus.setText("松手发送");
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
        avatar.setRecording(false);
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
                // 入队不算送达：等网关 voice-ok 才显示“已送达 ✓”（CollectService）
                CollectService.setVoiceResult("发送中…");
                tvStatus.setText("发送中…");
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
