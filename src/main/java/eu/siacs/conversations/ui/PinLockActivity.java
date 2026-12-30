package eu.siacs.conversations.ui;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.util.TypedValue;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import androidx.annotation.AttrRes;
import androidx.appcompat.app.AppCompatActivity;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.core.content.ContextCompat;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import eu.siacs.conversations.Config;
import eu.siacs.conversations.R;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.persistance.DatabaseBackend;
import eu.siacs.conversations.utils.AppLockManager;

/**
 * Fullscreen PIN entry screen used to unlock, set up or disable the app lock. Input relies on the
 * system numeric keyboard ({@code numberPassword}); the window is marked {@link
 * WindowManager.LayoutParams#FLAG_SECURE} so its content never appears in screenshots or the
 * recent-apps overview.
 */
public class PinLockActivity extends AppCompatActivity {

    public static final String EXTRA_MODE = "mode";
    public static final String EXTRA_CHAIN_TO_SETUP = "chain_to_setup";

    public static final int MODE_UNLOCK = 0;
    public static final int MODE_SETUP = 1;
    public static final int MODE_DISABLE = 2;
    public static final int MODE_SETUP_DURESS = 3;

    private int mode;
    private boolean chainToSetup;
    private boolean systemUnlockMode;
    private int setupStage;
    private String firstEntry;
    private int expectedPinLength;

    private TextView titleView;
    private TextView subtitleView;
    private EditText pinInput;
    private Button submitButton;
    private Button biometricButton;
    private Button forgotButton;
    private boolean biometricPromptShown;

    @Override
    protected void onCreate(final Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        setContentView(R.layout.activity_pin_lock);
        AppLockManager.setLockScreenActive(true);

        titleView = findViewById(R.id.pin_title);
        subtitleView = findViewById(R.id.pin_subtitle);
        pinInput = findViewById(R.id.pin_input);
        submitButton = findViewById(R.id.pin_submit_button);
        biometricButton = findViewById(R.id.biometric_button);
        forgotButton = findViewById(R.id.forgot_pin_button);

        stylePinInput();

        pinInput.addTextChangedListener(
                new TextWatcher() {
                    @Override
                    public void beforeTextChanged(
                            final CharSequence s, final int start, final int count, final int after) {}

                    @Override
                    public void onTextChanged(
                            final CharSequence s,
                            final int start,
                            final int before,
                            final int count) {}

                    @Override
                    public void afterTextChanged(final Editable s) {
                        if (s.length() > 0) {
                            // Any new keystroke dismisses a previously shown error message.
                            subtitleView.setVisibility(View.GONE);
                        }
                        submitButton.setEnabled(s.length() >= AppLockManager.MIN_PIN_LENGTH);
                        if (mode == MODE_UNLOCK && !systemUnlockMode) {
                            handleUnlockAutoCheck(s.toString());
                            return;
                        }
                        // Once every digit of the stored PIN was entered, verify without
                        // requiring the user to press the submit button.
                        if ((mode == MODE_UNLOCK || mode == MODE_DISABLE)
                                && expectedPinLength >= AppLockManager.MIN_PIN_LENGTH
                                && s.length() == expectedPinLength) {
                            submitCurrentInput();
                        }
                    }
                });

        pinInput.setOnEditorActionListener(
                (v, actionId, event) -> {
                    if (actionId == EditorInfo.IME_ACTION_DONE) {
                        if (submitButton.isEnabled()) {
                            submitCurrentInput();
                        }
                        return true;
                    }
                    return false;
                });

        submitButton.setOnClickListener(v -> submitCurrentInput());
        biometricButton.setOnClickListener(v -> showBiometricPrompt());
        forgotButton.setOnClickListener(v -> showResetWipeDialog());

        mode = getIntent().getIntExtra(EXTRA_MODE, MODE_UNLOCK);
        chainToSetup = getIntent().getBooleanExtra(EXTRA_CHAIN_TO_SETUP, false);
        systemUnlockMode =
                mode == MODE_UNLOCK
                        && AppLockManager.MODE_SYSTEM.equals(AppLockManager.getLockMode(this));

        if (mode == MODE_UNLOCK && !AppLockManager.isLockEnabled(this)) {
            // The lock was disabled while we were not around; nothing to unlock.
            finish();
            return;
        }
        applyModeToUi();
        configureUnlockUi();
        if (!systemUnlockMode) {
            showSystemKeyboard();
        }
    }

