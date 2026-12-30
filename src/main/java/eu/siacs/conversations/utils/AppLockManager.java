package eu.siacs.conversations.utils;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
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

    public static final String KEY_LOCK_MODE = "app_lock_mode";
    public static final String KEY_PIN_ENABLED = "app_pin_enabled";
    public static final String KEY_PIN_HASH = "app_pin_hash";
    public static final String KEY_PIN_SALT = "app_pin_salt";
    public static final String KEY_PIN_LENGTH = "app_pin_length";
    public static final String KEY_PIN_TIMEOUT_SEC = "app_pin_timeout_sec";
    public static final String KEY_PIN_BIOMETRIC = "app_pin_biometric";
    public static final String KEY_DURESS_PIN_HASH = "app_duress_pin_hash";
    public static final String KEY_DURESS_PIN_SALT = "app_duress_pin_salt";
    public static final String KEY_DURESS_PIN_LENGTH = "app_duress_pin_length";

    public static final int MIN_PIN_LENGTH = 4;
    public static final int MAX_PIN_LENGTH = 12;

    /** Lock method values stored under {@link #KEY_LOCK_MODE}. */
    public static final String MODE_OFF = "off";
    /** System device lock: biometrics or device credentials via BiometricPrompt. */
    public static final String MODE_SYSTEM = "system";
    /** Separate application PIN code (optionally with biometric unlock). */
    public static final String MODE_PIN = "pin";

    /** Lock immediately when the app leaves the foreground. */
    public static final int TIMEOUT_IMMEDIATELY = 0;
    /** Lock after one minute in the background. */
    public static final int TIMEOUT_ONE_MINUTE = 60;
    /** Lock after five minutes in the background. */
    public static final int TIMEOUT_FIVE_MINUTES = 300;
    /** Never lock on backgrounding; only a fresh process start requires the PIN. */
    public static final int TIMEOUT_RESTART_ONLY = -1;

    private static final int DEFAULT_TIMEOUT_SEC = TIMEOUT_IMMEDIATELY;

    private static boolean sSessionUnlocked = false;
    private static long sLastBackgroundTimestampMs = 0L;
    private static boolean sLockScreenActive = false;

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
        if (verifyDuressPin(context, pin)) {
            // The main PIN must differ from the emergency PIN.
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
        sSessionUnlocked = true;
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
        clearDuressPin(context);
        sSessionUnlocked = false;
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

    /** Whether an emergency (duress) PIN is configured. */
    public static boolean isDuressPinEnabled(final Context context) {
        final String hash = prefs(context).getString(KEY_DURESS_PIN_HASH, null);
        return !TextUtils.isEmpty(hash);
    }

    /**
     * Stores a new emergency (duress) PIN. Entering it on the unlock screen silently wipes all
     * local data. Rejects values outside {@link #MIN_PIN_LENGTH}..{@link #MAX_PIN_LENGTH} digits
     * and values equal to the main PIN. Returns false when the PIN is invalid.
     */
    public static boolean setDuressPin(final Context context, final String pin) {
        if (pin == null || pin.length() < MIN_PIN_LENGTH || pin.length() > MAX_PIN_LENGTH) {
            return false;
        }
        for (int i = 0; i < pin.length(); i++) {
            if (!Character.isDigit(pin.charAt(i))) {
                return false;
            }
        }
        if (verifyPin(context, pin)) {
            // The emergency code must differ from the main one, otherwise it would unlock
            // the app instead of wiping it.
            return false;
        }
        final byte[] saltBytes = new byte[16];
        new SecureRandom().nextBytes(saltBytes);
        final String salt = toHex(saltBytes);
        prefs(context)
                .edit()
                .putString(KEY_DURESS_PIN_SALT, salt)
                .putString(KEY_DURESS_PIN_HASH, hash(salt, pin))
                .putInt(KEY_DURESS_PIN_LENGTH, pin.length())
                .apply();
        return true;
    }

    public static boolean verifyDuressPin(final Context context, final String pin) {
        final SharedPreferences preferences = prefs(context);
        final String storedHash = preferences.getString(KEY_DURESS_PIN_HASH, null);
        final String salt = preferences.getString(KEY_DURESS_PIN_SALT, null);
        if (storedHash == null || salt == null || pin == null) {
            return false;
        }
        final byte[] expected = storedHash.getBytes(StandardCharsets.UTF_8);
        final byte[] actual = hash(salt, pin).getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expected, actual);
    }

    /** Length of the stored emergency PIN, or 0 when unknown or not set. */
    public static int getDuressPinLength(final Context context) {
        return prefs(context).getInt(KEY_DURESS_PIN_LENGTH, 0);
    }

    public static void clearDuressPin(final Context context) {
        prefs(context)
                .edit()
                .remove(KEY_DURESS_PIN_HASH)
                .remove(KEY_DURESS_PIN_SALT)
                .remove(KEY_DURESS_PIN_LENGTH)
                .apply();
    }

    /** The configured lock method: one of {@link #MODE_OFF}, {@link #MODE_SYSTEM}, {@link #MODE_PIN}. */
    public static String getLockMode(final Context context) {
        final String mode = prefs(context).getString(KEY_LOCK_MODE, null);
        if (mode != null) {
            return mode;
        }
        // Migrate installations that only carry the legacy PIN flag.
        return isPinEnabled(context) ? MODE_PIN : MODE_OFF;
    }

    public static void setLockMode(final Context context, final String mode) {
        prefs(context).edit().putString(KEY_LOCK_MODE, mode).apply();
    }

    /** Whether any app-entry protection is currently configured. */
    public static boolean isLockEnabled(final Context context) {
        final String mode = getLockMode(context);
        if (MODE_SYSTEM.equals(mode)) {
            return true;
        }
        return MODE_PIN.equals(mode) && isPinEnabled(context);
    }

    /** Whether the device offers system authentication (biometrics or device credentials). */
    public static boolean isSystemLockSupported(final Context context) {
        try {
            final BiometricManager manager = BiometricManager.from(context);
            return manager.canAuthenticate(
                            BiometricManager.Authenticators.BIOMETRIC_STRONG
                                    | BiometricManager.Authenticators.BIOMETRIC_WEAK
                                    | BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                    == BiometricManager.BIOMETRIC_SUCCESS;
        } catch (final Throwable throwable) {
            return false;
        }
    }

    /** Marks the current session as locked; the lock will be required on the next foreground. */
    public static void lockNow() {
        sSessionUnlocked = false;
        sLastBackgroundTimestampMs = SystemClock.elapsedRealtime();
    }

    /** Marks the current session as unlocked (called after a successful credential check). */
    public static void onUnlockSuccess() {
        sSessionUnlocked = true;
        sLastBackgroundTimestampMs = 0L;
    }

    /** Marks whether the lock screen is currently showing, to prevent stacking duplicates. */
    public static void setLockScreenActive(final boolean active) {
        sLockScreenActive = active;
    }

    public static boolean isUnlocked() {
        return sSessionUnlocked;
    }

    /** Hook invoked when the number of started activities rises from zero to one. */
    public static void onAppForegrounded(final Context context) {
        if (sLastBackgroundTimestampMs > 0L && sSessionUnlocked) {
            final int timeoutSec = getTimeoutSec(context);
            final boolean timedOut =
                    timeoutSec != TIMEOUT_RESTART_ONLY
                            && (timeoutSec == TIMEOUT_IMMEDIATELY
                                    || SystemClock.elapsedRealtime()
                                                    - sLastBackgroundTimestampMs
                                            >= timeoutSec * 1000L);
            if (!timedOut) {
                // Quick return inside the grace period: the session simply continues.
                sLastBackgroundTimestampMs = 0L;
            }
        }
    }

    /** Hook invoked when the last started activity stops (the app left the foreground). */
    public static void onAppBackgrounded() {
        sLastBackgroundTimestampMs = SystemClock.elapsedRealtime();
    }

    /**
     * Returns whether the PIN screen must be shown right now. True when the PIN is enabled, the
     * current session has not been unlocked and either the process is fresh or the configured
     * background timeout has elapsed.
     */
    public static boolean shouldRequirePin(final Context context) {
        if (sLockScreenActive) {
            // The lock screen is already showing; never stack a second instance.
            return false;
        }
        if (!isLockEnabled(context)) {
            return false;
        }
        if (!sSessionUnlocked) {
            // Fresh process start, or the session was invalidated by the background timeout.
            return true;
        }
        if (sLastBackgroundTimestampMs > 0L) {
            final int timeoutSec = getTimeoutSec(context);
            if (timeoutSec == TIMEOUT_RESTART_ONLY) {
                return false;
            }
            final long elapsedMs =
                    SystemClock.elapsedRealtime() - sLastBackgroundTimestampMs;
            if (timeoutSec == TIMEOUT_IMMEDIATELY || elapsedMs >= timeoutSec * 1000L) {
                sSessionUnlocked = false;
                return true;
            }
        }
        return false;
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