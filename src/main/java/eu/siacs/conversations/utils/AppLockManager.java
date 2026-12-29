package eu.siacs.conversations.utils;

import android.content.Context;
import android.content.SharedPreferences;
import android.preference.PreferenceManager;
import android.text.TextUtils;
import androidx.biometric.BiometricManager;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;

/**
 * Manages the optional 4-digit PIN lock (and biometric unlock) guarding app entry.
 *
 * <p>Persistent state lives in the default {@link SharedPreferences}; the session state (whether
 * the current process is unlocked and when the app last went to the background) is kept in memory
 * only, so a process restart always requires the PIN again.
 */
public final class AppLockManager {

    public static final String KEY_PIN_ENABLED = "app_pin_enabled";
    public static final String KEY_PIN_HASH = "app_pin_hash";
    public static final String KEY_PIN_SALT = "app_pin_salt";
    public static final String KEY_PIN_LENGTH = "app_pin_length";
    public static final String KEY_PIN_TIMEOUT_SEC = "app_pin_timeout_sec";
    public static final String KEY_PIN_BIOMETRIC = "app_pin_biometric";

    public static final int MIN_PIN_LENGTH = 4;
    public static final int MAX_PIN_LENGTH = 12;

    /** Lock immediately when the app leaves the foreground. */
    public static final int TIMEOUT_IMMEDIATELY = 0;
    /** Lock after one minute in the background. */
    public static final int TIMEOUT_ONE_MINUTE = 60;
    /** Lock after five minutes in the background. */
    public static final int TIMEOUT_FIVE_MINUTES = 300;
    /** Never lock on backgrounding; only a fresh process start requires the PIN. */
    public static final int TIMEOUT_RESTART_ONLY = -1;

    private static final int DEFAULT_TIMEOUT_SEC = TIMEOUT_IMMEDIATELY;

    private static boolean sUnlocked = false;
    private static long sLastBackgroundTimestampMs = 0L;

    private AppLockManager() {}