    @Override
    protected void onDestroy() {
        AppLockManager.setLockScreenActive(false);
        super.onDestroy();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (mode == MODE_UNLOCK && !isFinishing()) {
            // Do not allow bypassing the lock; park the whole task instead.
            moveTaskToBack(true);
            return;
        }
        super.onBackPressed();
    }

    private void submitCurrentInput() {
        final String value = pinInput.getText().toString();
        if (value.length() < AppLockManager.MIN_PIN_LENGTH) {
            return;
        }
        switch (mode) {
            case MODE_SETUP:
                submitSetupPin(value);
                break;
            case MODE_SETUP_DURESS:
                submitSetupDuressPin(value);
                break;
            case MODE_DISABLE:
            case MODE_UNLOCK:
            default:
                submitVerifyPin(value);
                break;
        }
    }

    private void submitSetupPin(final String value) {
        if (setupStage == 0) {
            if (AppLockManager.verifyDuressPin(this, value)) {
                showError(getString(R.string.main_pin_matches_duress_error));
                return;
            }
            firstEntry = value;
            pinInput.setText("");
            setupStage = 1;
            titleView.setText(R.string.pin_confirm_title);
            submitButton.setText(R.string.pin_done);
            return;
        }
        if (firstEntry != null
                && value.equals(firstEntry)
                && AppLockManager.setPin(this, firstEntry)) {
            setResult(Activity.RESULT_OK);
            finish();
            return;
        }
        showError(getString(R.string.pin_mismatch));
        resetSetupStage();
    }

    private void submitVerifyPin(final String value) {
        if (mode == MODE_UNLOCK && AppLockManager.verifyDuressPin(this, value)) {
            // Emergency PIN: wipe local data silently, without dialogs or toasts.
            wipeLocalDataSilently();
            return;
        }
        if (!AppLockManager.verifyPin(this, value)) {
            showError(getString(R.string.pin_wrong));
            return;
        }
        if (mode == MODE_UNLOCK) {
            AppLockManager.onUnlockSuccess();
            setResult(Activity.RESULT_OK);
            finish();
            return;
        }
        // MODE_DISABLE: the PIN was verified, so the lock can be removed.
        AppLockManager.disablePin(this);
        if (chainToSetup) {
            chainToSetup = false;
            mode = MODE_SETUP;
            applyModeToUi();
        } else {
            setResult(Activity.RESULT_OK);
            finish();
        }
    }

    private void submitSetupDuressPin(final String value) {
        if (setupStage == 0) {
            if (AppLockManager.verifyPin(this, value)) {
                showError(getString(R.string.duress_pin_matches_main_error));
                return;
            }
            firstEntry = value;
            pinInput.setText("");
            setupStage = 1;
            titleView.setText(R.string.duress_pin_setup_step2);
            submitButton.setText(R.string.pin_done);
            return;
        }
        if (firstEntry == null || !value.equals(firstEntry)) {
            showError(getString(R.string.pin_mismatch));
            resetSetupStage();
            return;
        }
        if (AppLockManager.setDuressPin(this, firstEntry)) {
            setResult(Activity.RESULT_OK);
            finish();
            return;
        }
        // Practically unreachable: stage 0 already rejected codes equal to the main PIN.
        showError(getString(R.string.duress_pin_matches_main_error));
        resetSetupStage();
    }

    /**
     * Auto-verifies while typing on the unlock screen. The emergency PIN is checked first:
     * entering it wipes local data silently. A wrong guess is only reported once the entered
     * length could no longer be a prefix of the longer of the two codes.
     */
    private void handleUnlockAutoCheck(final String enteredPin) {
        final int pinLength = AppLockManager.getPinLength(this);
        final int duressLength = AppLockManager.getDuressPinLength(this);
        final int length = enteredPin.length();
        final boolean atKnownLength =
                (pinLength >= AppLockManager.MIN_PIN_LENGTH && length == pinLength)
                        || (duressLength >= AppLockManager.MIN_PIN_LENGTH
                                && length == duressLength);
        if (!atKnownLength) {
            return;
        }
        if (AppLockManager.verifyDuressPin(this, enteredPin)) {
            wipeLocalDataSilently();
            return;
        }
        if (AppLockManager.verifyPin(this, enteredPin)) {
            AppLockManager.onUnlockSuccess();
            setResult(Activity.RESULT_OK);
            finish();
            return;
        }
        final int maxLength = Math.max(pinLength, duressLength);
        if (maxLength >= AppLockManager.MIN_PIN_LENGTH && length >= maxLength) {
            showError(getString(R.string.pin_wrong));
        }
    }

