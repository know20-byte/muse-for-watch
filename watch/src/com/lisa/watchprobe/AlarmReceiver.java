package com.lisa.watchprobe;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

public class AlarmReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        String a = intent.getAction();
        Log.i("LisaWatch", "alarm received action=" + a);
        if ("com.lisa.watchprobe.SET_BASE".equals(a)) {
            String base = intent.getStringExtra("base");
            Store.prefs(ctx).edit().putString("baseUrlOverride", base).apply();
            Log.i("LisaWatch", "baseUrlOverride set to " + base);
            return;
        }
        Intent s = new Intent(ctx, CollectService.class);
        if (CollectService.ACTION_UPLOAD_VOICE.equals(a)) s.setAction(CollectService.ACTION_UPLOAD_VOICE);
        else s.setAction(CollectService.ACTION_POLL_REPLY);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(s);
        else ctx.startService(s);
    }
}