    private static SharedPreferences prefs(final Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context.getApplicationContext());
    }

    public static boolean isPinEnabled(final Context context) {
        final SharedPreferences preferences = prefs(context);
        if (!preferences.getBoolean(KEY_PIN_ENABLED, false)) {
            return false;
        }
        final String hash = preferences.getString(KEY_PIN_HASH, null);
        if (TextUtils.isEmpty(hash)) {
            // An enabled flag without a usable hash means a half-finished setup; heal the state
            // so the app never demands a PIN that was never stored.
            preferences.edit().putBoolean(KEY_PIN_ENABLED, false).apply();
            return false;
        }
        return true;
    }

    public static boolean isBiometricEnabled(final Context context) {
        return prefs(context).getBoolean(KEY_PIN_BIOMETRIC, false);
    }

    public static void setBiometricEnabled(final Context context, final boolean enabled) {
        prefs(context).edit().putBoolean(KEY_PIN_BIOMETRIC, enabled).apply();
    }

    public static int getTimeoutSec(final Context context) {
        final String raw = prefs(context).getString(KEY_PIN_TIMEOUT_SEC, null);
        if (raw == null) {
            return DEFAULT_TIMEOUT_SEC;
        }
        try {
            return Integer.parseInt(raw);
        } catch (final NumberFormatException e) {
            return DEFAULT_TIMEOUT_SEC;
        }
    }

    public static void setTimeoutSec(final Context context, final int timeoutSec) {
        prefs(context).edit().putString(KEY_PIN_TIMEOUT_SEC, String.valueOf(timeoutSec)).apply();
    }

    /**
     * Stores a new PIN. Accepts any digit string between {@link #MIN_PIN_LENGTH} and {@link
     * #MAX_PIN_LENGTH} characters; the length is remembered so the unlock screen can auto-submit
     * once all digits were entered. Returns false when the PIN is invalid.
     */
    public static boolean setPin(final Context context, final String pin) {
        if (pin == null || pin.length() < MIN_PIN_LENGTH || pin.length() > MAX_PIN_LENGTH) {
            return false;
        }
        final byte[] saltBytes = new byte[16];
        new SecureRandom().nextBytes(saltBytes);
        final String salt = toHex(saltBytes);
        prefs(context)
                .edit()
                .putString(KEY_PIN_SALT, salt)
                .putString(KEY_PIN_HASH, hash(salt, pin))
                .putInt(KEY_PIN_LENGTH, pin.length())
                .putBoolean(KEY_PIN_ENABLED, true)
                .apply();
        sUnlocked = true;
        return true;
    }

    /** Length of the stored PIN, or 0 when unknown (e.g. set before length tracking existed). */
    public static int getPinLength(final Context context) {
        return prefs(context).getInt(KEY_PIN_LENGTH, 0);
    }

    public static void disablePin(final Context context) {
        prefs(context)
                .edit()
                .remove(KEY_PIN_HASH)
                .remove(KEY_PIN_SALT)
                .remove(KEY_PIN_LENGTH)
                .remove(KEY_PIN_BIOMETRIC)
                .putBoolean(KEY_PIN_ENABLED, false)
                .apply();
        sUnlocked = false;
        sLastBackgroundTimestampMs = 0L;
    }

    public static boolean verifyPin(final Context context, final String pin) {
        final SharedPreferences preferences = prefs(context);
        final String storedHash = preferences.getString(KEY_PIN_HASH, null);
        final String salt = preferences.getString(KEY_PIN_SALT, null);
        if (storedHash == null || salt == null || pin == null) {
            return false;
        }
        final byte[] expected = storedHash.getBytes(StandardCharsets.UTF_8);
        final byte[] actual = hash(salt, pin).getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expected, actual);
    }

    /** Marks the current session as locked; the PIN will be required on the next foreground. */
    public static void lockNow() {
        sUnlocked = false;
        sLastBackgroundTimestampMs = System.currentTimeMillis();
    }

    /** Marks the current session as unlocked (called after a successful PIN/biometric check). */
    public static void unlock() {
        sUnlocked = true;
        sLastBackgroundTimestampMs = 0L;
    }

    public static boolean isUnlocked() {
        return sUnlocked;
    }

    /** Hook invoked when the number of started activities rises from zero to one. */
    public static void onAppForegrounded() {
        // Session validity is evaluated lazily in shouldRequirePin(); nothing to record here.
    }

    /** Hook invoked when the last started activity stops (the app left the foreground). */
    public static void onAppBackgrounded() {
        sLastBackgroundTimestampMs = System.currentTimeMillis();
    }

    /**
     * Returns whether the PIN screen must be shown right now. True when the PIN is enabled, the
     * current session has not been unlocked and either the process is fresh or the configured
     * background timeout has elapsed.
     */
    public static boolean shouldRequirePin(final Context context) {
        if (!isPinEnabled(context)) {
            return false;
        }
        if (sUnlocked) {
            return false;
        }
        if (sLastBackgroundTimestampMs == 0L) {
            // Fresh process start (or never backgrounded yet): always require the PIN.
            return true;
        }
        final int timeoutSec = getTimeoutSec(context);
        if (timeoutSec == TIMEOUT_RESTART_ONLY) {
            return false;
        }
        final long elapsedMs = System.currentTimeMillis() - sLastBackgroundTimestampMs;
        return elapsedMs >= timeoutSec * 1000L;
    }

    /** Whether the device can currently authenticate via biometrics. */
    public static boolean isBiometricSupported(final Context context) {
        try {
            final BiometricManager manager = BiometricManager.from(context);
            return manager.canAuthenticate(
                            BiometricManager.Authenticators.BIOMETRIC_STRONG
                                    | BiometricManager.Authenticators.BIOMETRIC_WEAK)
                    == BiometricManager.BIOMETRIC_SUCCESS;
        } catch (final Throwable throwable) {
            return false;
        }
    }

    private static String hash(final String salt, final String pin) {
        try {
            final MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return toHex(digest.digest((salt + pin).getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable on this device", e);
        }
    }

    private static String toHex(final byte[] bytes) {
        final StringBuilder builder = new StringBuilder(bytes.length * 2);
        for (final byte b : bytes) {
            builder.append(Character.forDigit((b >> 4) & 0xF, 16));
            builder.append(Character.forDigit(b & 0xF, 16));
        }
        return builder.toString();
    }
}