    /** Removes all accounts and app data without any confirmation UI (emergency PIN path). */
    private void wipeLocalDataSilently() {
        try {
            final DatabaseBackend backend = DatabaseBackend.getInstance(this);
            for (final Account account : backend.getAccounts()) {
                backend.deleteAccount(account);
            }
        } catch (final Throwable throwable) {
            Log.w(Config.LOGTAG, "duress account wipe failed", throwable);
        }
        AppLockManager.disablePin(this);
        final ActivityManager activityManager =
                (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        if (activityManager != null) {
            try {
                activityManager.clearApplicationUserData();
                return;
            } catch (final Throwable throwable) {
                Log.w(Config.LOGTAG, "clearApplicationUserData failed", throwable);
            }
        }
        setResult(Activity.RESULT_CANCELED);
        finish();
    }

    private void applyModeToUi() {
        pinInput.setText("");
        subtitleView.setVisibility(View.GONE);
        expectedPinLength = AppLockManager.getPinLength(this);
        switch (mode) {
            case MODE_SETUP:
                setupStage = 0;
                firstEntry = null;
                titleView.setText(R.string.pin_setup_title);
                submitButton.setText(R.string.pin_continue);
                break;
            case MODE_SETUP_DURESS:
                setupStage = 0;
                firstEntry = null;
                titleView.setText(R.string.duress_pin_setup_step1);
                submitButton.setText(R.string.pin_continue);
                break;
            case MODE_DISABLE:
                setupStage = 0;
                titleView.setText(R.string.pin_disable_title);
                submitButton.setText(R.string.pin_done);
                break;
            case MODE_UNLOCK:
            default:
                if (systemUnlockMode) {
                    titleView.setText(R.string.pin_system_unlock_title);
                    pinInput.setVisibility(View.GONE);
                    submitButton.setVisibility(View.GONE);
                } else {
                    titleView.setText(R.string.pin_unlock_title);
                    submitButton.setText(R.string.pin_done);
                }
                break;
        }
        submitButton.setEnabled(false);
    }

    private void resetSetupStage() {
        setupStage = 0;
        firstEntry = null;
        titleView.setText(
                mode == MODE_SETUP_DURESS
                        ? R.string.duress_pin_setup_step1
                        : R.string.pin_setup_title);
        submitButton.setText(R.string.pin_continue);
    }

    private void configureUnlockUi() {
        if (mode != MODE_UNLOCK) {
            biometricButton.setVisibility(View.GONE);
            forgotButton.setVisibility(View.GONE);
            return;
        }
        if (systemUnlockMode) {
            forgotButton.setVisibility(View.GONE);
            biometricButton.setVisibility(View.VISIBLE);
            biometricButton.setText(R.string.pin_unlock_device);
            if (!biometricPromptShown) {
                biometricPromptShown = true;
                showBiometricPrompt();
            }
            return;
        }
        forgotButton.setVisibility(View.VISIBLE);
        final boolean eligible =
                AppLockManager.isPinEnabled(this)
                        && AppLockManager.isBiometricEnabled(this)
                        && AppLockManager.isBiometricSupported(this);
        if (!eligible) {
            biometricButton.setVisibility(View.GONE);
            return;
        }
        biometricButton.setVisibility(View.VISIBLE);
        biometricButton.setText(R.string.pin_use_fingerprint);
        if (!biometricPromptShown) {
            biometricPromptShown = true;
            showBiometricPrompt();
        }
    }

    private void showBiometricPrompt() {
        try {
            final BiometricPrompt prompt =
                    new BiometricPrompt(
                            this,
                            ContextCompat.getMainExecutor(this),
                            new BiometricPrompt.AuthenticationCallback() {
                                @Override
                                public void onAuthenticationSucceeded(
                                        final BiometricPrompt.AuthenticationResult result) {
                                    AppLockManager.onUnlockSuccess();
                                    setResult(Activity.RESULT_OK);
                                    finish();
                                }

                                @Override
                                public void onAuthenticationError(
                                        final int errorCode, final CharSequence errString) {
                                    if (systemUnlockMode && isCancellation(errorCode)) {
                                        // Cancelling the system dialog parks the task instead of
                                        // exposing the app behind it.
                                        moveTaskToBack(true);
                                        return;
                                    }
                                    showError(
                                            errString != null
                                                    ? errString
                                                    : getString(R.string.pin_wrong));
                                    if (!systemUnlockMode) {
                                        // Fall back to manual PIN entry.
                                        pinInput.requestFocus();
                                        showSystemKeyboard();
                                    }
                                }

                                @Override
                                public void onAuthenticationFailed() {
                                    // Keep the prompt open; the user can retry or fall back to
                                    // the PIN input.
                                }
                            });
            final BiometricPrompt.PromptInfo.Builder promptInfoBuilder =
                    new BiometricPrompt.PromptInfo.Builder()
                            .setTitle(
                                    systemUnlockMode
                                            ? getString(R.string.pin_system_unlock_title)
                                            : getString(R.string.pin_biometric_prompt_title))
                            .setSubtitle(
                                    systemUnlockMode
                                            ? getString(R.string.pin_system_unlock_subtitle)
                                            : getString(R.string.pin_biometric_prompt_subtitle));
            if (systemUnlockMode) {
                promptInfoBuilder.setAllowedAuthenticators(
                        BiometricManager.Authenticators.BIOMETRIC_STRONG
                                | BiometricManager.Authenticators.BIOMETRIC_WEAK
                                | BiometricManager.Authenticators.DEVICE_CREDENTIAL);
            } else {
                // Negative buttons are incompatible with DEVICE_CREDENTIAL authenticators.
                promptInfoBuilder.setNegativeButtonText(getString(R.string.cancel));
            }
            prompt.authenticate(promptInfoBuilder.build());
        } catch (final Throwable throwable) {
            // Some devices throw when no compatible hardware exists; fall back to PIN only.
            biometricButton.setVisibility(View.GONE);
        }
    }

    private void showError(final CharSequence message) {
        pinInput.setText("");
        subtitleView.setText(message);
        subtitleView.setVisibility(View.VISIBLE);
        vibrateError();
    }

    private void showResetWipeDialog() {
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.pin_reset_wipe_title)
                .setMessage(R.string.pin_reset_wipe_message)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(
                        R.string.pin_reset_wipe_confirm, (dialog, which) -> wipeLocalData())
                .show();
    }

