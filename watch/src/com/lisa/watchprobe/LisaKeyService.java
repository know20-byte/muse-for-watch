package com.lisa.watchprobe;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.Vibrator;
import android.util.Log;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

// 方案2：无障碍拦截物理按键。不少厂商手表（如实测的 OPPO Watch 2）上键长按走厂商硬编码、
// 不触发系统语音助手，
// 故用 flagRequestFilterKeyEvents 监听按键：长按候选键唤起 Lisa 录音。
// 只拦截按键，不读取屏幕内容（canRetrieveWindowContent=false）。
public class LisaKeyService extends AccessibilityService {
    private static final String TAG = "LisaKey";
    private static final long LONG_PRESS_MS = 600;
    private static final long DOUBLE_TAP_MS = 500;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private int pendingKey = -1;
    private boolean longFired = false;
    private Runnable longPressRunnable;
    // 双击判定：记录上一次候选键 ACTION_DOWN 的键码与时间
    private int lastDownKey = -1;
    private long lastDownTime = 0;
    private boolean doubleFired = false;

    // 候选键：上键 keyCode 未知，先覆盖 STEM 系列/Home/Assist 等，
    // 靠 logcat LisaKey 日志对照真按键识别；短按一律放行，不影响原功能。
    private boolean isCandidate(int code) {
        switch (code) {
            case KeyEvent.KEYCODE_STEM_PRIMARY: // 262
            case KeyEvent.KEYCODE_STEM_1:       // 264
            case KeyEvent.KEYCODE_STEM_2:       // 265
            case KeyEvent.KEYCODE_STEM_3:       // 266
            case KeyEvent.KEYCODE_HOME:         // 3
            case KeyEvent.KEYCODE_ASSIST:       // 219
            case KeyEvent.KEYCODE_VOICE_ASSIST: // 231
            case KeyEvent.KEYCODE_SEARCH:       // 84
            case KeyEvent.KEYCODE_APP_SWITCH:   // 187
            case KeyEvent.KEYCODE_MENU:         // 82
                return true;
            default:
                return false;
        }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            info.flags |= AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
            info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED;
            info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
            info.notificationTimeout = 100;
            setServiceInfo(info);
        }
        Log.i(TAG, "LisaKeyService connected, filterKeyEvents on");
    }

    @Override
    public boolean onKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        int action = event.getAction();
        Log.i(TAG, "key code=" + code + " name=" + KeyEvent.keyCodeToString(code)
                + " action=" + (action == KeyEvent.ACTION_DOWN ? "DOWN" : "UP")
                + " repeat=" + event.getRepeatCount()
                + " downTime=" + event.getDownTime()
                + " eventTime=" + event.getEventTime());

        if (!isCandidate(code)) return false;

        if (action == KeyEvent.ACTION_DOWN) {
            if (event.getRepeatCount() == 0) {
                // 双击：同一候选键两次按下间隔 ≤500ms → 唤起录音。
                // 第一次短按已放行（系统可能已打开应用列表），录音界面盖上去即可。
                long now = event.getEventTime();
                if (code == lastDownKey && now - lastDownTime <= DOUBLE_TAP_MS) {
                    lastDownKey = -1;
                    lastDownTime = 0;
                    doubleFired = true;
                    if (longPressRunnable != null) handler.removeCallbacks(longPressRunnable);
                    pendingKey = code;
                    fireRecord(code, "DOUBLE TAP");
                    return true; // 吞掉第二次按下，避免系统再切一次界面
                }
                lastDownKey = code;
                lastDownTime = now;
                doubleFired = false;
                pendingKey = code;
                longFired = false;
                if (longPressRunnable != null) handler.removeCallbacks(longPressRunnable);
                final int k = code;
                longPressRunnable = new Runnable() {
                    @Override public void run() {
                        if (pendingKey == k && !longFired) {
                            longFired = true;
                            fireRecord(k, "LONG PRESS");
                        }
                    }
                };
                handler.postDelayed(longPressRunnable, LONG_PRESS_MS);
            } else if (longFired || doubleFired) {
                return true; // 已触发，吞掉后续重复事件
            }
            return false; // 短按放行，保留系统原行为
        } else if (action == KeyEvent.ACTION_UP) {
            if (longPressRunnable != null) handler.removeCallbacks(longPressRunnable);
            boolean consume = (longFired || doubleFired) && code == pendingKey;
            pendingKey = -1;
            longFired = false;
            doubleFired = false;
            return consume;
        }
        return false;
    }

    private void fireRecord(int code, String how) {
        Log.i(TAG, how + " fired code=" + code + " -> launch Lisa record");
        try {
            Vibrator v = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (v != null) v.vibrate(120);
        } catch (Exception e) {
            Log.e(TAG, "vibrate fail: " + e);
        }
        Intent i = new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        i.putExtra("auto_record", "voice");
        i.putExtra("from_key", code);
        startActivity(i);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // 不处理屏幕事件，只拦截按键
    }

    @Override
    public void onInterrupt() {
        Log.i(TAG, "LisaKeyService interrupt");
    }
}
