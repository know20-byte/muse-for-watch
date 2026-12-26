package com.lisa.watchprobe;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

// BLE GATT peripheral：手表广播服务，iPhone 网关 App 作 central 连接转发。
// 目的：外出时不依赖手表 WiFi / 手机热点（费电），语音与回复文字走蓝牙到手机，
// 再由手机转发给接收端；BLE 不可用时 CollectService 回退原 HTTP 上传队列/轮询。
//
// 协议（与 iOS 网关端约定，两端必须一致）：
//   Service  UUID: 4C495341-0001-4000-8000-000000000001
//   TX (手表→手机, notify): 4C495341-0002-4000-8000-000000000001
//   RX (手机→手表, write) : 4C495341-0003-4000-8000-000000000001
//   帧格式: [type:1][seq:2 BE][len:2 BE][payload, len ≤ 180]
//   type: 1=voiceStart(payload=UTF-8 文件名) 2=voiceChunk(录音字节)
//         3=voiceEnd(空)                    4=replyTextChunk(回复文字 UTF-8 字节，可切断多字节字符)
//         5=replyEnd(payload=UTF-8 replyId，可为空)
//         6=ack(payload=UTF-8 replyId)      7=ping(空)  8=status(UTF-8 状态串)
//   status 串约定：手表→手机 "ok queue=N"；手机→手表 "gateway ready"/"pong"，
//   以及语音送达结果 "voice-ok:<文件名>"（网关完整收到并成功上传服务器，
//   手表收到才删队列文件）/ "voice-fail:<文件名>"（上传失败，保留退避重试）。
//   seq 由发送方逐帧递增（16 位回绕），接收方只做丢帧日志，不重排（BLE 本身有序可靠）。
//
// 流控：同一时刻只发一帧 notify，等 onNotificationSent 回调再发下一帧，
// 避免小内存手表上蓝牙栈队列溢出丢帧。ack/status 走控制队列，优先于语音帧。
public class BleServer {
    private static final String TAG = "LisaBle";

    public static final UUID SERVICE_UUID =
            UUID.fromString("4C495341-0001-4000-8000-000000000001");
    public static final UUID TX_UUID =
            UUID.fromString("4C495341-0002-4000-8000-000000000001");
    public static final UUID RX_UUID =
            UUID.fromString("4C495341-0003-4000-8000-000000000001");
    private static final UUID CCCD_UUID =
            UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    public static final int TYPE_VOICE_START = 1;
    public static final int TYPE_VOICE_CHUNK = 2;
    public static final int TYPE_VOICE_END = 3;
    public static final int TYPE_REPLY_TEXT_CHUNK = 4;
    public static final int TYPE_REPLY_END = 5;
    public static final int TYPE_ACK = 6;
    public static final int TYPE_PING = 7;
    public static final int TYPE_STATUS = 8;

    public static final int MAX_PAYLOAD = 180;
    private static final int HEADER_LEN = 5;
    private static final int MAX_REPLY_BYTES = 64 * 1024;
    private static final long NOTIFY_TIMEOUT_MS = 5000;

    public interface Listener {
        // ready = 已连接且手机已订阅 TX notify（此时才能真正发帧）
        void onBleReadyChanged(boolean ready);
        // 回复文字拼完整（replyEnd 到达）；replyId 可能为空串生成的本地 id
        void onBleReplyText(String replyId, String text);
        // 手机 ping：服务层回一帧 status
        void onBlePing();
        // 手机发来的 status 串
        void onBleStatus(String status);
        // 手机发来的 ack（例如确认收到语音，payload 为文件名）
        void onBleAckReceived(String id);
        // 本端 ack 帧已确认发出（onNotificationSent 成功），可清 pending ack
        void onBleAckSent(String replyId);
    }

    private final Context ctx;
    private final Listener listener;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private BluetoothManager btManager;
    private BluetoothAdapter adapter;
    private BluetoothGattServer gattServer;
    private BluetoothGattCharacteristic txChar;
    private BluetoothLeAdvertiser advertiser;

    private volatile boolean running = false;
    private volatile boolean advertising = false;
    private volatile BluetoothDevice device = null;
    private volatile boolean notifyEnabled = false;
    private volatile int mtu = 23;
    private boolean receiverRegistered = false;
    // 黑屏自愈/状态对账（2026-12-25 实测：黑屏连不上、两边状态不一致）
    private volatile long advertisingSinceMs = 0;
    private volatile long connectedSinceMs = 0;
    private static final long ADV_RESTART_MS = 120000;      // 未连接时每 2 分钟重启广播
    private static final long NOTIFY_GRACE_MS = 12000;      // 连上 12 秒未订阅 notify 视为假连接
    // 进程重启后 iOS 还握着旧连接、不会重新订阅（2026-12-25 16:53 实测）：
    // 单 cancelConnection 断不掉这条僵尸 ACL，必须 close GATT server 硬重置，
    // iOS 才会收到 didDisconnect 并走 pending connect 重连。
    // GATT 卡死看门狗（2026-12-25 12:08 实测：连接就绪 queue=4 后写入超时，
    // 断开后服务消失、反复连不上，只能重启手表）
    private volatile long lastCallbackMs = 0;               // 任一 GATT 回调活动时间
    private volatile long lastHardResetMs = 0;
    private int zombieHardResetCount = 0;   // 僵尸连接连续硬重置次数
    private volatile long btCyclePendingSinceMs = 0; // 蓝牙开关循环进行中
    private volatile long lastBtCycleMs = 0;
    private int notifyTimeoutStreak = 0;                    // 连续 notify 无回调次数
    private int shortConnStreak = 0;                        // 连续短连接（连上即断、未订阅）次数
    private static final long STUCK_MS = 25000;             // 就绪+有待发但无回调活动判定卡死
    private static final long HARD_RESET_THROTTLE_MS = 180000; // 硬重置节流 3 分钟

