package eu.siacs.conversations.ui.fragment.settings;

import android.app.Activity;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Toast;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.SwitchPreferenceCompat;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.common.base.Strings;
import eu.siacs.conversations.AppSettings;
import eu.siacs.conversations.R;
import eu.siacs.conversations.crypto.OmemoSetting;
import eu.siacs.conversations.services.MemorizingTrustManager;
import eu.siacs.conversations.services.QuickConversationsService;
import eu.siacs.conversations.ui.PinLockActivity;
import eu.siacs.conversations.utils.AppLockManager;
import java.security.KeyStoreException;
import java.util.ArrayList;
import java.util.Collections;

public class SecuritySettingsFragment extends XmppPreferenceFragment {

    private static final String REMOVE_TRUSTED_CERTIFICATES = "remove_trusted_certificates";
    private static final String SERVER_CONNECTION = "server_connection";
    private static final String APP_PIN_CHANGE = "app_pin_change";
    private static final String APP_DURESS_PIN = "app_duress_pin";

    private static final int APP_LOCK_ACTION_NONE = 0;
    private static final int APP_LOCK_ACTION_CHANGE = 1;
    private static final int APP_LOCK_ACTION_SET_MODE_PIN = 2;

    private ListPreference appLockModePref;
    private SwitchPreferenceCompat appPinBiometricPref;
    private Preference appPinChangePref;
    private Preference appDuressPinPref;
    private ListPreference appPinTimeoutPref;
    private int pendingAppLockAction = APP_LOCK_ACTION_NONE;

    private final ActivityResultLauncher<Intent> appLockLauncher =
            registerForActivityResult(
                    new ActivityResultContracts.StartActivityForResult(),
                    result -> {
                        final boolean succeeded = result.getResultCode() == Activity.RESULT_OK;
                        if (pendingAppLockAction == APP_LOCK_ACTION_SET_MODE_PIN) {
                            if (succeeded) {
                                applyLockMode(AppLockManager.MODE_PIN);
                                if (AppLockManager.isBiometricSupported(requireContext())) {
                                    // Offer biometric unlock by default after setting up the PIN.
                                    AppLockManager.setBiometricEnabled(requireContext(), true);
                                    if (appPinBiometricPref != null) {
                                        appPinBiometricPref.setChecked(true);
                                    }
                                }
                            } else if (appLockModePref != null) {
                                // Revert the displayed value to the actually stored mode.
                                appLockModePref.setValue(
                                        AppLockManager.getLockMode(requireContext()));
                            }
                        }
                        pendingAppLockAction = APP_LOCK_ACTION_NONE;
                        updateAppLockUi();
                    });

    @Override
    public void onCreatePreferences(@Nullable Bundle savedInstanceState, @Nullable String rootKey) {
        setPreferencesFromResource(R.xml.preferences_security, rootKey);
        final ListPreference omemo = findPreference(AppSettings.OMEMO);
        final ListPreference automaticMessageDeletion =
                findPreference(AppSettings.AUTOMATIC_MESSAGE_DELETION);
        final Preference serverConnection = findPreference(SERVER_CONNECTION);
        if (omemo == null || automaticMessageDeletion == null || serverConnection == null) {
            throw new IllegalStateException("The preference resource file is missing preferences");
        }
        omemo.setSummaryProvider(new OmemoSummaryProvider());
        setValues(
                automaticMessageDeletion,
                R.array.automatic_message_deletion_values,
                value -> timeframeValueToName(requireContext(), value));
        if (QuickConversationsService.isQuicksy()) {
            serverConnection.setVisible(false);
        }
        appLockModePref = findPreference(AppLockManager.KEY_LOCK_MODE);
        appPinBiometricPref = findPreference(AppLockManager.KEY_PIN_BIOMETRIC);
        appPinChangePref = findPreference(APP_PIN_CHANGE);
        appDuressPinPref = findPreference(APP_DURESS_PIN);
        appPinTimeoutPref = findPreference(AppLockManager.KEY_PIN_TIMEOUT_SEC);
        if (appLockModePref != null) {
            appLockModePref.setValue(AppLockManager.getLockMode(requireContext()));
            appLockModePref.setOnPreferenceChangeListener(
                    (preference, newValue) -> {
                        // The list never persists directly: every mode change goes through
                        // validation (PIN setup or device-credential support) first.
                        final String selectedMode = (String) newValue;
                        if (AppLockManager.MODE_PIN.equals(selectedMode)) {
                            launchPinLockActivity(
                                    PinLockActivity.MODE_SETUP,
                                    false,
                                    APP_LOCK_ACTION_SET_MODE_PIN);
                        } else if (AppLockManager.MODE_SYSTEM.equals(selectedMode)) {
                            if (AppLockManager.isSystemLockSupported(requireContext())) {
                                applyLockMode(AppLockManager.MODE_SYSTEM);
                            } else {
                                Toast.makeText(
                                                requireContext(),
                                                R.string.pref_app_lock_system_unavailable,
                                                Toast.LENGTH_LONG)
                                        .show();
                            }
                        } else {
                            applyLockMode(AppLockManager.MODE_OFF);
                        }
                        return false;
                    });
        }
        if (appPinTimeoutPref != null) {
            setValues(
                    appPinTimeoutPref,
                    R.array.app_lock_timeout_values,
                    value -> appLockTimeoutName(requireContext(), value));
        }
        updateAppLockUi();
    }

