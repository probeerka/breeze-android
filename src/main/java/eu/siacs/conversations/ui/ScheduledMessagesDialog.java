package eu.siacs.conversations.ui;

import android.app.DatePickerDialog;
import android.app.TimePickerDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.FragmentActivity;
import com.google.android.material.datepicker.MaterialDatePicker;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.timepicker.MaterialTimePicker;
import com.google.common.base.Strings;
import com.google.common.util.concurrent.FutureCallback;
import com.google.common.util.concurrent.Futures;
import eu.siacs.conversations.R;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.manager.ScheduledMessageManager;
import eu.siacs.conversations.xmpp.manager.ScheduledMessageManager.ScheduledEntry;
import eu.siacs.conversations.xmpp.manager.ScheduledMessageManager.ScheduledException;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.function.LongConsumer;

/**
 * Dialog listing the messages this account has scheduled on the server but that have not been
 * delivered yet (the server drops an entry as soon as its timer fires). Messages can be edited
 * or cancelled from here. Editing is implemented as cancel + re-schedule because the protocol
 * has no update operation; the full plaintext needed for that is cached locally at scheduling
 * time (server previews are truncated).
 */
public class ScheduledMessagesDialog {

    public static void show(final XmppActivity activity, final Conversation conversation) {
        final var connection = conversation.getAccount().getXmppConnection();
        if (connection == null || !conversation.getAccount().isOnlineAndConnected()) {
            // IQs are silently dropped on unbound streams, so don't even try
            Toast.makeText(activity, R.string.scheduled_offline, Toast.LENGTH_SHORT).show();
            return;
        }
        final var manager = connection.getManager(ScheduledMessageManager.class);

        final var content =
                LayoutInflater.from(activity)
                        .inflate(R.layout.dialog_scheduled_messages, null);
        final ProgressBar progress = content.findViewById(R.id.scheduled_progress);
        final TextView empty = content.findViewById(R.id.scheduled_empty);
        final ScrollView scroll = content.findViewById(R.id.scheduled_scroll);
        final LinearLayout container = content.findViewById(R.id.scheduled_container);

        final AlertDialog dialog =
                new MaterialAlertDialogBuilder(activity)
                        .setTitle(R.string.scheduled_messages)
                        .setView(content)
                        .setPositiveButton(R.string.ok, null)
                        .create();
        dialog.show();

        refreshList(activity, conversation, progress, empty, scroll, container, manager);
    }

    private static void refreshList(
            final XmppActivity activity,
            final Conversation conversation,
            final ProgressBar progress,
            final TextView empty,
            final ScrollView scroll,
            final LinearLayout container,
            final ScheduledMessageManager manager) {
        progress.setVisibility(View.VISIBLE);
        empty.setVisibility(View.GONE);
        scroll.setVisibility(View.GONE);
        // List everything scheduled for the whole account; each row shows its recipient
        final var future = manager.queryScheduledMessages(null);
        Futures.addCallback(
                future,
                new FutureCallback<List<ScheduledEntry>>() {
                    @Override
                    public void onSuccess(final List<ScheduledEntry> entries) {
                        populate(
                                activity,
                                conversation,
                                progress,
                                empty,
                                scroll,
                                container,
                                entries,
                                manager);
                    }

                    @Override
                    public void onFailure(final Throwable throwable) {
                        progress.setVisibility(View.GONE);
                        empty.setText(stringResFor(throwable, R.string.scheduled_load_failed));
                        empty.setVisibility(View.VISIBLE);
                    }
                },
                ContextCompat.getMainExecutor(activity));
    }

