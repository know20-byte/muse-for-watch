package com.lisa.watchprobe;

import android.content.Intent;
import android.graphics.Color;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Bundle;
import android.os.Vibrator;
import android.service.voice.VoiceInteractionSession;
import android.service.voice.VoiceInteractionSessionService;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;

// 上键长按 -> 系统拉起 session -> 震动 + 自动开始录音 -> 点大按钮结束发送。
public class LisaVoiceSessionService extends VoiceInteractionSessionService {
    @Override public VoiceInteractionSession onNewSession(Bundle args) {
        return new LisaSession(this);
    }

    static class LisaSession extends VoiceInteractionSession {
        private MediaRecorder recorder;
        private File recFile;
        private TextView tv;

        LisaSession(android.content.Context ctx) { super(ctx); }

        @Override public void onCreate() {
            super.onCreate();
            setUiEnabled(true);
        }

        @Override public View onCreateContentView() {
            LinearLayout root = new LinearLayout(getContext());
            root.setOrientation(LinearLayout.VERTICAL);
            root.setGravity(Gravity.CENTER);
            root.setBackgroundColor(Color.BLACK);
            root.setPadding(16, 24, 16, 24);
            tv = new TextView(getContext());
            tv.setText("● 录音中…说完点下面发送");
            tv.setTextSize(18);
            tv.setTextColor(Color.RED);
            tv.setGravity(Gravity.CENTER);
            root.addView(tv);
            Button send = new Button(getContext());
            send.setText("说完了，发送给Lisa");
            send.setTextSize(18);
            send.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { stopAndSend(); }
            });
            root.addView(send);
            Button cancel = new Button(getContext());
            cancel.setText("取消");
            cancel.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { cancelRecord(); }
            });
            root.addView(cancel);
            return root;
        }

        @Override public void onShow(Bundle args, int showFlags) {
            super.onShow(args, showFlags);
            try {
                Vibrator vib = (Vibrator) getContext().getSystemService(android.content.Context.VIBRATOR_SERVICE);
                if (vib != null) vib.vibrate(120);
            } catch (Exception ignored) {}
            startRecord();
        }

        @Override public void onHide() {
            // 界面被收起时若还在录，视为发送，避免丢话
            if (recorder != null) stopAndSend();
            super.onHide();
        }

        private void startRecord() {
            if (recorder != null) return;
            try {
                recFile = new File(CollectService.voiceQueueDir(getContext()),
                        System.currentTimeMillis() + "-voice.m4a");
                recorder = new MediaRecorder();
                recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
                recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
                recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                recorder.setAudioSamplingRate(16000);
                recorder.setAudioChannels(1);
                recorder.setAudioEncodingBitRate(32000);
                recorder.setOutputFile(recFile.getAbsolutePath());
                recorder.prepare();
                recorder.start();
                if (tv != null) tv.setText("● 录音中…说完点下面发送");
                Log.i("LisaWatch", "assistant session record start");
            } catch (Exception e) {
                Log.e("LisaWatch", "assistant record fail: " + e);
                if (tv != null) tv.setText("录音失败，检查麦克风权限");
                recorder = null;
            }
        }

        private void stopAndSend() {
            if (recorder == null) { finish(); return; }
            try {
                recorder.stop();
                Log.i("LisaWatch", "assistant record stop bytes=" +
                        (recFile == null ? 0 : recFile.length()));
            } catch (Exception e) {
                Log.e("LisaWatch", "assistant record stop fail: " + e);
                if (recFile != null) recFile.delete();
            } finally {
                try { recorder.release(); } catch (Exception ignored) {}
                recorder = null;
            }
            Intent s = new Intent(getContext(), CollectService.class);
            s.setAction(CollectService.ACTION_UPLOAD_VOICE);
            if (Build.VERSION.SDK_INT >= 26) getContext().startForegroundService(s);
            else getContext().startService(s);
            finish();
        }

        private void cancelRecord() {
            if (recorder != null) {
                try { recorder.stop(); } catch (Exception ignored) {}
                try { recorder.release(); } catch (Exception ignored) {}
                recorder = null;
                if (recFile != null) recFile.delete();
            }
            finish();
        }
    }
}
