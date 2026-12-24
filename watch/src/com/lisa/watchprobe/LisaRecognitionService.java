package com.lisa.watchprobe;

import android.content.Intent;
import android.speech.RecognitionService;

// 占位识别服务：VoiceInteractionService 要求声明 recognitionService，
// 实际转写在 Lisa 侧完成，这里不做本地识别。
public class LisaRecognitionService extends RecognitionService {
    @Override protected void onStartListening(Intent recognizerIntent, Callback listener) {
        try { listener.error(android.speech.SpeechRecognizer.ERROR_CLIENT); }
        catch (Exception ignored) {}
    }
    @Override protected void onCancel(Callback listener) {}
    @Override protected void onStopListening(Callback listener) {}
}
