/*
 * SPDX-FileCopyrightText: 2026 Fakhri Adi Saputra
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.fakhrads.bypasscharging;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Adaptive Fast Charging (merges and upgrades Cool Charging):
 *
 * Keeps fast charging at full speed while the battery is cool, then proactively steps battery
 * charging current down using both current battery temperature and its rate of rise (dT/dt) so the
 * cell stays strictly at or below 42 °C instead of overshooting to 45–47 °C.
 *
 * Coupled with BypassHold's adaptive 42.0 °C ceiling guard: if heavy load or warm ambient still
 * nudges the battery to 42.0 °C despite the 1.2 A floor, charging pauses cleanly (running the phone
 * directly from the charger) until the battery cools below 40.8 °C.
 *
 * Writes its own vote to the MCA ichg_limit MIN votable so it can only lower charging current and
 * never override hardware thermal or JEITA limits upward.
 */
final class CoolCharging {
    private static final String TAG = "AdaptiveCharging";

    static final int FAST_MODE_ADAPTIVE = 0;
    static final int FAST_MODE_LIMIT = 1;
    static final int FAST_MODE_FULL = 2;

    // Voter name in the MCA votables, next to ChargeLimit's
    private static final String USER = "coolcharging";

    // Closed-loop thermal ladder (tenths of °C) and corresponding battery current cap (mA).
    // Starts stepping down early (38.0 °C) and tapers to 1.2 A (~5 W) at 41.7 °C so thermal
    // inertia from high-wattage adapters cannot overshoot 42.0 °C.
    private static final int[] STEP_TEMPS = {380, 390, 400, 408, 413, 417};
    private static final int[] STEP_MA = {9000, 6500, 4500, 3000, 2000, 1200};
    // Battery must cool by 0.6 °C below a step's entry point before stepping back up to faster charge
    private static final int HYSTERESIS = 6;

    // Predictive lead compensation (tenths of °C) when temperature rises rapidly under fast charge
    private static final long TREND_MIN_MS = 10_000L;
    private static final long TREND_MAX_MS = 180_000L;
    private static final int RATE_MODERATE_TENTHS_PER_MIN = 4; // +0.4 °C/min -> +0.5 °C lead
    private static final int RATE_FAST_TENTHS_PER_MIN = 8;     // +0.8 °C/min -> +1.0 °C lead
    private static final int LEAD_MODERATE = 5;
    private static final int LEAD_FAST = 10;

    // How long mode changes wait for the vote to be written on the handler thread
    private static final long APPLY_TIMEOUT_MS = 2000;

    private static final int NO_STEP = -1;
    private static final int UNKNOWN = Integer.MIN_VALUE;

    private static final String PREFS = "bypass_charging";
    private static final String KEY_ENABLED = "cool_enabled";
    private static final String KEY_LIMIT_ENABLED = "limit_enabled";
    static final String KEY_FAST_MODE = "fast_charge_mode";

    private static CoolCharging sInstance;

    private final Context mContext;
    private final SharedPreferences mPrefs;
    private final Handler mHandler;

    // Only touched on mHandler's thread (mActiveLimitMa read atomically from other threads)
    private Intent mBattery;
    private int mStep = UNKNOWN;
    private int mTrendTemp = UNKNOWN;
    private long mTrendTimeMs = 0L;
    private int mLastLead = 0;
    private volatile int mActiveLimitMa = 0;

