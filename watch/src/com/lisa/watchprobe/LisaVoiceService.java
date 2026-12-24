package com.lisa.watchprobe;

import android.service.voice.VoiceInteractionService;
import android.util.Log;

// 上键长按唤起：把本应用注册为系统语音助手，长按由系统拉起 session。
public class LisaVoiceService extends VoiceInteractionService {
    @Override public void onReady() {
        super.onReady();
        Log.i("LisaWatch", "VoiceInteractionService ready");
    }
}