    private static void populate(
            final XmppActivity activity,
            final Conversation conversation,
            final ProgressBar progress,
            final TextView empty,
            final ScrollView scroll,
            final LinearLayout container,
            final List<ScheduledEntry> entries,
            final ScheduledMessageManager manager) {
        progress.setVisibility(View.GONE);
        if (entries.isEmpty()) {
            empty.setVisibility(View.VISIBLE);
            return;
        }
        scroll.setVisibility(View.VISIBLE);
        container.removeAllViews();
        for (final var entry : entries) {
            final var row =
                    LayoutInflater.from(activity)
                            .inflate(R.layout.item_scheduled_message, container, false);
            ((TextView) row.findViewById(R.id.scheduled_deliver_at))
                    .setText(formatDeliverAt(entry.deliverAtUnixSec));
            ((TextView) row.findViewById(R.id.scheduled_recipient))
                    .setText(entry.to == null ? "" : entry.to.toString());
            ((TextView) row.findViewById(R.id.scheduled_preview))
                    .setText(Strings.isNullOrEmpty(entry.preview) ? "…" : entry.preview);
            row.findViewById(R.id.scheduled_edit)
                    .setOnClickListener(
                            v ->
                                    edit(
                                            activity,
                                            conversation,
                                            manager,
                                            entry,
                                            container,
                                            empty,
                                            progress,
                                            scroll));
            row.findViewById(R.id.scheduled_cancel)
                    .setOnClickListener(v -> cancel(activity, manager, entry, row, container, empty));
            container.addView(row);
        }
    }

    private static void cancel(
            final XmppActivity activity,
            final ScheduledMessageManager manager,
            final ScheduledEntry entry,
            final View row,
            final LinearLayout container,
            final TextView empty) {
        final var future = manager.cancelScheduledMessage(entry.id);
        Futures.addCallback(
                future,
                new FutureCallback<Void>() {
                    @Override
                    public void onSuccess(final Void unused) {
                        container.removeView(row);
                        if (container.getChildCount() == 0) {
                            empty.setVisibility(View.VISIBLE);
                        }
                    }

                    @Override
                    public void onFailure(final Throwable throwable) {
                        toastError(activity, throwable, R.string.scheduled_cancel_failed);
                    }
                },
                ContextCompat.getMainExecutor(activity));
    }

    private static void edit(
            final XmppActivity activity,
            final Conversation conversation,
            final ScheduledMessageManager manager,
            final ScheduledEntry entry,
            final LinearLayout container,
            final TextView empty,
            final ProgressBar progress,
            final ScrollView scroll) {
        final var content =
                LayoutInflater.from(activity)
                        .inflate(R.layout.dialog_edit_scheduled_message, null);
        final EditText textInput = content.findViewById(R.id.scheduled_edit_text);
        final TextView timeView = content.findViewById(R.id.scheduled_edit_time);

        final var cachedText = manager.cachedText(entry.id);
        textInput.setText(cachedText != null ? cachedText : Strings.nullToEmpty(entry.preview));
        textInput.setSelection(textInput.getText().length());

        final long[] deliverAt = {entry.deliverAtUnixSec};
        timeView.setText(formatDeliverAt(deliverAt[0]));
        timeView.setOnClickListener(v -> pickTime(activity, deliverAt, timeView));

        final AlertDialog dialog =
                new MaterialAlertDialogBuilder(activity)
                        .setTitle(R.string.scheduled_edit_title)
                        .setView(content)
                        .setNegativeButton(R.string.cancel, null)
                        .setPositiveButton(R.string.save, null)
                        .create();
        dialog.setOnShowListener(
                d ->
                        dialog.getButton(DialogInterface.BUTTON_POSITIVE)
                                .setOnClickListener(
                                        v -> {
                                            final String text =
                                                    textInput.getText().toString().trim();
                                            if (text.isEmpty()) {
                                                Toast.makeText(
                                                                activity,
                                                                R.string.scheduled_empty_text,
                                                                Toast.LENGTH_SHORT)
                                                        .show();
                                                return;
                                            }
                                            final long nowSec =
                                                    System.currentTimeMillis() / 1000;
                                            if (deliverAt[0] <= nowSec) {
                                                Toast.makeText(
                                                                activity,
                                                                R.string.scheduled_must_be_future,
                                                                Toast.LENGTH_SHORT)
                                                        .show();
                                                return;
                                            }
                                            if (deliverAt[0] > nowSec + 365L * 24 * 3600) {
                                                Toast.makeText(
                                                                activity,
                                                                R.string.scheduled_too_far_future,
                                                                Toast.LENGTH_SHORT)
                                                        .show();
                                                return;
                                            }
                                            final var connection =
                                                    conversation.getAccount().getXmppConnection();
                                            if (connection == null
                                                    || !conversation.getAccount()
                                                            .isOnlineAndConnected()) {
                                                Toast.makeText(
                                                                activity,
                                                                R.string.scheduled_offline,
                                                                Toast.LENGTH_SHORT)
                                                        .show();
                                                return;
                                            }
                                            final Conversation target =
                                                    findConversation(activity, entry.to);
                                            if (target == null) {
                                                Toast.makeText(
                                                                activity,
                                                                R.string.scheduled_conversation_not_found,
                                                                Toast.LENGTH_LONG)
                                                        .show();
                                                return;
                                            }
                                            dialog.dismiss();
                                            reschedule(
                                                    activity,
                                                    manager,
                                                    target,
                                                    entry,
                                                    text,
                                                    deliverAt[0],
                                                    container,
                                                    empty,
                                                    progress,
                                                    scroll);
                                        }));
        dialog.show();
    }