    @Override
    protected void onSharedPreferenceChanged(@NonNull String key) {
        super.onSharedPreferenceChanged(key);
        switch (key) {
            case AppSettings.OMEMO -> {
                OmemoSetting.load(requireContext());
            }
            case AppSettings.TRUST_SYSTEM_CA_STORE -> {
                requireService().updateMemorizingTrustManager();
                reconnectAccounts();
            }
            case AppSettings.REQUIRE_CHANNEL_BINDING, AppSettings.REQUIRE_TLS_V1_3 -> {
                reconnectAccounts();
            }
            case AppSettings.AUTOMATIC_MESSAGE_DELETION -> {
                requireService().expireOldMessages(true);
            }
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        if (appLockModePref != null) {
            appLockModePref.setValue(AppLockManager.getLockMode(requireContext()));
        }
        updateAppLockUi();
    }

    @Override
    public void onStart() {
        super.onStart();
        requireActivity().setTitle(R.string.pref_title_security);
    }

    @Override
    public boolean onPreferenceTreeClick(final Preference preference) {
        if (REMOVE_TRUSTED_CERTIFICATES.equals(preference.getKey())) {
            showRemoveCertificatesDialog();
            return true;
        }
        if (APP_PIN_CHANGE.equals(preference.getKey())) {
            launchPinLockActivity(PinLockActivity.MODE_DISABLE, true, APP_LOCK_ACTION_CHANGE);
            return true;
        }
        if (APP_DURESS_PIN.equals(preference.getKey())) {
            if (AppLockManager.isDuressPinEnabled(requireContext())) {
                showDuressPinActionsDialog();
            } else {
                launchPinLockActivity(
                        PinLockActivity.MODE_SETUP_DURESS, false, APP_LOCK_ACTION_NONE);
            }
            return true;
        }
        return super.onPreferenceTreeClick(preference);
    }

    private void launchPinLockActivity(
            final int mode, final boolean chainToSetup, final int action) {
        final Intent intent = new Intent(requireActivity(), PinLockActivity.class);
        intent.putExtra(PinLockActivity.EXTRA_MODE, mode);
        if (chainToSetup) {
            intent.putExtra(PinLockActivity.EXTRA_CHAIN_TO_SETUP, true);
        }
        pendingAppLockAction = action;
        appLockLauncher.launch(intent);
    }

    private void updateAppLockUi() {
        if (appLockModePref == null) {
            return;
        }
        final String mode = AppLockManager.getLockMode(requireContext());
        final boolean pinMode = AppLockManager.MODE_PIN.equals(mode);
        final boolean lockActive = AppLockManager.isLockEnabled(requireContext());
        final boolean biometricSupported = AppLockManager.isBiometricSupported(requireContext());
        appLockModePref.setSummary(modeSummary(mode));
        if (appPinChangePref != null) {
            appPinChangePref.setEnabled(pinMode && AppLockManager.isPinEnabled(requireContext()));
        }
        if (appDuressPinPref != null) {
            appDuressPinPref.setVisible(pinMode);
            appDuressPinPref.setSummary(
                    AppLockManager.isDuressPinEnabled(requireContext())
                            ? getString(R.string.duress_pin_summary_on)
                            : getString(R.string.duress_pin_summary_off));
        }
        if (appPinBiometricPref != null) {
            appPinBiometricPref.setVisible(pinMode && biometricSupported);
            if (!biometricSupported) {
                appPinBiometricPref.setChecked(false);
            }
        }
        if (appPinTimeoutPref != null) {
            appPinTimeoutPref.setVisible(lockActive);
        }
    }

    private void applyLockMode(final String mode) {
        AppLockManager.setLockMode(requireContext(), mode);
        if (appLockModePref != null) {
            appLockModePref.setValue(mode);
        }
        updateAppLockUi();
    }

    private String modeSummary(final String mode) {
        final int resId;
        if (AppLockManager.MODE_SYSTEM.equals(mode)) {
            resId = R.string.pref_lock_mode_system;
        } else if (AppLockManager.MODE_PIN.equals(mode)) {
            resId = R.string.pref_lock_mode_pin;
        } else {
            resId = R.string.pref_lock_mode_off;
        }
        return getString(resId);
    }

    private static String appLockTimeoutName(final Context context, final int value) {
        return switch (value) {
            case AppLockManager.TIMEOUT_ONE_MINUTE ->
                    context.getString(R.string.app_lock_timeout_1_minute);
            case AppLockManager.TIMEOUT_FIVE_MINUTES ->
                    context.getString(R.string.app_lock_timeout_5_minutes);
            case AppLockManager.TIMEOUT_RESTART_ONLY ->
                    context.getString(R.string.app_lock_timeout_restart_only);
            default -> context.getString(R.string.app_lock_timeout_immediately);
        };
    }

    private void showDuressPinActionsDialog() {
        new MaterialAlertDialogBuilder(requireActivity())
                .setTitle(R.string.duress_pin_title)
                .setItems(
                        new CharSequence[] {
                            getString(R.string.duress_pin_action_change),
                            getString(R.string.duress_pin_action_remove)
                        },
                        (dialog, which) -> {
                            if (which == 0) {
                                launchPinLockActivity(
                                        PinLockActivity.MODE_SETUP_DURESS,
                                        false,
                                        APP_LOCK_ACTION_NONE);
                            } else {
                                AppLockManager.clearDuressPin(requireContext());
                                updateAppLockUi();
                            }
                        })
                .show();
    }

    private void showRemoveCertificatesDialog() {
        final MemorizingTrustManager mtm = requireService().getMemorizingTrustManager();
        final ArrayList<String> aliases = Collections.list(mtm.getCertificates());
        if (aliases.isEmpty()) {
            Toast.makeText(requireActivity(), R.string.toast_no_trusted_certs, Toast.LENGTH_LONG)
                    .show();
            return;
        }
        final ArrayList<Integer> selectedItems = new ArrayList<>();
        final MaterialAlertDialogBuilder dialogBuilder =
                new MaterialAlertDialogBuilder(requireActivity());
        dialogBuilder.setTitle(getString(R.string.dialog_manage_certs_title));
        dialogBuilder.setMultiChoiceItems(
                aliases.toArray(new CharSequence[0]),
                null,
                (dialog, indexSelected, isChecked) -> {
                    if (isChecked) {
                        selectedItems.add(indexSelected);
                    } else if (selectedItems.contains(indexSelected)) {
                        selectedItems.remove(Integer.valueOf(indexSelected));
                    }
                    if (dialog instanceof AlertDialog alertDialog) {
                        alertDialog
                                .getButton(DialogInterface.BUTTON_POSITIVE)
                                .setEnabled(!selectedItems.isEmpty());
                    }
                });

        dialogBuilder.setPositiveButton(
                getString(R.string.dialog_manage_certs_positivebutton),
                (dialog, which) -> confirmCertificateDeletion(aliases, selectedItems));
        dialogBuilder.setNegativeButton(R.string.cancel, null);
        final AlertDialog removeCertsDialog = dialogBuilder.create();
        removeCertsDialog.show();
        removeCertsDialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
    }

    private void confirmCertificateDeletion(
            final ArrayList<String> aliases, final ArrayList<Integer> selectedItems) {
        final int count = selectedItems.size();
        if (count == 0) {
            return;
        }
        final MemorizingTrustManager mtm = requireService().getMemorizingTrustManager();
        for (int i = 0; i < count; i++) {
            try {
                final int item = Integer.parseInt(selectedItems.get(i).toString());
                final String alias = aliases.get(item);
                mtm.deleteCertificate(alias);
            } catch (final KeyStoreException e) {
                Toast.makeText(
                                requireActivity(),
                                "Error: " + e.getLocalizedMessage(),
                                Toast.LENGTH_LONG)
                        .show();
            }
        }
        reconnectAccounts();
        Toast.makeText(
                        requireActivity(),
                        getResources()
                                .getQuantityString(
                                        R.plurals.toast_delete_certificates, count, count),
                        Toast.LENGTH_LONG)
                .show();
    }

    private static class OmemoSummaryProvider
            implements Preference.SummaryProvider<ListPreference> {

        @Nullable
        @Override
        public CharSequence provideSummary(@NonNull ListPreference preference) {
            final var context = preference.getContext();
            final var sharedPreferences = preference.getSharedPreferences();
            final String value;
            if (sharedPreferences == null) {
                value = null;
            } else {
                value =
                        sharedPreferences.getString(
                                preference.getKey(),
                                context.getString(R.string.omemo_setting_default));
            }
            return switch (Strings.nullToEmpty(value)) {
                case "always" -> context.getString(R.string.pref_omemo_setting_summary_always);
                case "default_off" ->
                        context.getString(R.string.pref_omemo_setting_summary_default_off);
                default -> context.getString(R.string.pref_omemo_setting_summary_default_on);
            };
        }
    }
}
