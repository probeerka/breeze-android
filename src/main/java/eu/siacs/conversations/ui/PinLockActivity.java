package eu.siacs.conversations.ui;

import android.animation.ObjectAnimator;
import android.app.Activity;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.TypedValue;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.TextView;
import androidx.annotation.AttrRes;
import androidx.appcompat.app.AppCompatActivity;
import androidx.biometric.BiometricPrompt;
import androidx.core.content.ContextCompat;
import eu.siacs.conversations.R;
import eu.siacs.conversations.utils.AppLockManager;

/**
 * Fullscreen PIN entry screen used to unlock, set up or disable the app lock. The window is marked
 * {@link WindowManager.LayoutParams#FLAG_SECURE} so its content never appears in screenshots or
 * the recent-apps overview.
 */
public class PinLockActivity extends AppCompatActivity {

    public static final String EXTRA_MODE = "mode";
    public static final String EXTRA_CHAIN_TO_SETUP = "chain_to_setup";

    public static final int MODE_UNLOCK = 0;
    public static final int MODE_SETUP = 1;
    public static final int MODE_DISABLE = 2;

    private static final int PIN_LENGTH = 4;
    private static final long SUBMIT_DELAY_MS = 150L;

    private int mode;
    private boolean chainToSetup;
    private int setupStage;
    private String firstEntry;

    private final StringBuilder entered = new StringBuilder();

    private View dotsContainer;
    private ImageView[] dotViews;
    private TextView titleView;
    private TextView errorView;
    private ImageButton biometricButton;
    private boolean biometricPromptShown;