    /** Cancel + re-schedule, because the protocol offers no update operation. */
    private static void reschedule(
            final XmppActivity activity,
            final ScheduledMessageManager manager,
            final Conversation conversation,
            final ScheduledEntry entry,
            final String text,
            final long deliverAtUnixSec,
            final LinearLayout container,
            final TextView empty,
            final ProgressBar progress,
            final ScrollView scroll) {
        final int encryption = manager.cachedEncryption(entry.id);
        final Message message =
                new Message(
                        conversation,
                        text,
                        encryption >= 0 ? encryption : conversation.getNextEncryption());
        message.setThread(conversation.getThread());
        final var deleteFuture = manager.deleteScheduledMessage(entry.id);
        Futures.addCallback(
                deleteFuture,
                new FutureCallback<Boolean>() {
                    @Override
                    public void onSuccess(final Boolean deleted) {
                        if (!deleted) {
                            Toast.makeText(
                                            activity,
                                            R.string.scheduled_already_delivered,
                                            Toast.LENGTH_LONG)
                                    .show();
                            refreshList(
                                    activity,
                                    conversation,
                                    progress,
                                    empty,
                                    scroll,
                                    container,
                                    manager);
                            return;
                        }
                        final var scheduleFuture =
                                manager.scheduleMessage(message, deliverAtUnixSec);
                        Futures.addCallback(
                                scheduleFuture,
                                new FutureCallback<String>() {
                                    @Override
                                    public void onSuccess(final String serverId) {
                                        Toast.makeText(
                                                        activity,
                                                        R.string.scheduled_success,
                                                        Toast.LENGTH_SHORT)
                                                .show();
                                        refreshList(
                                                activity,
                                                conversation,
                                                progress,
                                                empty,
                                                scroll,
                                                container,
                                                manager);
                                    }

                                    @Override
                                    public void onFailure(final Throwable throwable) {
                                        Toast.makeText(
                                                        activity,
                                                        R.string.scheduled_reschedule_failed,
                                                        Toast.LENGTH_LONG)
                                                .show();
                                        refreshList(
                                                activity,
                                                conversation,
                                                progress,
                                                empty,
                                                scroll,
                                                container,
                                                manager);
                                    }
                                },
                                ContextCompat.getMainExecutor(activity));
                    }

                    @Override
                    public void onFailure(final Throwable throwable) {
                        toastError(activity, throwable, R.string.scheduled_cancel_failed);
                    }
                },
                ContextCompat.getMainExecutor(activity));
    }

