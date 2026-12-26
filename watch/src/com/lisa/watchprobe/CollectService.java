package com.lisa.watchprobe;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;


import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

// 前台服务：语音上传队列 + 回复接收/朗读，防杀后台机制都在这里
// （前台服务常驻、START_STICKY、exact alarm 唤醒、playingReply 看门狗、开机自启见 BootReceiver）。
// 通道：BLE 已连接（iPhone 网关转发）时语音/回复走蓝牙、停 HTTP 轮询省电；
// BLE 不可用时回退 HTTP 上传队列 + 每 20 秒轮询接收端。
// 回复改文字 + 手表本地 TTS 朗读（sherpa-onnx Piper huayan），
// 音频文件只作本地朗读失败时的兜底。
public class CollectService extends Service {
    private static final String TAG = "LisaWatch";
    public static final String ACTION_UPLOAD_VOICE = "com.lisa.watchprobe.UPLOAD_VOICE";
    public static final String ACTION_POLL_REPLY = "com.lisa.watchprobe.POLL_REPLY";
    public static final String ACTION_STOP_SPEAK = "com.lisa.watchprobe.STOP_SPEAK";

    private Handler handler;

    // ---- BLE 通道（手表 peripheral，iPhone 网关 central 转发，见 BleServer）----
    private BleServer ble;
    // 给界面状态行读的连接状态
    public static volatile boolean bleReadyForUi = false;
    private final java.util.concurrent.atomic.AtomicBoolean uploading =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    // ---- 语音发送结果（端到端反馈，2026-12-26 用户要求）----
    // 录音入队只显示“发送中…”；手机网关完整收到并成功上传服务器后回
    // status 帧 "voice-ok:<文件名>"，手表收到才删队列文件并显示“已送达 ✓”；
    // 上传失败回 "voice-fail:<文件名>"，显示失败并保留文件退避重试。
    // 界面读 voiceResultText/voiceResultAtMs 显示最近一次结果（息屏回来也看得到）。
    public static volatile String voiceResultText = null;
    public static volatile long voiceResultAtMs = 0;
    // 队列语音时效：超过 15 分钟丢弃（昨晚的话今早送到只会驴唇不对马嘴，
    // 还堵队列反复重试，2026-12-26 实测 queue=3 三条旧语音刷屏）。
    private static final long VOICE_TTL_MS = 15 * 60 * 1000L;
    // 同一文件失败退避：至少间隔 60 秒再重试，不每轮轮询刷一遍。
    private static final long VOICE_RETRY_BACKOFF_MS = 60 * 1000L;
    // 等网关 voice-ok/voice-fail 的上限：分帧发完后网关还要上传服务器，
    // 给足 90 秒；超时按失败保留文件（网关按文件名去重，重试不会重复入库）。
    private static final long VOICE_RESULT_TIMEOUT_MS = 90 * 1000L;
    // 等待结果的登记表：文件名 -> [latch, 结果(Boolean)]，发送前登记防竞态
    private final java.util.Map<String, Object[]> voiceResultWaiters =
            new java.util.concurrent.ConcurrentHashMap<String, Object[]>();

    static void setVoiceResult(String text) {
        voiceResultText = text;
        voiceResultAtMs = System.currentTimeMillis();
        Log.i(TAG, "voice result: " + text);
    }

    // ---- 息屏 WakeLock ----
    // 实测（2026-12-25）：息屏后 CPU 睡眠会暂停上传线程与 BleServer 主线程
    // Handler 看门狗，语音卡在队列、回复不朗读/不 ack。语音上传全程、收到
    // 回复到朗读完成 ack 发出期间必须持 PARTIAL_WAKE_LOCK；两把锁分开，
    // setReferenceCounted(false) + isHeld 检查保证重复 acquire/release 安全，
    // acquire 带超时上限防漏放把电耗干，活动结束即释放。
    private PowerManager.WakeLock uploadWakeLock;
    private PowerManager.WakeLock replyWakeLock;
    private volatile String replyWakeLockForId = null;
    // 连接窗口锁：黑屏待机时 CPU 睡眠会让 iOS 的扫描/连接/服务发现/订阅
    // 半路停摆（2026-12-25 实测黑屏连不上、亮屏才连）。未就绪时由 25 秒
    // alarm 每次持锁 30 秒给连接留窗口，断开后持锁 60 秒等重连；一旦
    // ready 立即释放。手机长时间不在身边时降频（连续 20 个窗口未连上后
    // 每 4 个 alarm 才持一次），避免无上限常持锁耗电。
    private PowerManager.WakeLock connectWakeLock;
    private int connectWindowMisses = 0;

