package com.spinjacket.sourcespike;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/**
 * Opens Spinjacket when the Fire TV starts (a power cut, a switched outlet), once the TV has been set up and unless the
 * owner turned it off in the phone menu. Android 10 and up (Fire OS 8) only lets an app open itself when it has the
 * "display over other apps" permission; without it the system quietly ignores this.
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent in) {
        SharedPreferences p = c.getSharedPreferences("spinjacket", Context.MODE_PRIVATE);
        boolean setUp = !p.getString("sj_token", "").isEmpty() || p.getBoolean("sj_free", false);
        if (!setUp || !p.getBoolean("sj_autostart", true)) return;
        try { c.startActivity(new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
        catch (Exception e) { android.util.Log.w("Spinjacket", "start on power-up was refused: " + e); }
    }
}