    private static void pickTime(
            final XmppActivity activity, final long[] deliverAt, final TextView timeView) {
        final Calendar current = Calendar.getInstance();
        current.setTimeInMillis(deliverAt[0] * 1000L);
        final Calendar today = Calendar.getInstance();
        final DatePickerDialog datePickerDialog =
                new DatePickerDialog(
                        activity,
                        (view, year, month, dayOfMonth) -> {
                            final TimePickerDialog timePickerDialog =
                                    new TimePickerDialog(
                                            activity,
                                            (timeView2, hourOfDay, minute) -> {
                                                final Calendar when = Calendar.getInstance();
                                                when.set(year, month, dayOfMonth, hourOfDay, minute, 0);
                                                when.set(Calendar.MILLISECOND, 0);
                                                deliverAt[0] = when.getTimeInMillis() / 1000;
                                                timeView.setText(formatDeliverAt(deliverAt[0]));
                                            },
                                            current.get(Calendar.HOUR_OF_DAY),
                                            current.get(Calendar.MINUTE),
                                            android.text.format.DateFormat.is24HourFormat(activity));
                            timePickerDialog.setTitle(R.string.scheduled_pick_time);
                            timePickerDialog.show();
                        },
                        current.get(Calendar.YEAR),
                        current.get(Calendar.MONTH),
                        current.get(Calendar.DAY_OF_MONTH));
        datePickerDialog.setTitle(R.string.scheduled_pick_date);
        datePickerDialog.getDatePicker().setMinDate(today.getTimeInMillis());
        datePickerDialog.show();
    }

    private static Conversation findConversation(final XmppActivity activity, final Jid to) {
        if (to == null) {
            return null;
        }
        for (final var candidate : activity.xmppConnectionService.getConversations()) {
            if (candidate.getAddress() != null
                    && candidate.getAddress().asBareJid().equals(to.asBareJid())) {
                return candidate;
            }
        }
        return null;
    }

