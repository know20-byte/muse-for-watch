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

// Lisa手表界面 v2.9.4：第一页全屏 Muse 默认头像 Jolly（模仿官方 Muse 手表界面：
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
            float[] xs = {w * 0.155f, w * 0.845f};
            for (int i = 0; i < 2; i++) {
                p.setStyle(Paint.Style.FILL);
                p.setColor(Color.argb(190, 26, 32, 48));
                cv.drawCircle(xs[i], iy, w * 0.072f, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(w * 0.008f);
                p.setColor(Color.argb(160, 148, 180, 220));
                cv.drawCircle(xs[i], iy, w * 0.072f, p);
            }
            p.setStyle(Paint.Style.FILL);
            drawPhoneIcon(cv, xs[0], iy, w * 0.04f);
            drawChatIcon(cv, xs[1], iy, w * 0.042f);
            // 麦克风：大圆钮，录音时变红并略放大
            float mx = w * 0.5f;
            float mr = w * (recording ? 0.175f : 0.165f);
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
                    } else if (y > h * 0.66f && x > w * 0.27f && x < w * 0.73f) {
                        zone = 3; // 麦克风大热区：下半部中央，闭眼也能按中
                    } else if (y > h * 0.74f) {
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
                        tvStatus.setText("通话在手机上和 Lisa 聊");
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
        dotsLp.bottomMargin = (int) (screenH * 0.028f);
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
            recorder.setAudioEncodingBitRate(32000);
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