    @Override
    protected void onCreate(final Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        setContentView(R.layout.activity_pin_lock);

        titleView = findViewById(R.id.pin_lock_title);
        errorView = findViewById(R.id.pin_lock_error);
        dotsContainer = findViewById(R.id.pin_dots);
        biometricButton = findViewById(R.id.btn_biometric);
        dotViews =
                new ImageView[] {
                    findViewById(R.id.dot_0),
                    findViewById(R.id.dot_1),
                    findViewById(R.id.dot_2),
                    findViewById(R.id.dot_3),
                };

        bindDigit(R.id.btn_key_0, '0');
        bindDigit(R.id.btn_key_1, '1');
        bindDigit(R.id.btn_key_2, '2');
        bindDigit(R.id.btn_key_3, '3');
        bindDigit(R.id.btn_key_4, '4');
        bindDigit(R.id.btn_key_5, '5');
        bindDigit(R.id.btn_key_6, '6');
        bindDigit(R.id.btn_key_7, '7');
        bindDigit(R.id.btn_key_8, '8');
        bindDigit(R.id.btn_key_9, '9');
        findViewById(R.id.btn_delete).setOnClickListener(v -> onDeletePressed());
        biometricButton.setOnClickListener(v -> showBiometricPrompt());

        mode = getIntent().getIntExtra(EXTRA_MODE, MODE_UNLOCK);
        chainToSetup = getIntent().getBooleanExtra(EXTRA_CHAIN_TO_SETUP, false);

        if (mode == MODE_UNLOCK && !AppLockManager.isPinEnabled(this)) {
            // The lock was disabled while we were not around; nothing to unlock.
            finish();
            return;
        }
        applyModeToUi();
        configureBiometricButton();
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

    private void bindDigit(final int viewId, final char digit) {
        final Button button = findViewById(viewId);
        button.setOnClickListener(
                v -> {
                    errorView.setVisibility(View.GONE);
                    onDigitPressed(digit);
                });
    }

    private void onDigitPressed(final char digit) {
        if (entered.length() >= PIN_LENGTH) {
            return;
        }
        entered.append(digit);
        updateDots();
        if (entered.length() == PIN_LENGTH) {
            dotsContainer.postDelayed(this::submitEnteredPin, SUBMIT_DELAY_MS);
        }
    }

    private void onDeletePressed() {
        if (entered.length() > 0) {
            entered.deleteCharAt(entered.length() - 1);
            updateDots();
        }
    }

    private void submitEnteredPin() {
        switch (mode) {
            case MODE_SETUP:
                submitSetupPin();
                break;
            case MODE_DISABLE:
            case MODE_UNLOCK:
            default:
                submitVerifyPin();
                break;
        }
    }

    private void submitSetupPin() {
        if (setupStage == 0) {
            firstEntry = entered.toString();
            entered.setLength(0);
            updateDots();
            setupStage = 1;
            titleView.setText(R.string.pin_confirm_title);
            return;
        }
        if (firstEntry != null && entered.toString().equals(firstEntry)) {
            AppLockManager.setPin(this, firstEntry);
            setResult(Activity.RESULT_OK);
            finish();
            return;
        }
        showError(getString(R.string.pin_mismatch));
        setupStage = 0;
        firstEntry = null;
        titleView.setText(R.string.pin_setup_title);
    }

    private void submitVerifyPin() {
        if (!AppLockManager.verifyPin(this, entered.toString())) {
            showError(getString(R.string.pin_wrong));
            return;
        }
        if (mode == MODE_UNLOCK) {
            AppLockManager.unlock();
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

    private void applyModeToUi() {
        entered.setLength(0);
        errorView.setVisibility(View.GONE);
        switch (mode) {
            case MODE_SETUP:
                setupStage = 0;
                firstEntry = null;
                titleView.setText(R.string.pin_setup_title);
                break;
            case MODE_DISABLE:
                setupStage = 0;
                titleView.setText(R.string.pin_disable_title);
                break;
            case MODE_UNLOCK:
            default:
                titleView.setText(R.string.pin_unlock_title);
                break;
        }
        updateDots();
    }

    private void configureBiometricButton() {
        final boolean eligible =
                mode == MODE_UNLOCK
                        && AppLockManager.isPinEnabled(this)
                        && AppLockManager.isBiometricEnabled(this)
                        && AppLockManager.isBiometricSupported(this);
        if (!eligible) {
            biometricButton.setVisibility(View.GONE);
            return;
        }
        biometricButton.setVisibility(View.VISIBLE);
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
                                    AppLockManager.unlock();
                                    setResult(Activity.RESULT_OK);
                                    finish();
                                }

                                @Override
                                public void onAuthenticationError(
                                        final int errorCode, final CharSequence errString) {
                                    showError(
                                            errString != null
                                                    ? errString
                                                    : getString(R.string.pin_wrong));
                                }

                                @Override
                                public void onAuthenticationFailed() {
                                    // Keep the prompt open; the user can retry or fall back to
                                    // the PIN keypad.
                                }
                            });
            final BiometricPrompt.PromptInfo promptInfo =
                    new BiometricPrompt.PromptInfo.Builder()
                            .setTitle(getString(R.string.pin_biometric_prompt_title))
                            .setSubtitle(getString(R.string.pin_biometric_prompt_subtitle))
                            .setNegativeButtonText(getString(R.string.cancel))
                            .build();
            prompt.authenticate(promptInfo);
        } catch (final Throwable throwable) {
            // Some devices throw when no compatible hardware exists; fall back to PIN only.
            biometricButton.setVisibility(View.GONE);
        }
    }

    private void showError(final CharSequence message) {
        errorView.setText(message);
        errorView.setVisibility(View.VISIBLE);
        vibrateError();
        shakeDots();
        entered.setLength(0);
        updateDots();
    }

    private void updateDots() {
        final int filledColor = resolveThemeColor(com.google.android.material.R.attr.colorPrimary);
        final int emptyColor = resolveThemeColor(android.R.attr.colorControlNormal);
        for (int i = 0; i < dotViews.length; i++) {
            final ImageView dot = dotViews[i];
            if (i < entered.length()) {
                dot.setImageResource(R.drawable.ic_pin_dot_filled);
                dot.setColorFilter(filledColor);
            } else {
                dot.setImageResource(R.drawable.ic_pin_dot_empty);
                dot.setColorFilter(emptyColor);
            }
        }
    }

    private void shakeDots() {
        dotsContainer.animate().cancel();
        final ObjectAnimator shake =
                ObjectAnimator.ofFloat(
                        dotsContainer, View.TRANSLATION_X, 0f, -14f, 14f, -8f, 8f, 0f);
        shake.setDuration(420L);
        shake.start();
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

    private int resolveThemeColor(@AttrRes final int attr) {
        final TypedValue value = new TypedValue();
        getTheme().resolveAttribute(attr, value, true);
        return value.resourceId != 0 ? getColor(value.resourceId) : value.data;
    }
}