    /** Formats a unix timestamp in the local time zone and locale. */
    private static String formatDeliverAt(final long deliverAtUnixSec) {
        final var date = new Date(deliverAtUnixSec * 1000L);
        return DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, Locale.getDefault())
                .format(date);
    }

    public static void toastError(
            final Context context, final Throwable throwable, @StringRes final int fallback) {
        Toast.makeText(context, stringResFor(throwable, fallback), Toast.LENGTH_LONG).show();
    }

    @StringRes
    private static int stringResFor(final Throwable throwable, @StringRes final int fallback) {
        if (throwable instanceof ScheduledException scheduledException) {
            return switch (scheduledException.errorType) {
                case LIMIT_REACHED -> R.string.scheduled_limit_reached;
                case NOT_SUPPORTED -> R.string.scheduled_not_supported;
                case FORBIDDEN -> R.string.scheduled_forbidden;
                case BAD_REQUEST -> R.string.scheduled_bad_request;
                case MESSAGE_TOO_LARGE -> R.string.scheduled_too_large;
                case ENCRYPTION_FAILED -> R.string.scheduled_encryption_failed;
                default -> fallback;
            };
        }
        return fallback;
    }

    /**
     * Shows the quick-pick presets dialog for choosing a delivery time and, for the custom
     * option, the date and time pickers. Invokes {@code onTimePicked} with the chosen absolute
     * delivery time in unix seconds. Shared by scheduling from the chat input and rescheduling
     * on the scheduled-messages screen.
     */
    public static void pickDeliveryTime(
            final FragmentActivity activity,
            final long initialUnixSec,
            final LongConsumer onTimePicked) {
        pickDeliveryTime(activity, initialUnixSec, null, onTimePicked);
    }

    /**
     * Same as {@link #pickDeliveryTime(FragmentActivity, long, LongConsumer)}, but when
     * {@code onWhenOnline} is non-null the dialog also offers a "When online" option that
     * schedules the message with the server trigger {@code "online"} (delivered as soon as the
     * recipient becomes available). Only meaningful for single conversations.
     */
    public static void pickDeliveryTime(
            final FragmentActivity activity,
            final long initialUnixSec,
            @Nullable final Runnable onWhenOnline,
            final LongConsumer onTimePicked) {
        final Calendar now = Calendar.getInstance();
        final List<String> labels = new ArrayList<>();
        final List<Long> times = new ArrayList<>();
        labels.add(activity.getString(R.string.schedule_preset_15m));
        times.add(now.getTimeInMillis() / 1000L + 15 * 60);
        labels.add(activity.getString(R.string.schedule_preset_1h));
        times.add(now.getTimeInMillis() / 1000L + 60 * 60);
        // Offer "today at 20:00" only while there is still meaningful buffer left
        final int minutesOfDay = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE);
        if (minutesOfDay < 19 * 60 + 30) {
            final Calendar evening = Calendar.getInstance();
            evening.set(Calendar.HOUR_OF_DAY, 20);
            evening.set(Calendar.MINUTE, 0);
            evening.set(Calendar.SECOND, 0);
            evening.set(Calendar.MILLISECOND, 0);
            labels.add(activity.getString(R.string.schedule_preset_today_evening));
            times.add(evening.getTimeInMillis() / 1000L);
        }
        final Calendar tomorrow = Calendar.getInstance();
        tomorrow.add(Calendar.DAY_OF_YEAR, 1);
        tomorrow.set(Calendar.HOUR_OF_DAY, 9);
        tomorrow.set(Calendar.MINUTE, 0);
        tomorrow.set(Calendar.SECOND, 0);
        tomorrow.set(Calendar.MILLISECOND, 0);
        labels.add(activity.getString(R.string.schedule_preset_tomorrow_morning));
        times.add(tomorrow.getTimeInMillis() / 1000L);
        int whenOnlineIndex = -1;
        if (onWhenOnline != null) {
            labels.add(activity.getString(R.string.schedule_preset_when_online));
            times.add(null);
            whenOnlineIndex = labels.size() - 1;
        }
        // Lambda capture requires an effectively final variable
        final int finalWhenOnlineIndex = whenOnlineIndex;
        labels.add(activity.getString(R.string.schedule_preset_custom));
        times.add(null);

        new MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.schedule_preset_title)
                .setItems(
                        labels.toArray(new CharSequence[0]),
                        (dialog, which) -> {
                            if (which == finalWhenOnlineIndex) {
                                onWhenOnline.run();
                            } else {
                                final Long time = times.get(which);
                                if (time == null) {
                                    pickCustomDateTime(activity, initialUnixSec, onTimePicked);
                                } else {
                                    acceptTime(activity, time, onTimePicked);
                                }
                            }
                        })
                .show();
    }

    private static void acceptTime(
            final FragmentActivity activity,
            final long deliverAtUnixSec,
            final LongConsumer onTimePicked) {
        final long nowSec = System.currentTimeMillis() / 1000;
        if (deliverAtUnixSec <= nowSec) {
            Toast.makeText(activity, R.string.scheduled_must_be_future, Toast.LENGTH_SHORT).show();
            return;
        }
        if (deliverAtUnixSec > nowSec + 365L * 24 * 3600) {
            Toast.makeText(activity, R.string.scheduled_too_far_future, Toast.LENGTH_SHORT).show();
            return;
        }
        onTimePicked.accept(deliverAtUnixSec);
    }

    private static void pickCustomDateTime(
            final FragmentActivity activity,
            final long initialUnixSec,
            final LongConsumer onTimePicked) {
        final Calendar current = Calendar.getInstance();
        current.setTimeInMillis(initialUnixSec * 1000L);
        final MaterialDatePicker<Long> datePicker =
                MaterialDatePicker.Builder.datePicker()
                        .setTitleText(activity.getString(R.string.scheduled_pick_date))
                        .setSelection(current.getTimeInMillis())
                        .build();
        datePicker.addOnPositiveButtonClickListener(
                selection -> {
                    final Calendar day = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
                    day.setTimeInMillis(selection);
                    final MaterialTimePicker timePicker =
                            new MaterialTimePicker.Builder()
                                    .setHour(current.get(Calendar.HOUR_OF_DAY))
                                    .setMinute(current.get(Calendar.MINUTE))
                                    .setTitleText(activity.getString(R.string.scheduled_pick_time))
                                    .build();
                    timePicker.addOnPositiveButtonClickListener(
                            v -> {
                                final Calendar when = Calendar.getInstance();
                                when.set(
                                        day.get(Calendar.YEAR),
                                        day.get(Calendar.MONTH),
                                        day.get(Calendar.DAY_OF_MONTH),
                                        timePicker.getHour(),
                                        timePicker.getMinute(),
                                        0);
                                when.set(Calendar.MILLISECOND, 0);
                                acceptTime(activity, when.getTimeInMillis() / 1000L, onTimePicked);
                            });
                    timePicker.show(activity.getSupportFragmentManager(), "scheduled_time");
                });
        datePicker.show(activity.getSupportFragmentManager(), "scheduled_date");
    }
}