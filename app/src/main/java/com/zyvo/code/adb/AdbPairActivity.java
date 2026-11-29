package com.zyvo.code.adb;

import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;

import androidx.core.content.ContextCompat;

import com.zyvo.code.EngineService;

/**
 * Invisible trampoline (translucent theme, finishes immediately): everything
 * the user needs lives on the ONE "Zyvo Code" notification - during pairing
 * it CONVERTS to show the live status with the inline pairing-code field,
 * and converts back to the engine status once paired. Tapping "ADB Connect"
 * in the drawer tells EngineService to enter pairing mode, jumps to the
 * system wireless debugging screen and lands back with nothing extra on
 * screen (user decision: no separate form, never two notifications).
 */
public class AdbPairActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WdbContext.init(getApplicationContext());

        // already paired: try the shell link quietly - but when it fails
        // (wireless debugging off / port rotated) OPEN the wireless debugging
        // screen for the user instead of leaving them stuck on a toast
        if (PairState.isPaired(this)) {
            new Thread(() -> {
                AdbShellController.resetCooldown();
                final boolean up = AdbShellController.ensureConnected();
                runOnUiThread(() -> {
                    if (up) {
                        com.zyvo.code.UiUtil.toast(this,
                                "ADB connected ✓ — the AI shell can control the phone");
                        finish();
                        return;
                    }
                    com.zyvo.code.UiUtil.toast(this,
                            "Wireless debugging ON koro — screen khulte dichchi");
                    try {
                        startActivity(new Intent(
                                "com.android.settings.WIRELESS_DEBUGGING_SETTINGS"));
                    } catch (Throwable t) {
                        try {
                            startActivity(new Intent(android.provider.Settings
                                    .ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
                        } catch (Throwable ignored) {
                        }
                    }
                    finish();
                });
            }).start();
            return;
        }

        // first pairing: EngineService converts the single notification into
        // pairing mode (inline code field, live port detection); we open the
        // system pairing page and disappear
        Intent i = new Intent(this, EngineService.class).setAction(EngineService.ACTION_ADB_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ContextCompat.startForegroundService(this, i);
        } else {
            startService(i);
        }
        try {
            startActivity(new Intent("com.android.settings.WIRELESS_DEBUGGING_SETTINGS"));
        } catch (Throwable t) {
            try {
                startActivity(new Intent(
                        android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
            } catch (Throwable ignored) {
            }
        }
        finish();
    }
}