    private synchronized PowerManager.WakeLock wakeLockFor(boolean upload) {
        PowerManager.WakeLock wl = upload ? uploadWakeLock : replyWakeLock;
        if (wl == null) {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                    upload ? "LisaWatch:upload" : "LisaWatch:reply");
            wl.setReferenceCounted(false);
            if (upload) uploadWakeLock = wl; else replyWakeLock = wl;
        }
        return wl;
    }

    private void acquireUploadWakeLock() {
        try { wakeLockFor(true).acquire(180000); } catch (Exception ignored) {}
    }

    private void releaseUploadWakeLock() {
        try {
            PowerManager.WakeLock wl = wakeLockFor(true);
            if (wl.isHeld()) wl.release();
        } catch (Exception ignored) {}
    }

    private void acquireReplyWakeLock(String replyId) {
        replyWakeLockForId = replyId;
        try { wakeLockFor(false).acquire(180000); } catch (Exception ignored) {}
    }

    private synchronized PowerManager.WakeLock connectWakeLock() {
        if (connectWakeLock == null) {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            connectWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                    "LisaWatch:connect");
            connectWakeLock.setReferenceCounted(false);
        }
        return connectWakeLock;
    }

    private void acquireConnectWakeLock(long ms) {
        try { connectWakeLock().acquire(ms); } catch (Exception ignored) {}
    }

    private void releaseConnectWakeLock() {
        try {
            PowerManager.WakeLock wl = connectWakeLock();
            if (wl.isHeld()) wl.release();
        } catch (Exception ignored) {}
    }

    // alarm 窗口：未就绪才持锁；长时间连不上降频，队列有积压时不降频
    private void connectWindowOnAlarm() {
        if (ble != null && ble.isReady()) {
            connectWindowMisses = 0;
            releaseConnectWakeLock();
            return;
        }
        connectWindowMisses++;
        boolean urgent = queuedVoiceCount() > 0 || pendingAckId != null;
        if (!urgent && connectWindowMisses > 20 && (connectWindowMisses % 4) != 0) {
            Log.i(TAG, "connect window skipped (backoff) misses=" + connectWindowMisses);
            return;
        }
        acquireConnectWakeLock(30000);
    }

    // 只释放当前回复持有的锁，避免重复/空回复的 ack 误放正在朗读那条的锁
    private void releaseReplyWakeLock(String replyId) {
        if (replyId != null && replyWakeLockForId != null
                && !replyId.equals(replyWakeLockForId) && playingReply) return;
        replyWakeLockForId = null;
        try {
            PowerManager.WakeLock wl = wakeLockFor(false);
            if (wl.isHeld()) wl.release();
        } catch (Exception ignored) {}
    }

    // ---- 本地 TTS（sherpa-onnx 引擎，Piper zh_CN-huayan 中文女声）----
    private static final String TTS_ENGINE = "com.k2fsa.sherpa.onnx.tts.engine";
    private android.speech.tts.TextToSpeech tts;
    private volatile boolean ttsReady = false;
    private volatile String pendingSpeakText = null;
    private volatile String pendingSpeakId = null;
    private volatile File pendingSpeakAudio = null;
    private volatile boolean pendingSpeakViaBle = false;

    private void initTts() {
        try {
            tts = new android.speech.tts.TextToSpeech(this,
                    new android.speech.tts.TextToSpeech.OnInitListener() {
                        @Override public void onInit(int status) {
                            if (status == android.speech.tts.TextToSpeech.SUCCESS) {
                                int r = tts.setLanguage(java.util.Locale.CHINA);
                                tts.setSpeechRate(1.15f);
                                tts.setPitch(1.0f);
                                tts.setOnUtteranceProgressListener(
                                        new android.speech.tts.UtteranceProgressListener() {
                                            @Override public void onStart(String id) {
                                                Log.i(TAG, "tts speak started id=" + id);
                                            }
                                            @Override public void onDone(String id) {
                                                Log.i(TAG, "tts speak done id=" + id);
                                                playingReply = false;
                                                ackReply(id, viaBleFor(id));
                                            }
                                            @Override public void onError(String id) {
                                                Log.e(TAG, "tts speak error id=" + id);
                                                playingReply = false;
                                                ackReply(id, viaBleFor(id));
                                            }
                                        });
                                ttsReady = true;
                                Log.i(TAG, "tts ready engine=" + TTS_ENGINE + " setLanguage=" + r);
                                if (pendingSpeakText != null) {
                                    String t = pendingSpeakText, id = pendingSpeakId;
                                    File a = pendingSpeakAudio;
                                    boolean vb = pendingSpeakViaBle;
                                    pendingSpeakText = null; pendingSpeakId = null; pendingSpeakAudio = null;
                                    speakText(t, id, a, vb);
                                }
                            } else {
                                Log.e(TAG, "tts init failed status=" + status);
                                ttsReady = false;
                                if (pendingSpeakText != null) {
                                    String id = pendingSpeakId;
                                    File a = pendingSpeakAudio;
                                    boolean vb = pendingSpeakViaBle;
                                    pendingSpeakText = null; pendingSpeakId = null; pendingSpeakAudio = null;
                                    if (a != null) playReply(a, id);
                                    else { playingReply = false; ackReply(id, vb); }
                                }
                            }
                        }
                    }, TTS_ENGINE);
        } catch (Exception e) {
            Log.e(TAG, "tts init exception: " + e);
            ttsReady = false;
        }
    }

    // 该回复是否经 BLE 到达（决定 ack 走蓝牙帧还是 HTTP）
    private boolean viaBleFor(String replyId) {
        return replyId != null && replyId.equals(lastPlayedReplyId) && lastReplyViaBle;
    }

    // 本地朗读回复文字；朗读失败且有音频兜底时改播音频。viaBle 决定 ack 通道。
    private void speakText(final String text, final String replyId, final File audioFallback,
                           final boolean viaBle) {
        acquireReplyWakeLock(replyId);
        playingReply = true;
        playingSince = System.currentTimeMillis();
        lastPlayedReplyId = replyId;
        lastReplyViaBle = viaBle;
        try {
            android.os.Vibrator vib = (android.os.Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (vib != null) vib.vibrate(200);
        } catch (Exception ignored) {}
        if (!ttsReady || tts == null) {
            Log.i(TAG, "tts not ready, queue speak id=" + replyId);
            pendingSpeakText = text;
            pendingSpeakId = replyId;
            pendingSpeakAudio = audioFallback;
            pendingSpeakViaBle = viaBle;
            if (tts == null) initTts();
            // 兜底：15 秒还没朗读起来就复位，避免轮询卡死（playingReply 看门狗 90 秒也会复位）
            handler.postDelayed(new Runnable() {
                @Override public void run() {
                    if (replyId != null && replyId.equals(pendingSpeakId)) {
                        Log.e(TAG, "tts speak timeout id=" + replyId);
                        pendingSpeakText = null; pendingSpeakId = null; pendingSpeakAudio = null;
                        if (audioFallback != null) playReply(audioFallback, replyId);
                        else { playingReply = false; ackReply(replyId, viaBle); }
                    }
                }
            }, 15000);
            return;
        }
        try {
            android.media.AudioManager am =
                    (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
            am.setMode(android.media.AudioManager.MODE_NORMAL);
            am.setSpeakerphoneOn(true);
        } catch (Exception ignored) {}
        android.os.Bundle params = new android.os.Bundle();
        params.putInt(android.speech.tts.TextToSpeech.Engine.KEY_PARAM_STREAM,
                android.media.AudioManager.STREAM_MUSIC);
        int r = tts.speak(text, android.speech.tts.TextToSpeech.QUEUE_FLUSH, params, replyId);
        Log.i(TAG, "tts speak queued id=" + replyId + " result=" + r + " text=" + text);
        if (r != android.speech.tts.TextToSpeech.SUCCESS) {
            if (audioFallback != null) playReply(audioFallback, replyId);
            else { playingReply = false; ackReply(replyId, viaBle); }
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        handler = new Handler(Looper.getMainLooper());
        initTts();
        startForeground(1, buildNotification());
        ble = new BleServer(this, bleListener);
        ble.start();
        // 语音：上传队列扫描 + 每 20 秒轮询回复（BLE 已连接时 pollReply 内部跳过 HTTP）
        handler.post(new Runnable() {
            private int tick = 0;
            @Override public void run() {
                if (ble != null) ble.ensureRunning();
                // 每约 40 秒 ping 一次：给手机网关存活信号（它靠帧间隔判定
                // 僵尸连接并主动重连），也顺带在后台唤醒网关拉回复。
                // 此前 sendPing 从未被调用，网关注释里假设的 ping 并不存在。
                if (ble != null && ble.isReady() && (++tick % 2 == 0)) ble.sendPing();
                retryPendingAck();
                uploadVoiceQueue();
                pollReply();
                handler.postDelayed(this, 20000);
            }
        });
        // 息屏时主线程 Handler 定时器随 CPU 休眠停摆，用 AlarmManager 唤醒轮询
        schedulePollAlarm(this);
        Log.i(TAG, "service created");
    }

    private final BleServer.Listener bleListener = new BleServer.Listener() {
        @Override public void onBleReadyChanged(boolean ready) {
            bleReadyForUi = ready;
            Log.i(TAG, "ble ready=" + ready);
            if (!ready) {
                // 断开/连接中：持锁 60 秒并确保广播重启，给手机重连窗口，
                // 黑屏时不让 CPU 在服务发现/订阅半路睡过去。
                acquireConnectWakeLock(60000);
                if (ble != null) ble.ensureRunning();
                return;
            }
            connectWindowMisses = 0;
            releaseConnectWakeLock();
            if (ready) {
                // 连上先报状态，并补发断线期间欠的 ack；队列里积压的语音也立刻试发。
                // 息屏重连时先持锁，补发/排空期间不让 CPU 再睡过去。
                if (queuedVoiceCount() > 0) acquireUploadWakeLock();
                if (pendingAckId != null) {
                    acquireReplyWakeLock(pendingAckId);
                    final String ackId = pendingAckId;
                    handler.postDelayed(new Runnable() {
                        @Override public void run() {
                            if (!playingReply) releaseReplyWakeLock(ackId);
                        }
                    }, 10000);
                }
                if (ble != null) ble.sendStatus("ok queue=" + queuedVoiceCount());
                retryPendingAck();
                uploadVoiceQueue();
            }
        }

        @Override public void onBleReplyText(String replyId, String text) {
            // 收到回复即持锁，直到朗读完成 ack 发出（ackReply 里释放）
            acquireReplyWakeLock(replyId);
            if (text == null || text.trim().length() == 0) {
                ackReply(replyId, true);
                return;
            }
            if (replyId != null && isSeenBleReply(replyId)) {
                // 已处理过但 ack 没送达，网关重发：只补 ack，不重播、不重复存历史
                ackReply(replyId, true);
                return;
            }
            markSeenBleReply(replyId);
            Store.addHistory(CollectService.this, System.currentTimeMillis(), text);
            Log.i(TAG, "ble reply saved to history id=" + replyId);
            deliverBleReply(replyId, text, 0);
        }

        @Override public void onBlePing() {
            if (ble != null) {
                ble.sendStatus("ok queue=" + queuedVoiceCount()
                        + " playing=" + (playingReply ? 1 : 0));
            }
        }

        @Override public void onBleStatus(String status) {
            Log.i(TAG, "ble status from phone: " + status);
            // 语音送达结果：voice-ok:<文件名> = 网关已完整收到并成功上传服务器，
            // 这时才删队列文件；voice-fail:<文件名> = 上传失败，保留文件退避重试。
            // 这两类不要顺手触发 uploadVoiceQueue（失败立刻重试会刷屏）。
            if (status != null && status.startsWith("voice-ok:")) {
                onVoiceResult(status.substring("voice-ok:".length()).trim(), true);
                return;
            }
            if (status != null && status.startsWith("voice-fail:")) {
                onVoiceResult(status.substring("voice-fail:".length()).trim(), false);
                return;
            }
            // 网关连接就绪会发 status "gateway ready"、ping 回 "pong"：
            // 借机补发积压语音与欠的 ack
            retryPendingAck();
            uploadVoiceQueue();
        }

        @Override public void onBleAckReceived(String id) {
            Log.i(TAG, "ble ack from phone id=" + id);
        }

        @Override public void onBleAckSent(String replyId) {
            if (replyId != null && replyId.equals(pendingAckId) && pendingAckViaBle) {
                pendingAckId = null;
            }
        }
    };

    // BLE 回复投递：正在朗读上一条时排队等（playingReply 90 秒看门狗兜底复位），
    // 避免 QUEUE_FLUSH 把上一条冲掉。震动在 speakText 里统一做。
    private void deliverBleReply(final String replyId, final String text, final int attempt) {
        handler.post(new Runnable() {
            @Override public void run() {
                if (playingReply && attempt < 45) {
                    handler.postDelayed(new Runnable() {
                        @Override public void run() {
                            deliverBleReply(replyId, text, attempt + 1);
                        }
                    }, 2000);
                    return;
                }
                speakText(text, replyId, null, true);
            }
        });
    }

    // BLE 回复去重：持久化最近 20 个 replyId（进程被杀重启后网关重发也不重播）
    private boolean isSeenBleReply(String replyId) {
        if (replyId == null) return false;
        String seen = Store.prefs(this).getString("seenBleReplyIds", "");
        for (String id : seen.split("\n")) if (id.equals(replyId)) return true;
        return false;
    }

    private void markSeenBleReply(String replyId) {
        if (replyId == null) return;
        java.util.List<String> ids = new java.util.ArrayList<String>();
        ids.add(replyId);
        String seen = Store.prefs(this).getString("seenBleReplyIds", "");
        for (String id : seen.split("\n")) {
            if (id.length() > 0 && !id.equals(replyId) && ids.size() < 20) ids.add(id);
        }
        StringBuilder sb = new StringBuilder();
        for (String id : ids) sb.append(id).append('\n');
        Store.prefs(this).edit().putString("seenBleReplyIds", sb.toString()).apply();
    }

    private int queuedVoiceCount() {
        File[] a = voiceQueueDir(this).listFiles();
        int n = 0;
        if (a != null) for (File f : a) if (f.getName().endsWith(".m4a")) n++;
        return n;
    }

    private Notification buildNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    "lisawatch", "Muse for Watch", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Notification.Builder b = new Notification.Builder(this, "lisawatch");
        b.setContentTitle("Muse for Watch");
        b.setContentText("按住说话，Lisa 语音回复");
        b.setSmallIcon(android.R.drawable.ic_menu_compass);
        b.setOngoing(true);
        return b.build();
    }

    // 界面打断朗读（v2.8）：停 TTS/音频、清待播、复位并 ack，避免网关重发
    private void stopSpeaking() {
        Log.i(TAG, "stop speaking requested, playing=" + playingReply);
        pendingSpeakText = null; pendingSpeakId = null; pendingSpeakAudio = null;
        try { if (tts != null) tts.stop(); } catch (Exception ignored) {}
        try {
            android.media.MediaPlayer mp = currentPlayer;
            if (mp != null) { mp.stop(); mp.release(); }
        } catch (Exception ignored) {}
        currentPlayer = null;
        if (playingReply) {
            playingReply = false;
            ackReply(lastPlayedReplyId, lastReplyViaBle);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            String a = intent.getAction();
            if (ACTION_STOP_SPEAK.equals(a)) {
                stopSpeaking();
            } else if (ACTION_UPLOAD_VOICE.equals(a)) {
                uploadVoiceQueue();
            } else if (ACTION_POLL_REPLY.equals(a)) {
                schedulePollAlarm(this);
                // 息屏自愈：exact alarm 把 CPU 拉起后先持连接窗口锁 30 秒，
                // 再恢复广播/GATT 服务，让 iOS 的连接/发现/订阅能在窗口内
                // 完成；然后补发队列语音与轮询回复。
                connectWindowOnAlarm();
                if (ble != null) ble.ensureRunning();
                retryPendingAck();
                uploadVoiceQueue();
                pollReply();
            }
        }
        return START_STICKY;
    }


    private static void scheduleAlarm(Context ctx, long atMs, String action, int reqCode) {
        Intent i = new Intent(ctx, AlarmReceiver.class);
        i.setAction(action);
        PendingIntent pi = PendingIntent.getBroadcast(ctx, reqCode, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        AlarmManager am = (AlarmManager) ctx.getSystemService(ALARM_SERVICE);
        try {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi);
        } catch (Exception e) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi);
        }
    }


    // 每 25 秒用 exact alarm 唤醒一次回复轮询（息屏/Doze 也能跑）
    public static void schedulePollAlarm(Context ctx) {
        scheduleAlarm(ctx, System.currentTimeMillis() + 25000L, ACTION_POLL_REPLY, 7);
    }

    // ---- 语音通道：录音上传队列 + 回复轮询播放 ----
    public static File voiceQueueDir(Context ctx) {
        File d = new File(ctx.getFilesDir(), "voice-queue");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    // 网关回送的语音结果：成功删文件+清退避+界面“已送达 ✓”；
    // 失败保留文件+记退避+界面“发送失败，已保留稍后重试”。
    // 结果可能在等待超时之后才到（上传慢/ack 迟到），照样处理：
    // 成功就删文件，避免下一轮把已入库的语音再发一遍。
    private void onVoiceResult(String name, boolean ok) {
        if (name == null || name.length() == 0) return;
        Object[] waiter = voiceResultWaiters.get(name);
        if (waiter != null) {
            waiter[1] = ok;
            ((java.util.concurrent.CountDownLatch) waiter[0]).countDown();
        }
        if (ok) {
            boolean deleted = deleteQueuedVoice(name);
            clearVoiceBackoff(name);
            Log.i(TAG, "voice-ok " + name + " deleted=" + deleted);
            setVoiceResult("已送达 ✓");
        } else {
            markVoiceBackoff(name);
            Log.i(TAG, "voice-fail " + name + " kept, retry after backoff");
            setVoiceResult("发送失败，已保留稍后重试");
        }
    }

    // 按文件名删队列文件（内部+外部队列目录都找）；只认 basename 防路径穿越
    private boolean deleteQueuedVoice(String name) {
        String base = new File(name).getName();
        boolean deleted = false;
        File f = new File(voiceQueueDir(this), base);
        if (f.exists()) deleted = f.delete() || deleted;
        File ext = getExternalFilesDir(null);
        if (ext != null) {
            File ef = new File(new File(ext, "voice-queue"), base);
            if (ef.exists()) deleted = ef.delete() || deleted;
        }
        return deleted;
    }

    // 语音年龄：优先解析文件名开头的毫秒时间戳（录制时刻），
    // 解析不了用文件修改时间。返回 -1 表示无法判定（不丢弃）。
    private static long voiceAgeMs(File f) {
        String name = f.getName();
        int dash = name.indexOf('-');
        if (dash > 0) {
            try {
                long ts = Long.parseLong(name.substring(0, dash));
                if (ts > 1000000000000L) return System.currentTimeMillis() - ts;
            } catch (Exception ignored) {}
        }
        long mtime = f.lastModified();
        return mtime > 0 ? System.currentTimeMillis() - mtime : -1;
    }

    // 失败退避持久化（进程被杀重启也不丢）：prefs 里存 "文件名=下次可重试时刻"
    private long voiceRetryNotBefore(String name) {
        String s = Store.prefs(this).getString("voiceRetryNotBefore", "");
        for (String part : s.split("\n")) {
            int eq = part.lastIndexOf('=');
            if (eq > 0 && part.substring(0, eq).equals(name)) {
                try { return Long.parseLong(part.substring(eq + 1)); }
                catch (Exception ignored) { return 0; }
            }
        }
        return 0;
    }

    private void markVoiceBackoff(String name) {
        long until = System.currentTimeMillis() + VOICE_RETRY_BACKOFF_MS;
        java.util.List<String> keep = new java.util.ArrayList<String>();
        String s = Store.prefs(this).getString("voiceRetryNotBefore", "");
        for (String part : s.split("\n")) {
            int eq = part.lastIndexOf('=');
            if (eq <= 0 || part.substring(0, eq).equals(name)) continue;
            try {
                // 顺手清掉已过期的退避记录，避免 prefs 无限长
                if (Long.parseLong(part.substring(eq + 1)) > System.currentTimeMillis()) {
                    keep.add(part);
                }
            } catch (Exception ignored) {}
        }
        keep.add(name + "=" + until);
        StringBuilder sb = new StringBuilder();
        for (String p : keep) sb.append(p).append('\n');
        Store.prefs(this).edit().putString("voiceRetryNotBefore", sb.toString()).apply();
        Log.i(TAG, "voice backoff " + name + " retry not before +" 
                + (VOICE_RETRY_BACKOFF_MS / 1000) + "s");
    }

    private void clearVoiceBackoff(String name) {
        String s = Store.prefs(this).getString("voiceRetryNotBefore", "");
        if (!s.contains(name)) return;
        StringBuilder sb = new StringBuilder();
        for (String part : s.split("\n")) {
            int eq = part.lastIndexOf('=');
            if (eq > 0 && !part.substring(0, eq).equals(name)) {
                sb.append(part).append('\n');
            }
        }
        Store.prefs(this).edit().putString("voiceRetryNotBefore", sb.toString()).apply();
    }

    private void uploadVoiceQueue() {
        // 防并发：20 秒循环/闹钟/录音完成/BLE 连上都会触发，同一文件不能发两遍
        if (!uploading.compareAndSet(false, true)) return;
        new Thread(new Runnable() {
            @Override public void run() {
              // 上传全程持锁（BLE 分帧 pump 靠主线程 Handler，息屏暂停即卡死）
              acquireUploadWakeLock();
              try {
                List<File> files = new ArrayList<File>();
                File[] a = voiceQueueDir(CollectService.this).listFiles();
                if (a != null) for (File f : a) if (f.getName().endsWith(".m4a")) files.add(f);
                File ext = getExternalFilesDir(null);
                if (ext != null) {
                    File eq = new File(ext, "voice-queue");
                    File[] b = eq.listFiles();
                    if (b != null) for (File f : b) if (f.getName().endsWith(".m4a")) files.add(f);
                }
                for (File f : files) {
                    acquireUploadWakeLock(); // 每条刷新 3 分钟上限，队列长也不中途睡
                    // 时效：超过 15 分钟的语音丢弃并给出结果，不再无限重试
                    long ageMs = voiceAgeMs(f);
                    if (ageMs > VOICE_TTL_MS) {
                        Log.i(TAG, "voice expired, discard " + f.getName()
                                + " ageMin=" + (ageMs / 60000));
                        f.delete();
                        clearVoiceBackoff(f.getName());
                        setVoiceResult("已过期丢弃");
                        continue;
                    }
                    // 退避：失败后至少间隔 60 秒再重试同一条
                    long notBefore = voiceRetryNotBefore(f.getName());
                    long nowMs = System.currentTimeMillis();
                    if (notBefore > nowMs) {
                        Log.i(TAG, "voice backoff skip " + f.getName()
                                + " retryInSec=" + ((notBefore - nowMs) / 1000));
                        continue;
                    }
                    if (f.length() < 1000) {
                        Log.i(TAG, "voice file too small (mic permission?), delete " + f.getName());
                        f.delete();
                        continue;
                    }
                    if (!hasMoov(f)) {
                        // 录音未正常收尾（无 moov/mdat 占位）的文件发过去也解不了，
                        // 改名 .bad 隔离不再重试，避免坏文件堵队列/反复上传。
                        File bad = new File(f.getParentFile(), f.getName() + ".bad");
                        Log.e(TAG, "voice file missing moov, quarantine "
                                + f.getName() + " bytes=" + f.length()
                                + " renamed=" + f.renameTo(bad));
                        continue;
                    }
                    // BLE 已连接优先走蓝牙（省 WiFi/热点电）；失败回退 HTTP，
                    // 手机端收到半截语音因无 voiceEnd 应丢弃，不会与 HTTP 重复入库。
                    // 端到端结果：BLE 分帧发完不算成功，必须等网关 voice-ok
                    // （网关完整收到并成功上传服务器）才删文件显示“已送达 ✓”；
                    // voice-fail/超时保留文件退避重试。HTTP 直传成功即服务器
                    // 已收到，同样算送达。
                    setVoiceResult("发送中…");
                    boolean sent = false;
                    if (ble != null && ble.isReady()) {
                        Object[] waiter = new Object[]{
                                new java.util.concurrent.CountDownLatch(1), null};
                        voiceResultWaiters.put(f.getName(), waiter);
                        boolean framesSent = ble.sendVoiceFile(f);
                        if (framesSent) {
                            acquireUploadWakeLock(); // 等结果期间别让 CPU 睡过去
                            Log.i(TAG, "ble frames sent, waiting voice result "
                                    + f.getName());
                            try {
                                boolean answered = ((java.util.concurrent.CountDownLatch)
                                        waiter[0]).await(VOICE_RESULT_TIMEOUT_MS,
                                        java.util.concurrent.TimeUnit.MILLISECONDS);
                                if (answered && Boolean.TRUE.equals(waiter[1])) {
                                    sent = true;
                                } else if (answered) {
                                    Log.i(TAG, "gateway voice-fail " + f.getName());
                                } else {
                                    Log.e(TAG, "voice result timeout "
                                            + (VOICE_RESULT_TIMEOUT_MS / 1000)
                                            + "s " + f.getName());
                                }
                            } catch (InterruptedException e) {
                                Log.e(TAG, "voice result wait interrupted " + f.getName());
                            }
                        } else {
                            Log.i(TAG, "ble voice send failed, fallback http " + f.getName());
                        }
                        voiceResultWaiters.remove(f.getName());
                    }
                    if (!sent) sent = uploadOneVoice(f);
                    if (sent) {
                        f.delete();
                        clearVoiceBackoff(f.getName());
                        Log.i(TAG, "voice delivered+deleted " + f.getName());
                        setVoiceResult("已送达 ✓");
                    } else {
                        markVoiceBackoff(f.getName());
                        Log.i(TAG, "voice send failed, keep queued " + f.getName());
                        setVoiceResult("发送失败，已保留稍后重试");
                    }
                }
              } finally {
                uploading.set(false);
                releaseUploadWakeLock();
              }
            }
        }).start();
    }

    // m4a 顶层 box 解析：必须有 moov 且每个 box 大小不越界。
    // 录音 finalize 前被上传/传输截断的文件没有 moov 或 mdat 大小是占位，
    // 服务端 ffmpeg 打不开，上传前在此拦截。
    public static boolean hasMoov(File f) {
        java.io.RandomAccessFile raf = null;
        try {
            long len = f.length();
            if (len < 16) return false;
            raf = new java.io.RandomAccessFile(f, "r");
            long off = 0;
            boolean found = false;
            byte[] hdr = new byte[8];
            while (off + 8 <= len) {
                raf.seek(off);
                raf.readFully(hdr);
                long size = ((hdr[0] & 0xFFL) << 24) | ((hdr[1] & 0xFFL) << 16)
                        | ((hdr[2] & 0xFFL) << 8) | (hdr[3] & 0xFFL);
                String type = new String(hdr, 4, 4, "US-ASCII");
                long headerLen = 8;
                if (size == 1) { // 64 位 largesize
                    if (off + 16 > len) return false;
                    byte[] ext = new byte[8];
                    raf.readFully(ext);
                    size = 0;
                    for (int i = 0; i < 8; i++) size = (size << 8) | (ext[i] & 0xFFL);
                    headerLen = 16;
                } else if (size == 0) { // box 延伸到文件尾
                    size = len - off;
                }
                if (size < headerLen || off + size > len) return false;
                if ("moov".equals(type)) found = true;
                off += size;
            }
            return found && off == len;
        } catch (Exception e) {
            Log.e(TAG, "hasMoov check fail " + f.getName() + ": " + e);
            return false;
        } finally {
            if (raf != null) try { raf.close(); } catch (Exception ignored) {}
        }
    }

    private boolean uploadOneVoice(File f) {
        try {
            String name = f.getName();
            String type = name.contains("-memo") ? "memo" : "voice";
            String url = Net.baseUrl(this) + "/watch-voice?type=" + type
                    + "&name=" + java.net.URLEncoder.encode(name, "UTF-8");
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "audio/mp4");
            conn.setRequestProperty("X-Lisa-Token", Config.TOKEN);
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode((int) f.length());
            OutputStream os = conn.getOutputStream();
            FileInputStream fis = new FileInputStream(f);
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) > 0) os.write(buf, 0, n);
            fis.close();
            os.close();
            int code = conn.getResponseCode();
            conn.disconnect();
            Log.i(TAG, "voice post " + name + " type=" + type + " -> " + code);
            return code >= 200 && code < 300;
        } catch (Exception e) {
            Log.e(TAG, "voice post fail: " + e);
            Net.invalidate();
            return false;
        }
    }

    public static volatile boolean playingReply = false; // 界面读它驱动头像朗读动画
    private volatile long playingSince = 0;
    private volatile String lastPlayedReplyId = null;
    private volatile boolean lastReplyViaBle = false;
    private volatile String pendingAckId = null;
    private volatile android.media.MediaPlayer currentPlayer = null;
    private volatile boolean pendingAckViaBle = false;

    private void pollReply() {
        // 播放完成回调可能丢失（录音打断/息屏），playingReply 卡死会让轮询永久停摆：超时强制复位
        if (playingReply && System.currentTimeMillis() - playingSince > 90000) {
            Log.i(TAG, "playingReply stuck >90s, force reset");
            playingReply = false;
            releaseReplyWakeLock(lastPlayedReplyId);
        }
        if (playingReply) return;
        // BLE 已连接：回复由网关经蓝牙推送，不再 HTTP 轮询（省电，也避免双通道重复下发）
        if (ble != null && ble.isReady()) return;
        new Thread(new Runnable() {
            @Override public void run() {
                PowerManager.WakeLock wl = null;
                try {
                    PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                    wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LisaWatch:poll");
                    wl.acquire(120000);
                    if (pendingAckId != null && !pendingAckViaBle) ackReplySync(pendingAckId);
                    HttpURLConnection conn = (HttpURLConnection) new URL(
                            Net.baseUrl(CollectService.this) + "/watch-voice/reply").openConnection();
                    conn.setConnectTimeout(8000);
                    conn.setReadTimeout(8000);
                    conn.setRequestProperty("X-Lisa-Token", Config.TOKEN);
                    int code = conn.getResponseCode();
                    if (code == 204) { conn.disconnect(); return; }
                    if (code != 200) {
                        Log.i(TAG, "reply poll -> " + code);
                        conn.disconnect();
                        return;
                    }
                    final String replyId = conn.getHeaderField("X-Reply-Id");
                    String textB64 = conn.getHeaderField("X-Reply-Text-B64");
                    String replyText = null;
                    if (textB64 != null) {
                        try {
                            replyText = new String(android.util.Base64.decode(textB64, android.util.Base64.DEFAULT), "UTF-8");
                            Store.addHistory(CollectService.this, System.currentTimeMillis(), replyText);
                            Log.i(TAG, "reply text saved to history: " + replyText);
                        } catch (Exception e) {
                            Log.i(TAG, "reply text decode fail: " + e.getMessage());
                        }
                    }
                    if (replyId != null && replyId.equals(lastPlayedReplyId)) {
                        // 已播过但 ack 没送达，服务器重发：只补 ack，不重播
                        conn.disconnect();
                        ackReplySync(replyId);
                        return;
                    }
                    // X-Reply-Audio: 1=body 是音频（兜底），0=纯文字回复 body 为空；老 receiver 无此头按有音频
                    String audioHdr = conn.getHeaderField("X-Reply-Audio");
                    boolean hasAudio = !"0".equals(audioHdr);
                    File out = null;
                    if (hasAudio) {
                        out = new File(getCacheDir(), "reply.m4a");
                        InputStream is = conn.getInputStream();
                        FileOutputStream fos = new FileOutputStream(out);
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = is.read(buf)) > 0) fos.write(buf, 0, n);
                        fos.close();
                        is.close();
                        Log.i(TAG, "reply downloaded id=" + replyId + " bytes=" + out.length());
                    }
                    conn.disconnect();
                    if (replyText != null && replyText.trim().length() > 0) {
                        // 文字优先：本地 TTS 立即朗读，音频只作兜底
                        final String ft = replyText;
                        final File fa = out;
                        handler.post(new Runnable() {
                            @Override public void run() { speakText(ft, replyId, fa, false); }
                        });
                    } else if (out != null) {
                        playReply(out, replyId);
                    } else {
                        ackReplySync(replyId);
                    }
                } catch (Exception e) {
                    Log.i(TAG, "reply poll fail: " + e.getMessage());
                    Net.invalidate();
                } finally {
                    if (wl != null && wl.isHeld()) wl.release();
                }
            }
        }).start();
    }

    private void playReply(File f, final String replyId) {
        acquireReplyWakeLock(replyId);
        playingReply = true;
        playingSince = System.currentTimeMillis();
        lastPlayedReplyId = replyId;
        try {
            android.os.Vibrator vib = (android.os.Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (vib != null) vib.vibrate(200);
        } catch (Exception ignored) {}
        try {
            android.media.AudioManager am =
                    (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
            am.setMode(android.media.AudioManager.MODE_NORMAL);
            am.setSpeakerphoneOn(true);
            final android.media.MediaPlayer mp = new android.media.MediaPlayer();
            currentPlayer = mp;
            mp.setWakeMode(CollectService.this, PowerManager.PARTIAL_WAKE_LOCK);
            mp.setAudioStreamType(android.media.AudioManager.STREAM_MUSIC);
            mp.setDataSource(f.getAbsolutePath());
            mp.setOnCompletionListener(new android.media.MediaPlayer.OnCompletionListener() {
                @Override public void onCompletion(android.media.MediaPlayer m) {
                    Log.i(TAG, "reply playback completed id=" + replyId);
                    m.release();
                    playingReply = false;
                    ackReply(replyId);
                }
            });
            mp.setOnErrorListener(new android.media.MediaPlayer.OnErrorListener() {
                @Override public boolean onError(android.media.MediaPlayer m, int what, int extra) {
                    Log.e(TAG, "reply playback error what=" + what + " extra=" + extra);
                    m.release();
                    playingReply = false;
                    ackReply(replyId);
                    return true;
                }
            });
            mp.prepare();
            mp.start();
            Log.i(TAG, "reply playback started id=" + replyId);
        } catch (Exception e) {
            Log.e(TAG, "playReply fail: " + e);
            playingReply = false;
            ackReply(replyId);
        }
    }

    private void ackReply(final String replyId) {
        ackReply(replyId, viaBleFor(replyId));
    }

    // ack 按回复来源选通道：BLE 回复回 ack 帧，HTTP 回复 POST ack。
    // 失败保留 pendingAckId，20 秒循环 / BLE 重连时补发。
    private void ackReply(final String replyId, final boolean viaBle) {
        if (replyId == null) return;
        pendingAckId = replyId;
        pendingAckViaBle = viaBle;
        if (viaBle) {
            if (ble != null && ble.isReady()) ble.sendAck(replyId);
            // 未连接：留 pending，重连时 retryPendingAck 补发
            // ack 帧入队后延迟释放回复锁，给 pump/onNotificationSent 留 CPU 时间
            handler.postDelayed(new Runnable() {
                @Override public void run() {
                    if (!playingReply) releaseReplyWakeLock(replyId);
                }
            }, 5000);
        } else {
            new Thread(new Runnable() {
                @Override public void run() {
                    ackReplySync(replyId);
                    if (!playingReply) releaseReplyWakeLock(replyId);
                }
            }).start();
        }
    }

    private void retryPendingAck() {
        final String id = pendingAckId;
        if (id == null) return;
        if (pendingAckViaBle) {
            if (ble != null && ble.isReady()) ble.sendAck(id);
        } else {
            new Thread(new Runnable() {
                @Override public void run() { ackReplySync(id); }
            }).start();
        }
    }

    // 同步 ack（调用方已在后台线程）；失败保留 pendingAckId，下次轮询先补 ack
    private void ackReplySync(String replyId) {
        if (replyId == null) return;
        try {
            String url = Net.baseUrl(CollectService.this) + "/watch-voice/reply/ack?id="
                    + java.net.URLEncoder.encode(replyId, "UTF-8");
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("X-Lisa-Token", Config.TOKEN);
            conn.setDoOutput(true);
            conn.getOutputStream().close();
            int code = conn.getResponseCode();
            Log.i(TAG, "reply ack " + replyId + " -> " + code);
            conn.disconnect();
            if (code >= 200 && code < 300 && replyId.equals(pendingAckId)) pendingAckId = null;
        } catch (Exception e) {
            Log.e(TAG, "ack fail: " + e);
            pendingAckId = replyId;
        }
    }

    @Override
    public void onDestroy() {
        releaseConnectWakeLock();
        releaseUploadWakeLock();
        replyWakeLockForId = null;
        try {
            PowerManager.WakeLock wl = wakeLockFor(false);
            if (wl.isHeld()) wl.release();
        } catch (Exception ignored) {}
        bleReadyForUi = false;
        if (ble != null) ble.stop();
        if (tts != null) { try { tts.stop(); tts.shutdown(); } catch (Exception ignored) {} }
        super.onDestroy();
        Log.i(TAG, "service destroyed");
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
