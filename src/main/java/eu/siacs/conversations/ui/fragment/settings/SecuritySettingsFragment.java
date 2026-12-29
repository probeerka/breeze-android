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

    private static final int APP_LOCK_ACTION_NONE = 0;
    private static final int APP_LOCK_ACTION_ENABLE = 1;
    private static final int APP_LOCK_ACTION_DISABLE = 2;
    private static final int APP_LOCK_ACTION_CHANGE = 3;

    private SwitchPreferenceCompat appPinEnabledPref;
    private SwitchPreferenceCompat appPinBiometricPref;
    private Preference appPinChangePref;
    private ListPreference appPinTimeoutPref;
    private int pendingAppLockAction = APP_LOCK_ACTION_NONE;

    private final ActivityResultLauncher<Intent> appLockLauncher =
            registerForActivityResult(
                    new ActivityResultContracts.StartActivityForResult(),
                    result -> {
                        final boolean succeeded = result.getResultCode() == Activity.RESULT_OK;
                        if (appPinEnabledPref != null) {
                            // Sync from the real state: setPin/disablePin already persisted it.
                            appPinEnabledPref.setChecked(
                                    AppLockManager.isPinEnabled(requireContext()));
                        }
                        if (succeeded
                                && pendingAppLockAction == APP_LOCK_ACTION_ENABLE
                                && AppLockManager.isBiometricSupported(requireContext())) {
                            // Offer biometric unlock by default right after setting up the PIN.
                            AppLockManager.setBiometricEnabled(requireContext(), true);
                            if (appPinBiometricPref != null) {
                                appPinBiometricPref.setChecked(true);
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
        appPinEnabledPref = findPreference(AppLockManager.KEY_PIN_ENABLED);
        appPinBiometricPref = findPreference(AppLockManager.KEY_PIN_BIOMETRIC);
        appPinChangePref = findPreference(APP_PIN_CHANGE);
        appPinTimeoutPref = findPreference(AppLockManager.KEY_PIN_TIMEOUT_SEC);
        if (appPinEnabledPref != null) {
            appPinEnabledPref.setChecked(AppLockManager.isPinEnabled(requireContext()));
            appPinEnabledPref.setOnPreferenceChangeListener(
                    (preference, newValue) -> {
                        // The switch never persists directly: the PIN state changes only as a
                        // result of PinLockActivity completing setup or disabling the lock.
                        if (Boolean.TRUE.equals(newValue)) {
                            launchPinLockActivity(
                                    PinLockActivity.MODE_SETUP, false, APP_LOCK_ACTION_ENABLE);
                        } else {
                            launchPinLockActivity(
                                    PinLockActivity.MODE_DISABLE, false, APP_LOCK_ACTION_DISABLE);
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
        if (appPinEnabledPref != null) {
            appPinEnabledPref.setChecked(AppLockManager.isPinEnabled(requireContext()));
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
        if (appPinEnabledPref == null) {
            return;
        }
        final boolean enabled = AppLockManager.isPinEnabled(requireContext());
        final boolean biometricSupported = AppLockManager.isBiometricSupported(requireContext());
        if (appPinChangePref != null) {
            appPinChangePref.setEnabled(enabled);
        }
        if (appPinBiometricPref != null) {
            appPinBiometricPref.setVisible(enabled && biometricSupported);
            if (!biometricSupported) {
                appPinBiometricPref.setChecked(false);
            }
        }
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