    private void wipeLocalData() {
        final ActivityManager activityManager =
                (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        if (activityManager != null) {
            try {
                // Wipes the database, OMEMO keys, caches and preferences in one go and
                // restarts the process, so the app comes up as freshly installed.
                activityManager.clearApplicationUserData();
                return;
            } catch (final Throwable throwable) {
                Log.w(Config.LOGTAG, "clearApplicationUserData failed", throwable);
            }
        }
        wipeLocalDataFallback();
    }

    private void wipeLocalDataFallback() {
        try {
            final DatabaseBackend backend = DatabaseBackend.getInstance(this);
            for (final Account account : backend.getAccounts()) {
                backend.deleteAccount(account);
            }
        } catch (final Throwable throwable) {
            Log.w(Config.LOGTAG, "fallback data wipe failed", throwable);
        }
        AppLockManager.disablePin(this);
        setResult(Activity.RESULT_CANCELED);
        finish();
    }

    private void showSystemKeyboard() {
        pinInput.requestFocus();
        pinInput.post(
                () -> {
                    final InputMethodManager manager =
                            (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                    if (manager != null) {
                        manager.showSoftInput(pinInput, InputMethodManager.SHOW_IMPLICIT);
                    }
                });
    }

    private void stylePinInput() {
        final GradientDrawable background = new GradientDrawable();
        background.setCornerRadius(dpToPx(12f));
        background.setStroke(
                (int) dpToPx(2f),
                ColorStateList.valueOf(
                        resolveThemeColor(com.google.android.material.R.attr.colorPrimary)));
        background.setColor(Color.TRANSPARENT);
        pinInput.setBackground(background);
    }

    private static boolean isCancellation(final int errorCode) {
        return errorCode == BiometricPrompt.ERROR_CANCELED
                || errorCode == BiometricPrompt.ERROR_USER_CANCELED
                || errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON;
    }

    @SuppressWarnings("deprecation")
    private void vibrateError() {
        final Vibrator vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        if (vibrator == null || !vibrator.hasVibrator()) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            vibrator.vibrate(VibrationEffect.createOneShot(60L, VibrationEffect.DEFAULT_AMPLITUDE));
        } else {
            vibrator.vibrate(60L);
        }
    }

    private float dpToPx(final float dps) {
        return TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, dps, getResources().getDisplayMetrics());
    }

    private int resolveThemeColor(@AttrRes final int attr) {
        final TypedValue value = new TypedValue();
        getTheme().resolveAttribute(attr, value, true);
        return value.resourceId != 0 ? getColor(value.resourceId) : value.data;
    }
}