    private final BroadcastReceiver mReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            mBattery = intent;
            update();
        }
    };

    static synchronized CoolCharging get(Context context) {
        if (sInstance == null) {
            sInstance = new CoolCharging(context.getApplicationContext());
        }
        return sInstance;
    }

    private CoolCharging(Context context) {
        mContext = context;
        // Device protected storage: the process starts before the first unlock
        mPrefs = context.createDeviceProtectedStorageContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        HandlerThread thread = new HandlerThread(TAG);
        thread.start();
        mHandler = new Handler(thread.getLooper());
    }

    void start() {
        mContext.registerReceiver(mReceiver, new IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                null, mHandler);
    }

    /**
     * Returns the active fast-charging mode. Migrates seamlessly from older versions that only
     * stored cool_enabled + limit_enabled.
     */
    int getFastChargeMode() {
        if (mPrefs.contains(KEY_FAST_MODE)) {
            int stored = mPrefs.getInt(KEY_FAST_MODE, FAST_MODE_ADAPTIVE);
            if (stored >= FAST_MODE_ADAPTIVE && stored <= FAST_MODE_FULL) {
                return stored;
            }
        }
        if (mPrefs.getBoolean(KEY_LIMIT_ENABLED, false)) {
            return FAST_MODE_LIMIT;
        }
        return mPrefs.getBoolean(KEY_ENABLED, true) ? FAST_MODE_ADAPTIVE : FAST_MODE_FULL;
    }

    boolean isEnabled() {
        return getFastChargeMode() == FAST_MODE_ADAPTIVE;
    }

    boolean isAdaptiveActive() {
        return getFastChargeMode() == FAST_MODE_ADAPTIVE;
    }

    /** Current adaptive current cap in mA, or 0 when not actively throttling. */
    int getActiveLimitMa() {
        return mActiveLimitMa;
    }

    /**
     * Switches the fast charging mode and applies/drops the adaptive current vote immediately.
     *
     * @return false if the kernel vote could not be written. Not to be called on the handler thread.
     */
    boolean setFastChargeMode(int mode) {
        int clamped = (mode >= FAST_MODE_ADAPTIVE && mode <= FAST_MODE_FULL)
                ? mode : FAST_MODE_ADAPTIVE;
        mPrefs.edit()
                .putInt(KEY_FAST_MODE, clamped)
                .putBoolean(KEY_ENABLED, clamped == FAST_MODE_ADAPTIVE)
                .commit();
        return applySync();
    }

    /** Legacy toggle compatibility: maps true -> Adaptive, false -> Full Speed (or keeps Limit). */
    boolean setEnabled(boolean enabled) {
        int nextMode;
        if (enabled) {
            nextMode = FAST_MODE_ADAPTIVE;
        } else {
            nextMode = mPrefs.getBoolean(KEY_LIMIT_ENABLED, false)
                    ? FAST_MODE_LIMIT : FAST_MODE_FULL;
        }
        return setFastChargeMode(nextMode);
    }

    private boolean applySync() {
        FutureTask<Boolean> task = new FutureTask<>(this::update);
        mHandler.post(task);
        try {
            return task.get(APPLY_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException | ExecutionException | TimeoutException e) {
            Log.w(TAG, "Adaptive fast charging state not applied", e);
            return false;
        }
    }

    /** @return false if a new vote was needed and could not be written */
    private boolean update() {
        if (mBattery == null) {
            mBattery = mContext.registerReceiver(null,
                    new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (mBattery == null) {
                return true;
            }
        }
        int temp = mBattery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, UNKNOWN);
        boolean plugged = mBattery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
        boolean adaptive = isAdaptiveActive();
        if (!adaptive || !plugged || temp == UNKNOWN) {
            mTrendTemp = UNKNOWN;
            mTrendTimeMs = 0L;
            mLastLead = 0;
        }
        int step = !adaptive || !plugged || temp == UNKNOWN ? NO_STEP : stepFor(temp);
        if (step == mStep) {
            return true;
        }
        int ma = step == NO_STEP ? 0 : STEP_MA[step];
        if (!ChargeLimit.vote(USER, ma)) {
            return false;
        }
        mActiveLimitMa = ma;
        Log.i(TAG, "Battery " + temp / 10f + " °C (lead +" + mLastLead / 10f + " °C): "
                + (ma == 0 ? "unrestricted" : "adaptive limit " + ma + " mA"));
        mStep = step;
        return true;
    }

    private int stepFor(int temp) {
        int lead = computeLead(temp);
        mLastLead = lead;
        int effective = temp + lead;

        int step = mStep == UNKNOWN ? NO_STEP : mStep;
        // Step down immediately using effective (current + predictive rise) temperature
        while (step + 1 < STEP_TEMPS.length && effective >= STEP_TEMPS[step + 1]) {
            step++;
        }
        // Step back up only when the actual battery temperature has genuinely cooled with hysteresis
        // and is no longer rising rapidly
        if (lead == 0) {
            while (step > NO_STEP && temp <= STEP_TEMPS[step] - HYSTERESIS) {
                step--;
            }
        }
        return step;
    }

    /** Estimates predictive lead (tenths of °C) from the battery temperature's recent rise rate. */
    private int computeLead(int temp) {
        long now = SystemClock.elapsedRealtime();
        if (mTrendTemp == UNKNOWN || mTrendTimeMs == 0L || now < mTrendTimeMs) {
            mTrendTemp = temp;
            mTrendTimeMs = now;
            return 0;
        }
        long dtMs = now - mTrendTimeMs;
        if (dtMs < TREND_MIN_MS) {
            return mLastLead;
        }
        if (dtMs > TREND_MAX_MS) {
            mTrendTemp = temp;
            mTrendTimeMs = now;
            return 0;
        }
        int deltaTenths = temp - mTrendTemp;
        long rateTenthsPerMin = (deltaTenths * 60_000L) / dtMs;
        // Roll the trend anchor forward once enough time has elapsed for a clean slope
        if (dtMs >= 30_000L) {
            mTrendTemp = temp;
            mTrendTimeMs = now;
        }
        if (rateTenthsPerMin >= RATE_FAST_TENTHS_PER_MIN) {
            return LEAD_FAST;
        }
        if (rateTenthsPerMin >= RATE_MODERATE_TENTHS_PER_MIN) {
            return LEAD_MODERATE;
        }
        return 0;
    }
}