    // ---- 发送队列（lock 保护）----
    private final Object lock = new Object();
    private final ArrayDeque<Frame> controlQueue = new ArrayDeque<Frame>();
    private final ArrayDeque<Frame> normalQueue = new ArrayDeque<Frame>();
    private Frame inFlight = null;
    private int inFlightGen = 0;
    private int txSeq = 0;

    // ---- 接收拼装 ----
    private final ByteArrayOutputStream replyBuf = new ByteArrayOutputStream();
    private final ByteArrayOutputStream preparedBuf = new ByteArrayOutputStream();
    private int lastRxSeq = -1;

    private static class Job {
        int remaining;
        volatile boolean failed = false;
        final CountDownLatch done = new CountDownLatch(1);
    }

    private static class Frame {
        byte[] data;
        Job job;        // 语音文件 job，控制帧为 null
        String ackId;   // ack 帧发出后回调用，其余为 null
        int retries;
    }

    public BleServer(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
    }

    public boolean isConnected() {
        return device != null;
    }

    // 已连接且已订阅 notify：语音优先走 BLE 的判据
    public boolean isReady() {
        return device != null && notifyEnabled && gattServer != null;
    }

    // ---------------------------------------------------------------- 生命周期

    public synchronized void start() {
        if (running) { ensureRunning(); return; }
        running = true;
        btManager = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        adapter = btManager != null ? btManager.getAdapter() : null;
        if (adapter == null) {
            Log.e(TAG, "no bluetooth adapter");
            return;
        }
        if (!receiverRegistered) {
            try {
                ctx.registerReceiver(btStateReceiver,
                        new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED));
                receiverRegistered = true;
            } catch (Exception e) {
                Log.e(TAG, "register bt receiver fail: " + e);
            }
        }
        openServerAndAdvertise();
    }

    // 看门狗入口：CollectService 每 20 秒循环 + 25 秒 exact alarm 调一次，
    // 蓝牙被关/广播失败/服务被系统回收后自愈，并做状态对账。
    public void ensureRunning() {
        if (!running) { start(); return; }
        if (adapter == null) return;
        long now = System.currentTimeMillis();
        try {
            if (!adapter.isEnabled()) {
                if (btCyclePendingSinceMs > 0 && now - btCyclePendingSinceMs > 4000) {
                    Log.i(TAG, "bt cycle: re-enable bluetooth");
                    btCyclePendingSinceMs = 0;
                    try { adapter.enable(); } catch (Exception e) {
                        Log.e(TAG, "bt enable fail: " + e);
                    }
                }
                return;
            }
        } catch (SecurityException e) {
            return;
        }
        // 状态对账日志：黑屏连不上时靠它看清卡在哪一环
        Log.i(TAG, "ensureRunning adv=" + advertising
                + " connected=" + (device != null)
                + " notify=" + notifyEnabled + " ready=" + isReady());
        // 卡死看门狗：已就绪且有待发帧，但 GATT 回调长时间无任何活动
        // （notify 无回调/写无响应），判定蓝牙栈假死，硬重置 server。
        if (isReady() && lastCallbackMs > 0 && now - lastCallbackMs > STUCK_MS) {
            boolean pending;
            synchronized (lock) {
                pending = inFlight != null || !controlQueue.isEmpty() || !normalQueue.isEmpty();
            }
            if (pending) {
                Log.e(TAG, "gatt stuck: ready+pending but no callback for "
                        + (now - lastCallbackMs) + "ms, hard reset");
                hardReset("stuck ready+pending");
                return;
            }
        }
        // 假连接：已连接但迟迟不订阅 notify（手机以为连上、手表发不了帧），
        // 主动断开清状态并重新广播，让手机走完整重连流程。
        if (device != null && !notifyEnabled && connectedSinceMs > 0
                && now - connectedSinceMs > NOTIFY_GRACE_MS) {
            Log.e(TAG, "connected but notify not enabled >12s (zombie ACL?)");
            if (zombieHardResetCount >= 1
                    && now - lastBtCycleMs > 600000) {
                // 硬重置关 GATT server 也断不掉僵尸 ACL（2026-12-25 16:57 实测：
                // 重开 server 立刻又报 connected、iOS 不重新订阅）。
                // 最后手段：开关一次蓝牙，逼 iOS didDisconnect 后走 pending connect。
                zombieHardResetCount = 0;
                btCycle();
            } else {
                zombieHardResetCount++;
                hardReset("notify not enabled (zombie connection)", 60000);
            }
            return;
        }
        if (gattServer == null || (device == null && !advertising)) {
            openServerAndAdvertise();
            return;
        }
        // 广播假死自愈：advertising 标志为 true 但系统可能已在黑屏时暂停广播，
        // 未连接时每 2 分钟 stop+start 一次（连接中不打断）。
        if (device == null && advertising && advertisingSinceMs > 0
                && now - advertisingSinceMs > ADV_RESTART_MS) {
            // 广播 2 分钟没人连：可能 iOS 还握着僵尸连接以为已连接、根本不扫描。
            // 只重启广播清不掉它，硬重置 GATT server 逼 iOS didDisconnect 后重连。
            Log.i(TAG, "advertising unconnected >2min, hard reset server");
            hardReset("advertising unconnected", ADV_RESTART_MS);
        }
    }

    // 硬重置：close 并重开 GATT server + 重新广播。用于蓝牙栈假死
    // （服务消失/回调停摆）自愈；节流避免循环重启耗电。
    // 开关蓝牙清僵尸 ACL：disable 后由 ensureRunning/定时器在 4 秒后 enable，
    // STATE_ON 回调再开 GATT server + 广播。10 分钟节流，避免反复开关耗电。
    private void btCycle() {
        long now = System.currentTimeMillis();
        lastBtCycleMs = now;
        btCyclePendingSinceMs = now;
        Log.e(TAG, "bt cycle: disable bluetooth to drop zombie ACL");
        stopAdvertising();
        failAllQueued("bt cycle");
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                if (btCyclePendingSinceMs > 0 && adapter != null && !adapter.isEnabled()) {
                    Log.i(TAG, "bt cycle: re-enable bluetooth (timer)");
                    btCyclePendingSinceMs = 0;
                    try { adapter.enable(); } catch (Exception e) {
                        Log.e(TAG, "bt enable fail: " + e);
                    }
                }
            }
        }, 4000);
        try {
            if (adapter != null) adapter.disable();
        } catch (Exception e) {
            Log.e(TAG, "bt disable fail: " + e);
            btCyclePendingSinceMs = 0;
        }
    }

    private void hardReset(String why) { hardReset(why, HARD_RESET_THROTTLE_MS); }

    private void hardReset(String why, long throttleMs) {
        long now = System.currentTimeMillis();
        synchronized (this) {
            if (now - lastHardResetMs < throttleMs) {
                Log.i(TAG, "hard reset throttled (" + why + ")");
                return;
            }
            lastHardResetMs = now;
        }
        Log.e(TAG, "hard reset gatt server: " + why);
        stopAdvertising();
        BluetoothDevice dev = device;
        device = null;
        notifyEnabled = false;
        connectedSinceMs = 0;
        mtu = 23;
        notifyTimeoutStreak = 0;
        shortConnStreak = 0;
        failAllQueued("hard reset " + why);
        synchronized (this) {
            if (gattServer != null) {
                if (dev != null) {
                    try { gattServer.cancelConnection(dev); } catch (Exception ignored) {}
                }
                try { gattServer.close(); } catch (Exception ignored) {}
                gattServer = null;
            }
        }
        if (listener != null) {
            handler.post(new Runnable() {
                @Override public void run() { listener.onBleReadyChanged(false); }
            });
        }
        // 等栈释放旧 server 再重开，避免 addService 冲突
        handler.postDelayed(new Runnable() {
            @Override public void run() { openServerAndAdvertise(); }
        }, 1000);
    }

    public synchronized void stop() {
        running = false;
        if (receiverRegistered) {
            try { ctx.unregisterReceiver(btStateReceiver); } catch (Exception ignored) {}
            receiverRegistered = false;
        }
        stopAdvertising();
        failAllQueued("stop");
        if (gattServer != null) {
            try { gattServer.close(); } catch (Exception ignored) {}
            gattServer = null;
        }
        device = null;
        notifyEnabled = false;
    }

    private final BroadcastReceiver btStateReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
            Log.i(TAG, "bluetooth state=" + state);
            if (state == BluetoothAdapter.STATE_ON) {
                // 栈刚起来，等一秒再开 server/广播
                handler.postDelayed(new Runnable() {
                    @Override public void run() { ensureRunning(); }
                }, 1000);
            } else if (state == BluetoothAdapter.STATE_OFF
                    || state == BluetoothAdapter.STATE_TURNING_OFF) {
                advertising = false;
                device = null;
                notifyEnabled = false;
                connectedSinceMs = 0;
                mtu = 23;
                failAllQueued("bluetooth off");
                if (gattServer != null) {
                    try { gattServer.close(); } catch (Exception ignored) {}
                    gattServer = null;
                }
                if (listener != null) listener.onBleReadyChanged(false);
            }
        }
    };

    private synchronized void openServerAndAdvertise() {
        if (!running || adapter == null) return;
        try {
            if (!adapter.isEnabled()) {
                Log.i(TAG, "bluetooth off, wait for STATE_ON");
                return;
            }
        } catch (SecurityException e) {
            Log.e(TAG, "bluetooth permission: " + e);
            return;
        }
        if (gattServer == null) {
            try {
                gattServer = btManager.openGattServer(ctx, gattCallback);
            } catch (Exception e) {
                Log.e(TAG, "openGattServer fail: " + e);
                gattServer = null;
                return;
            }
            if (gattServer == null) {
                Log.e(TAG, "openGattServer returned null");
                return;
            }
            BluetoothGattService service =
                    new BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY);

            txChar = new BluetoothGattCharacteristic(TX_UUID,
                    BluetoothGattCharacteristic.PROPERTY_NOTIFY
                            | BluetoothGattCharacteristic.PROPERTY_READ,
                    BluetoothGattCharacteristic.PERMISSION_READ);
            BluetoothGattDescriptor cccd = new BluetoothGattDescriptor(CCCD_UUID,
                    BluetoothGattDescriptor.PERMISSION_READ
                            | BluetoothGattDescriptor.PERMISSION_WRITE);
            txChar.addDescriptor(cccd);
            service.addCharacteristic(txChar);

            BluetoothGattCharacteristic rxChar = new BluetoothGattCharacteristic(RX_UUID,
                    BluetoothGattCharacteristic.PROPERTY_WRITE
                            | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                    BluetoothGattCharacteristic.PERMISSION_WRITE);
            service.addCharacteristic(rxChar);

            boolean ok = gattServer.addService(service);
            Log.i(TAG, "gatt server open, addService=" + ok
                    + " multiAdv=" + adapter.isMultipleAdvertisementSupported());
            // addService 是异步的：等 onServiceAdded 再广播，
            // 否则手机可能在服务就绪前连上，服务发现拿到空数据库并缓存。
            return;
        }
        startAdvertising();
    }

    // ---------------------------------------------------------------- 广播

    private final AdvertiseCallback advertiseCallback = new AdvertiseCallback() {
        @Override public void onStartSuccess(AdvertiseSettings settingsInEffect) {
            advertising = true;
            advertisingSinceMs = System.currentTimeMillis();
            Log.i(TAG, "advertising started");
        }
        @Override public void onStartFailure(int errorCode) {
            advertising = false;
            Log.e(TAG, "advertising failed error=" + errorCode);
            // 常见原因：广播槽被占/蓝牙刚切换，延迟重试；看门狗也会兜底
            if (running && device == null) {
                handler.postDelayed(new Runnable() {
                    @Override public void run() { ensureRunning(); }
                }, 5000);
            }
        }
    };

    private synchronized void startAdvertising() {
        if (!running || advertising || device != null || adapter == null) return;
        // 乐观置位防并发重复请求（onStartSuccess 前 advertising 仍为 false，
        // 双请求会报 ADVERTISE_FAILED_ALREADY_STARTED）；失败回调里清掉。
        advertising = true;
        try {
            if (!adapter.isEnabled()) { advertising = false; return; }
            advertiser = adapter.getBluetoothLeAdvertiser();
            if (advertiser == null) {
                Log.e(TAG, "no LE advertiser (peripheral mode unsupported?)");
                advertising = false;
                return;
            }
            // 未连接时低延迟广播：黑屏待机时手机扫描/连接窗口短，
            // BALANCED 的广播间隔容易错过 iOS 后台扫描；连上即停广播，
            // 低延迟的额外耗电只发生在未连接期间。
            AdvertiseSettings settings = new AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                    .setConnectable(true)
                    .setTimeout(0)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                    .build();
            // 只广播 service UUID，不带设备名（省电，也避免泄露手表蓝牙名）
            AdvertiseData data = new AdvertiseData.Builder()
                    .setIncludeDeviceName(false)
                    .setIncludeTxPowerLevel(false)
                    .addServiceUuid(new ParcelUuid(SERVICE_UUID))
                    .build();
            AdvertiseData scanResponse = new AdvertiseData.Builder()
                    .setIncludeDeviceName(false)
                    .setIncludeTxPowerLevel(false)
                    .build();
            advertisingSinceMs = System.currentTimeMillis();
            advertiser.startAdvertising(settings, data, scanResponse, advertiseCallback);
            Log.i(TAG, "advertising requested");
        } catch (Exception e) {
            Log.e(TAG, "startAdvertising fail: " + e);
            advertising = false;
        }
    }

    private synchronized void stopAdvertising() {
        if (advertiser != null && advertising) {
            try { advertiser.stopAdvertising(advertiseCallback); } catch (Exception ignored) {}
        }
        advertising = false;
    }

    // ---------------------------------------------------------------- 发送

    private byte[] buildFrame(int type, byte[] payload, int off, int len) {
        if (len > MAX_PAYLOAD) len = MAX_PAYLOAD;
        byte[] frame = new byte[HEADER_LEN + len];
        synchronized (lock) {
            int seq = txSeq;
            txSeq = (txSeq + 1) & 0xFFFF;
            frame[0] = (byte) type;
            frame[1] = (byte) (seq >> 8);
            frame[2] = (byte) seq;
        }
        frame[3] = (byte) (len >> 8);
        frame[4] = (byte) len;
        if (len > 0) System.arraycopy(payload, off, frame, HEADER_LEN, len);
        return frame;
    }

    private void enqueue(Frame f, boolean control) {
        synchronized (lock) {
            if (control) controlQueue.addLast(f);
            else normalQueue.addLast(f);
        }
        pump();
    }

    // 流控核心：一帧在飞，等 onNotificationSent 再发下一帧
    private void pump() {
        Frame f;
        BluetoothDevice dev;
        BluetoothGattServer server;
        int gen;
        synchronized (lock) {
            if (inFlight != null) return;
            if (!isReady()) return;
            f = !controlQueue.isEmpty() ? controlQueue.pollFirst() : normalQueue.pollFirst();
            if (f == null) return;
            inFlight = f;
            gen = ++inFlightGen;
            dev = device;
            server = gattServer;
        }
        boolean ok = false;
        try {
            txChar.setValue(f.data);
            ok = server.notifyCharacteristicChanged(dev, txChar, false);
        } catch (Exception e) {
            Log.e(TAG, "notify exception type=" + (f.data[0] & 0xFF)
                    + " frameLen=" + f.data.length + " mtu=" + mtu + " err=" + e);
        }
        if (!ok) {
            // 诊断：分片断点定位靠这行（type/帧长/mtu/重试次数）
            Log.e(TAG, "notify returned false type=" + (f.data[0] & 0xFF)
                    + " frameLen=" + f.data.length + " mtu=" + mtu
                    + " retries=" + f.retries + " ready=" + isReady());
            // 栈忙/未订阅：放回队首延迟重试，超过上限判定失败
            synchronized (lock) {
                if (inFlight == f) inFlight = null;
                f.retries++;
                if (f.retries <= 20 && isReady()) {
                    if (f.job == null) controlQueue.addFirst(f);
                    else normalQueue.addFirst(f);
                } else {
                    failFrameLocked(f);
                    return;
                }
            }
            handler.postDelayed(new Runnable() {
                @Override public void run() { pump(); }
            }, 200);
            return;
        }
        // onNotificationSent 丢失看门狗：超时按失败处理，避免队列永久卡死
        final Frame sent = f;
        final int sentGen = gen;
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                synchronized (lock) {
                    if (inFlight == sent && inFlightGen == sentGen) {
                        Log.e(TAG, "notification timeout, fail frame type="
                                + (sent.data[0] & 0xFF)
                                + " frameLen=" + sent.data.length + " mtu=" + mtu
                                + " jobRemaining="
                                + (sent.job == null ? -1 : sent.job.remaining));
                        inFlight = null;
                        failFrameLocked(sent);
                        if (++notifyTimeoutStreak >= 3) {
                            notifyTimeoutStreak = 0;
                            hardReset("notify timeout x3");
                            return;
                        }
                    } else {
                        return;
                    }
                }
                pump();
            }
        }, NOTIFY_TIMEOUT_MS);
    }

    // 调用方须持有 lock
    private void failFrameLocked(Frame f) {
        Job job = f.job;
        if (job == null || job.failed) return;
        job.failed = true;
        // 语音 job 一帧失败即整文件失败：清掉它剩余的帧，手机端因收不到 voiceEnd 应丢弃半截文件
        purgeJobLocked(normalQueue, job);
        purgeJobLocked(controlQueue, job);
        job.done.countDown();
    }

    private void purgeJobLocked(ArrayDeque<Frame> q, Job job) {
        Iterator<Frame> it = q.iterator();
        while (it.hasNext()) {
            if (it.next().job == job) it.remove();
        }
    }

    private void failAllQueued(String why) {
        List<Job> jobs = new ArrayList<Job>();
        synchronized (lock) {
            if (inFlight != null) {
                if (inFlight.job != null) jobs.add(inFlight.job);
                inFlight = null;
                inFlightGen++;
            }
            for (Frame f : normalQueue) if (f.job != null && !jobs.contains(f.job)) jobs.add(f.job);
            for (Frame f : controlQueue) if (f.job != null && !jobs.contains(f.job)) jobs.add(f.job);
            normalQueue.clear();
            controlQueue.clear();
        }
        for (Job j : jobs) {
            if (!j.failed) {
                j.failed = true;
                j.done.countDown();
            }
        }
        if (!jobs.isEmpty()) Log.i(TAG, "failed " + jobs.size() + " job(s): " + why);
    }

    // 同步发送一个录音文件（阻塞调用线程，须在后台线程调用）。
    // 返回 true 只代表 voiceStart/全部 chunk/voiceEnd 均已 notify 发出，
    // 不代表送达：调用方还要等网关 status "voice-ok:<文件名>" 才删文件；
    // 失败返回 false，调用方保留文件走 HTTP 回退/退避重试
    // （手机端收到半截语音时因无 voiceEnd 应丢弃并回 voice-fail）。
    public boolean sendVoiceFile(File file) {
        if (!isReady()) return false;
        // 等 MTU 协商（iOS central 连接后会自动发起）：MTU=23 时每帧只能带 15 字节
        long waitUntil = System.currentTimeMillis() + 1500;
        while (mtu <= 23 && System.currentTimeMillis() < waitUntil && isReady()) {
            try { Thread.sleep(100); } catch (InterruptedException e) { break; }
        }
        if (!isReady()) return false;

        byte[] bytes;
        try {
            bytes = readAll(file);
        } catch (Exception e) {
            Log.e(TAG, "read voice file fail: " + e);
            return false;
        }
        int payloadSize = Math.min(MAX_PAYLOAD, Math.max(1, mtu - 3 - HEADER_LEN));
        byte[] nameBytes;
        try {
            nameBytes = file.getName().getBytes("UTF-8");
        } catch (Exception e) {
            nameBytes = new byte[0];
        }

        Job job = new Job();
        List<Frame> frames = new ArrayList<Frame>();
        frames.add(jobFrame(TYPE_VOICE_START, nameBytes, 0, nameBytes.length, job));
        for (int off = 0; off < bytes.length; off += payloadSize) {
            int len = Math.min(payloadSize, bytes.length - off);
            frames.add(jobFrame(TYPE_VOICE_CHUNK, bytes, off, len, job));
        }
        frames.add(jobFrame(TYPE_VOICE_END, new byte[0], 0, 0, job));
        job.remaining = frames.size();

        long sendStartMs = System.currentTimeMillis();
        Log.i(TAG, "ble send voice " + file.getName() + " bytes=" + bytes.length
                + " frames=" + frames.size() + " mtu=" + mtu + " payload=" + payloadSize);
        synchronized (lock) {
            for (Frame f : frames) normalQueue.addLast(f);
        }
        pump();

        long timeoutMs = Math.min(180000L, 30000L + frames.size() * 250L);
        boolean finished;
        try {
            finished = job.done.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            finished = false;
        }
        if (!finished) {
            Log.e(TAG, "ble send voice timeout " + file.getName()
                    + " frames=" + frames.size() + " remaining=" + job.remaining
                    + " mtu=" + mtu + " payload=" + payloadSize
                    + " elapsedMs=" + (System.currentTimeMillis() - sendStartMs));
            synchronized (lock) {
                if (inFlight != null && inFlight.job == job) {
                    inFlight = null;
                    inFlightGen++;
                }
                failFrameLocked(frames.get(0));
            }
            pump();
            return false;
        }
        boolean ok = !job.failed;
        Log.i(TAG, "ble send voice frames " + (ok ? "sent " : "failed ") + file.getName()
                + " frames=" + frames.size() + " remaining=" + job.remaining
                + " mtu=" + mtu + " payload=" + payloadSize
                + " elapsedMs=" + (System.currentTimeMillis() - sendStartMs));
        return ok;
    }

    private Frame jobFrame(int type, byte[] payload, int off, int len, Job job) {
        Frame f = new Frame();
        f.data = buildFrame(type, payload, off, len);
        f.job = job;
        return f;
    }

    private static byte[] readAll(File file) throws Exception {
        FileInputStream fis = new FileInputStream(file);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream((int) file.length());
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } finally {
            fis.close();
        }
    }

    // ack 帧（控制队列优先）；发出确认后回调 onBleAckSent
    public boolean sendAck(String replyId) {
        if (!isReady() || replyId == null) return false;
        Frame f = new Frame();
        f.data = buildFrame(TYPE_ACK, utf8(replyId), 0, utf8(replyId).length);
        f.ackId = replyId;
        enqueue(f, true);
        return true;
    }

    public boolean sendStatus(String status) {
        if (!isReady()) return false;
        byte[] p = utf8(status == null ? "" : status);
        Frame f = new Frame();
        f.data = buildFrame(TYPE_STATUS, p, 0, p.length);
        enqueue(f, true);
        return true;
    }

    public boolean sendPing() {
        if (!isReady()) return false;
        Frame f = new Frame();
        f.data = buildFrame(TYPE_PING, new byte[0], 0, 0);
        enqueue(f, true);
        return true;
    }

    private static byte[] utf8(String s) {
        try {
            byte[] b = s.getBytes("UTF-8");
            if (b.length > MAX_PAYLOAD) {
                byte[] t = new byte[MAX_PAYLOAD];
                System.arraycopy(b, 0, t, 0, MAX_PAYLOAD);
                return t;
            }
            return b;
        } catch (Exception e) {
            return new byte[0];
        }
    }

    // 连接认领：进程重启/假连接重置后，系统可能保留旧连接直接送来写/订阅
    // 回调而不再发 STATE_CONNECTED（2026-12-25 实测 notify 已订阅但
    // device=null、ready 永远 false）。收到任一 GATT 回调即认领该设备。
    private void adoptDevice(BluetoothDevice dev) {
        if (dev != null && device == null) {
            device = dev;
            connectedSinceMs = System.currentTimeMillis();
            Log.i(TAG, "adopted connection from gatt callback");
            stopAdvertising();
        }
    }

    // ---------------------------------------------------------------- GATT 回调

    private final BluetoothGattServerCallback gattCallback = new BluetoothGattServerCallback() {
        @Override
        public void onConnectionStateChange(BluetoothDevice dev, int status, int newState) {
            lastCallbackMs = System.currentTimeMillis();
            Log.i(TAG, "connection state=" + newState + " status=" + status);
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                device = dev;
                notifyEnabled = false;
                connectedSinceMs = System.currentTimeMillis();
                mtu = 23;
                lastRxSeq = -1;
                synchronized (replyBuf) { replyBuf.reset(); }
                stopAdvertising(); // 单连接：连上后停广播，断开再恢复
                // 已连接但未订阅还不能发帧，UI 先按未就绪显示，避免状态不一致
                postReadyChanged(false);
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                // 短连接连击：连上几秒就断且从未订阅 = 手机找不到服务，
                // 多半 GATT 数据库假死，硬重置重开 server。
                boolean shortConn = connectedSinceMs > 0
                        && System.currentTimeMillis() - connectedSinceMs < 10000
                        && !notifyEnabled;
                if (shortConn && ++shortConnStreak >= 3) {
                    shortConnStreak = 0;
                    device = null;
                    notifyEnabled = false;
                    connectedSinceMs = 0;
                    failAllQueued("short conn streak");
                    hardReset("short conn x3 (service missing?)");
                    return;
                }
                if (!shortConn) shortConnStreak = 0;
                device = null;
                notifyEnabled = false;
                connectedSinceMs = 0;
                mtu = 23;
                lastRxSeq = -1;
                synchronized (replyBuf) { replyBuf.reset(); }
                synchronized (preparedBuf) { preparedBuf.reset(); }
                failAllQueued("disconnected");
                // 无论之前是否 ready 都通知：服务层据此持连接 WakeLock 等重连，
                // UI 状态也立刻刷新，不留 desync。
                postReadyChanged(false);
                // 断线自动重新广播，等手机重连
                handler.postDelayed(new Runnable() {
                    @Override public void run() { startAdvertising(); }
                }, 500);
            }
        }

        @Override
        public void onServiceAdded(int status, BluetoothGattService service) {
            Log.i(TAG, "service added status=" + status);
            if (status == BluetoothGatt.GATT_SUCCESS) startAdvertising();
        }

        @Override
        public void onMtuChanged(BluetoothDevice dev, int newMtu) {
            lastCallbackMs = System.currentTimeMillis();
            adoptDevice(dev);
            mtu = newMtu;
            Log.i(TAG, "mtu=" + newMtu);
        }

        @Override
        public void onNotificationSent(BluetoothDevice dev, int status) {
            lastCallbackMs = System.currentTimeMillis();
            if (status == BluetoothGatt.GATT_SUCCESS) notifyTimeoutStreak = 0;
            Frame done;
            synchronized (lock) {
                done = inFlight;
                inFlight = null;
                inFlightGen++;
                if (done != null && done.job != null) {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        if (--done.job.remaining <= 0 && !done.job.failed) {
                            done.job.done.countDown();
                        }
                    } else {
                        Log.e(TAG, "notification sent status=" + status
                                + " type=" + (done.data[0] & 0xFF)
                                + " frameLen=" + done.data.length + " mtu=" + mtu
                                + " jobRemaining=" + done.job.remaining);
                        failFrameLocked(done);
                    }
                } else if (done != null && status != BluetoothGatt.GATT_SUCCESS) {
                    Log.e(TAG, "notification sent status=" + status
                            + " type=" + (done.data[0] & 0xFF)
                            + " frameLen=" + done.data.length + " mtu=" + mtu);
                }
            }
            if (done != null && done.ackId != null
                    && status == BluetoothGatt.GATT_SUCCESS && listener != null) {
                final String ackId = done.ackId;
                handler.post(new Runnable() {
                    @Override public void run() { listener.onBleAckSent(ackId); }
                });
            }
            pump();
        }

        @Override
        public void onCharacteristicReadRequest(BluetoothDevice dev, int requestId,
                                                int offset, BluetoothGattCharacteristic ch) {
            lastCallbackMs = System.currentTimeMillis();
            // TX 只作 notify，读返回空
            respond(dev, requestId, BluetoothGatt.GATT_SUCCESS, offset, new byte[0]);
        }

        @Override
        public void onCharacteristicWriteRequest(BluetoothDevice dev, int requestId,
                                                 BluetoothGattCharacteristic ch,
                                                 boolean preparedWrite, boolean responseNeeded,
                                                 int offset, byte[] value) {
            lastCallbackMs = System.currentTimeMillis();
            lastCallbackMs = System.currentTimeMillis();
            adoptDevice(dev);
            if (!RX_UUID.equals(ch.getUuid())) {
                if (responseNeeded) {
                    respond(dev, requestId, BluetoothGatt.GATT_WRITE_NOT_PERMITTED, offset, null);
                }
                return;
            }
            if (preparedWrite) {
                // 长写（payload 超过 MTU 时 iOS 可能用 prepared write）：先攒，execute 时解析
                synchronized (preparedBuf) {
                    if (value != null) preparedBuf.write(value, 0, value.length);
                }
                if (responseNeeded) respond(dev, requestId, BluetoothGatt.GATT_SUCCESS, offset, value);
                return;
            }
            // 先回响应再异步处理：回调线程同步做历史存储/TTS/上传触发
            // 一旦阻塞，手机端写超时并断开（2026-12-25 实测）。
            if (responseNeeded) {
                respond(dev, requestId, BluetoothGatt.GATT_SUCCESS, offset, null);
            }
            if (value != null) {
                final byte[] copy = value.clone();
                handler.post(new Runnable() {
                    @Override public void run() { handleRx(copy); }
                });
            }
        }

        @Override
        public void onExecuteWrite(BluetoothDevice dev, int requestId, boolean execute) {
            lastCallbackMs = System.currentTimeMillis();
            byte[] all;
            synchronized (preparedBuf) {
                all = preparedBuf.toByteArray();
                preparedBuf.reset();
            }
            respond(dev, requestId, BluetoothGatt.GATT_SUCCESS, 0, null);
            if (execute && all.length > 0) {
                final byte[] copy = all;
                handler.post(new Runnable() {
                    @Override public void run() { handleRx(copy); }
                });
            }
        }

        @Override
        public void onDescriptorReadRequest(BluetoothDevice dev, int requestId, int offset,
                                            BluetoothGattDescriptor descriptor) {
            lastCallbackMs = System.currentTimeMillis();
            byte[] v = notifyEnabled
                    ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    : BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE;
            respond(dev, requestId, BluetoothGatt.GATT_SUCCESS, offset, v);
        }

        @Override
        public void onDescriptorWriteRequest(BluetoothDevice dev, int requestId,
                                             BluetoothGattDescriptor descriptor,
                                             boolean preparedWrite, boolean responseNeeded,
                                             int offset, byte[] value) {
            adoptDevice(dev);
            if (CCCD_UUID.equals(descriptor.getUuid()) && value != null && value.length >= 1) {
                boolean enable = (value[0] & 0x01) != 0;
                if (enable) zombieHardResetCount = 0;
                boolean wasReady = isReady();
                notifyEnabled = enable;
                Log.i(TAG, "notify " + (enable ? "enabled" : "disabled"));
                if (responseNeeded) {
                    respond(dev, requestId, BluetoothGatt.GATT_SUCCESS, offset, value);
                }
                boolean nowReady = isReady();
                if (nowReady != wasReady) postReadyChanged(nowReady);
                if (enable) pump();
                return;
            }
            if (responseNeeded) {
                respond(dev, requestId, BluetoothGatt.GATT_FAILURE, offset, null);
            }
        }
    };

    // listener 回调一律投递主线程：GATT 回调线程不做任何重活
    private void postReadyChanged(final boolean ready) {
        if (listener == null) return;
        handler.post(new Runnable() {
            @Override public void run() { listener.onBleReadyChanged(ready); }
        });
    }

    private void respond(BluetoothDevice dev, int requestId, int status, int offset, byte[] value) {
        BluetoothGattServer server = gattServer;
        if (server == null) return;
        try {
            server.sendResponse(dev, requestId, status, offset, value);
        } catch (Exception e) {
            Log.e(TAG, "sendResponse fail: " + e);
        }
    }

    // 解析一包 RX 写（通常一帧，容忍多帧拼接）。返回 false 表示帧格式错误。
    private boolean handleRx(byte[] value) {
        int off = 0;
        boolean ok = true;
        while (off < value.length) {
            if (value.length - off < HEADER_LEN) {
                Log.e(TAG, "rx short frame len=" + (value.length - off));
                return false;
            }
            int type = value[off] & 0xFF;
            int seq = ((value[off + 1] & 0xFF) << 8) | (value[off + 2] & 0xFF);
            int len = ((value[off + 3] & 0xFF) << 8) | (value[off + 4] & 0xFF);
            if (len > MAX_PAYLOAD || value.length - off - HEADER_LEN < len) {
                Log.e(TAG, "rx bad len=" + len + " type=" + type);
                return false;
            }
            if (lastRxSeq >= 0 && seq != ((lastRxSeq + 1) & 0xFFFF)) {
                Log.i(TAG, "rx seq gap last=" + lastRxSeq + " now=" + seq);
            }
            lastRxSeq = seq;
            byte[] payload = new byte[len];
            System.arraycopy(value, off + HEADER_LEN, payload, 0, len);
            dispatch(type, payload);
            off += HEADER_LEN + len;
        }
        return ok;
    }

    private void dispatch(int type, byte[] payload) {
        switch (type) {
            case TYPE_REPLY_TEXT_CHUNK:
                synchronized (replyBuf) {
                    if (replyBuf.size() + payload.length > MAX_REPLY_BYTES) {
                        Log.e(TAG, "reply too large, reset buffer");
                        replyBuf.reset();
                    } else {
                        replyBuf.write(payload, 0, payload.length);
                    }
                }
                break;
            case TYPE_REPLY_END: {
                String text;
                synchronized (replyBuf) {
                    try {
                        text = new String(replyBuf.toByteArray(), "UTF-8");
                    } catch (Exception e) {
                        text = "";
                    }
                    replyBuf.reset();
                }
                String replyId = decodeUtf8(payload).trim();
                if (replyId.length() == 0) replyId = "ble-" + System.currentTimeMillis();
                Log.i(TAG, "ble reply id=" + replyId + " chars=" + text.length());
                if (listener != null) listener.onBleReplyText(replyId, text);
                break;
            }
            case TYPE_ACK:
                if (listener != null) listener.onBleAckReceived(decodeUtf8(payload).trim());
                break;
            case TYPE_PING:
                if (listener != null) listener.onBlePing();
                break;
            case TYPE_STATUS:
                if (listener != null) listener.onBleStatus(decodeUtf8(payload));
                break;
            case TYPE_VOICE_START:
            case TYPE_VOICE_CHUNK:
            case TYPE_VOICE_END:
                Log.i(TAG, "unexpected voice frame from phone type=" + type);
                break;
            default:
                Log.i(TAG, "unknown rx type=" + type);
                break;
        }
    }

    private static String decodeUtf8(byte[] b) {
        try {
            return new String(b, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }
}
