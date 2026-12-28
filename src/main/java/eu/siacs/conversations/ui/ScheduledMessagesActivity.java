package eu.siacs.conversations.ui;

import android.os.Bundle;
import android.view.View;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import androidx.core.content.ContextCompat;
import com.google.android.material.datepicker.MaterialDatePicker;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.timepicker.MaterialTimePicker;
import com.google.common.base.Strings;
import com.google.common.util.concurrent.FutureCallback;
import com.google.common.util.concurrent.Futures;
import eu.siacs.conversations.R;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.ui.adapter.MessageAdapter;
import eu.siacs.conversations.ui.util.DateSeparator;
import eu.siacs.conversations.ui.util.ListViewUtils;
import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.manager.ScheduledMessageManager;
import eu.siacs.conversations.xmpp.manager.ScheduledMessageManager.ScheduledEntry;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

/**
 * Standalone screen listing the messages this account has scheduled on the server for a single
 * conversation (the server drops an entry as soon as its timer fires). Messages can be rescheduled,
 * sent immediately or cancelled from here. Rescheduling is implemented as cancel + re-schedule
 * because the protocol has no update operation; the full plaintext needed for that is cached
 * locally at scheduling time (server previews are truncated).
 *
 * <p>The list is rendered with the regular {@link MessageAdapter} using transient in-memory
 * {@link Message} objects that are never written to the database, so scheduled messages stay out
 * of the normal conversation history until they are actually delivered.
 */
public class ScheduledMessagesActivity extends XmppActivity {

    public static final String EXTRA_CONVERSATION = "conversation";

    private ListView scheduledMessagesList;
    private ProgressBar progress;
    private TextView emptyView;
    private MessageAdapter messageAdapter;

    private final List<Message> messages = new ArrayList<>();
    private final Map<String, ScheduledEntry> entriesByUuid = new HashMap<>();

    private Conversation conversation;
    private Account account;
    private ScheduledMessageManager manager;

    @Override
    protected void onCreate(final Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_scheduled_messages);
        Activities.setStatusAndNavigationBarColors(this, findViewById(android.R.id.content));
        setSupportActionBar(findViewById(R.id.toolbar));
        configureActionBar(getSupportActionBar());
        this.scheduledMessagesList = findViewById(R.id.scheduled_messages_list);
        this.progress = findViewById(R.id.progress);
        this.emptyView = findViewById(R.id.empty_view);
        // read-only screen: a long press opens the action menu instead of starting multi selection
        this.messageAdapter =
                new MessageAdapter(this, messages) {
                    @Override
                    public void startSelection(final Message message) {
                        showActions(message);
                    }
                };
        this.scheduledMessagesList.setAdapter(messageAdapter);
        this.scheduledMessagesList.setOnItemClickListener(
                (parent, view, position, id) -> showActions(messages.get(position)));
    }

    @Override
    protected void refreshUiReal() {}

    @Override
    protected void onBackendConnected() {
        if (xmppConnectionService == null) {
            return;
        }
        final var intent = getIntent();
        this.conversation =
                resolveConversation(intent == null ? null : intent.getStringExtra(EXTRA_CONVERSATION));
        if (conversation == null) {
            Toast.makeText(this, R.string.scheduled_conversation_not_found, Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        this.account = conversation.getAccount();
        final var accountExtra = intent == null ? null : intent.getStringExtra(EXTRA_ACCOUNT);
        if (accountExtra != null) {
            try {
                final Account extraAccount =
                        xmppConnectionService.findAccountByJid(Jid.of(accountExtra));
                if (extraAccount != null) {
                    this.account = extraAccount;
                }
            } catch (final IllegalArgumentException e) {
                // not a valid JID; fall back to the conversation's account
            }
        }
        final var connection = account.getXmppConnection();
        if (connection == null) {
            Toast.makeText(this, R.string.scheduled_offline, Toast.LENGTH_SHORT).show();
            showEmptyState();
            return;
        }
        this.manager = connection.getManager(ScheduledMessageManager.class);
        setTitle(getString(R.string.scheduled_messages_title));
        if (getSupportActionBar() != null) {
            getSupportActionBar().setSubtitle(conversation.getName());
        }
        refreshList();
    }

    private Conversation resolveConversation(final String extra) {
        if (extra == null) {
            return null;
        }
        final Conversation byUuid = xmppConnectionService.findConversationByUuidReliable(extra);
        if (byUuid != null) {
            return byUuid;
        }
        try {
            final Jid jid = Jid.of(extra);
            for (final Conversation candidate : xmppConnectionService.getConversations()) {
                if (candidate.getAddress() != null
                        && candidate.getAddress().asBareJid().equals(jid.asBareJid())) {
                    return candidate;
                }
            }
        } catch (final IllegalArgumentException e) {
            // extra is neither a known conversation uuid nor a valid JID
        }
        return null;
    }

    private void refreshList() {
        if (manager == null || account == null || !account.isOnlineAndConnected()) {
            // IQs are silently dropped on unbound streams, so don't even try
            Toast.makeText(this, R.string.scheduled_offline, Toast.LENGTH_SHORT).show();
            showEmptyState();
            return;
        }
        progress.setVisibility(View.VISIBLE);
        emptyView.setVisibility(View.GONE);
        final Jid filter =
                conversation.getAddress() == null ? null : conversation.getAddress().asBareJid();
        final var future = manager.queryScheduledMessages(account, filter);
        Futures.addCallback(
                future,
                new FutureCallback<List<ScheduledEntry>>() {
                    @Override
                    public void onSuccess(final List<ScheduledEntry> entries) {
                        populate(entries);
                    }

                    @Override
                    public void onFailure(final Throwable throwable) {
                        ScheduledMessagesDialog.toastError(
                                ScheduledMessagesActivity.this,
                                throwable,
                                R.string.scheduled_load_failed);
                        showEmptyState();
                    }
                },
                ContextCompat.getMainExecutor(this));
    }

    private void populate(final List<ScheduledEntry> entries) {
        progress.setVisibility(View.GONE);
        synchronized (messages) {
            messages.clear();
            entriesByUuid.clear();
            for (final ScheduledEntry entry : entries) {
                final Message message = toVirtualMessage(entry);
                if (message == null) {
                    continue;
                }
                messages.add(message);
                entriesByUuid.put(message.getUuid(), entry);
            }
            DateSeparator.addAll(messages);
        }
        messageAdapter.notifyDataSetChanged();
        if (messages.isEmpty()) {
            showEmptyState();
        } else {
            emptyView.setVisibility(View.GONE);
            ListViewUtils.scrollToBottom(scheduledMessagesList);
        }
    }

    /**
     * Builds an in-memory representation of a scheduled entry for rendering. The message is never
     * written to the database: it only exists as long as this screen shows the queue.
     */
    private Message toVirtualMessage(final ScheduledEntry entry) {
        String body = entry.body;
        if (Strings.isNullOrEmpty(body)) {
            body = entry.preview;
        }
        if (Strings.isNullOrEmpty(body) && !Strings.isNullOrEmpty(entry.oobUrl)) {
            body = entry.oobUrl;
        }
        if (Strings.isNullOrEmpty(body)) {
            return null;
        }
        final int encryption = manager.cachedEncryption(entry.id);
        final Message message =
                new Message(
                        conversation,
                        body,
                        encryption >= 0 ? encryption : conversation.getNextEncryption(),
                        Message.STATUS_WAITING);
        message.setTime(entry.deliverAtUnixSec * 1000L);
        message.setThread(conversation.getThread());
        if (!Strings.isNullOrEmpty(entry.oobUrl)) {
            final Message.FileParams fileParams = new Message.FileParams();
            fileParams.url = entry.oobUrl;
            message.setFileParams(fileParams);
            message.setOob(true);
        }
        return message;
    }

    private void showActions(final Message message) {
        final ScheduledEntry entry = entriesByUuid.get(message.getUuid());
        if (entry == null) {
            return;
        }
        new MaterialAlertDialogBuilder(this)
                .setItems(
                        new CharSequence[] {
                            getString(R.string.scheduled_reschedule),
                            getString(R.string.scheduled_send_now),
                            getString(R.string.scheduled_cancel)
                        },
                        (dialog, which) -> {
                            switch (which) {
                                case 0 -> reschedule(entry);
                                case 1 -> sendNow(entry);
                                case 2 -> cancelSending(entry);
                            }
                        })
                .show();
    }

    private void reschedule(final ScheduledEntry entry) {
        final Calendar current = Calendar.getInstance();
        current.setTimeInMillis(entry.deliverAtUnixSec * 1000L);
        final MaterialDatePicker<Long> datePicker =
                MaterialDatePicker.Builder.datePicker()
                        .setTitleText(getString(R.string.scheduled_pick_date))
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
                                    .setTitleText(getString(R.string.scheduled_pick_time))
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
                                final long deliverAtUnixSec = when.getTimeInMillis() / 1000;
                                final long nowSec = System.currentTimeMillis() / 1000;
                                if (deliverAtUnixSec <= nowSec) {
                                    Toast.makeText(this, R.string.scheduled_must_be_future, Toast.LENGTH_SHORT)
                                            .show();
                                    return;
                                }
                                if (deliverAtUnixSec > nowSec + 365L * 24 * 3600) {
                                    Toast.makeText(this, R.string.scheduled_too_far_future, Toast.LENGTH_SHORT)
                                            .show();
                                    return;
                                }
                                performReschedule(entry, deliverAtUnixSec);
                            });
                    timePicker.show(getSupportFragmentManager(), "scheduled_time");
                });
        datePicker.show(getSupportFragmentManager(), "scheduled_date");
    }

    /** Cancel + re-schedule, because the protocol offers no update operation. */
    private void performReschedule(final ScheduledEntry entry, final long deliverAtUnixSec) {
        final Message message = toVirtualMessage(entry);
        if (message == null) {
            Toast.makeText(this, R.string.scheduled_empty_text, Toast.LENGTH_SHORT).show();
            return;
        }
        final var deleteFuture = manager.deleteScheduledMessage(entry.id);
        Futures.addCallback(
                deleteFuture,
                new FutureCallback<Boolean>() {
                    @Override
                    public void onSuccess(final Boolean deleted) {
                        if (!deleted) {
                            Toast.makeText(
                                            ScheduledMessagesActivity.this,
                                            R.string.scheduled_already_delivered,
                                            Toast.LENGTH_LONG)
                                    .show();
                            refreshList();
                            return;
                        }
                        final var scheduleFuture = manager.scheduleMessage(message, deliverAtUnixSec);
                        Futures.addCallback(
                                scheduleFuture,
                                new FutureCallback<String>() {
                                    @Override
                                    public void onSuccess(final String serverId) {
                                        Toast.makeText(
                                                        ScheduledMessagesActivity.this,
                                                        R.string.scheduled_success,
                                                        Toast.LENGTH_SHORT)
                                                .show();
                                        refreshList();
                                    }

                                    @Override
                                    public void onFailure(final Throwable throwable) {
                                        Toast.makeText(
                                                        ScheduledMessagesActivity.this,
                                                        R.string.scheduled_reschedule_failed,
                                                        Toast.LENGTH_LONG)
                                                .show();
                                        refreshList();
                                    }
                                },
                                ContextCompat.getMainExecutor(ScheduledMessagesActivity.this));
                    }

                    @Override
                    public void onFailure(final Throwable throwable) {
                        ScheduledMessagesDialog.toastError(
                                ScheduledMessagesActivity.this,
                                throwable,
                                R.string.scheduled_cancel_failed);
                        refreshList();
                    }
                },
                ContextCompat.getMainExecutor(this));
    }

    private void sendNow(final ScheduledEntry entry) {
        final var future = manager.cancelScheduledMessage(entry.id);
        Futures.addCallback(
                future,
                new FutureCallback<Void>() {
                    @Override
                    public void onSuccess(final Void unused) {
                        removeEntry(entry);
                        final Message message = buildSendableMessage(entry);
                        new Thread(() -> xmppConnectionService.sendMessage(message)).start();
                    }

                    @Override
                    public void onFailure(final Throwable throwable) {
                        ScheduledMessagesDialog.toastError(
                                ScheduledMessagesActivity.this,
                                throwable,
                                R.string.scheduled_cancel_failed);
                    }
                },
                ContextCompat.getMainExecutor(this));
    }

    /** Fresh message for immediate delivery; unlike the virtual display messages it is persisted by sendMessage. */
    private Message buildSendableMessage(final ScheduledEntry entry) {
        String body = entry.body;
        if (Strings.isNullOrEmpty(body)) {
            body = entry.preview;
        }
        if (Strings.isNullOrEmpty(body) && !Strings.isNullOrEmpty(entry.oobUrl)) {
            body = entry.oobUrl;
        }
        final int encryption = manager.cachedEncryption(entry.id);
        final Message message =
                new Message(
                        conversation,
                        Strings.nullToEmpty(body),
                        encryption >= 0 ? encryption : conversation.getNextEncryption());
        message.setThread(conversation.getThread());
        return message;
    }

    private void cancelSending(final ScheduledEntry entry) {
        final var future = manager.cancelScheduledMessage(entry.id);
        Futures.addCallback(
                future,
                new FutureCallback<Void>() {
                    @Override
                    public void onSuccess(final Void unused) {
                        removeEntry(entry);
                    }

                    @Override
                    public void onFailure(final Throwable throwable) {
                        ScheduledMessagesDialog.toastError(
                                ScheduledMessagesActivity.this,
                                throwable,
                                R.string.scheduled_cancel_failed);
                    }
                },
                ContextCompat.getMainExecutor(this));
    }

    private void removeEntry(final ScheduledEntry entry) {
        boolean removed = false;
        synchronized (messages) {
            for (int i = messages.size() - 1; i >= 0; i--) {
                final Message message = messages.get(i);
                if (entriesByUuid.get(message.getUuid()) == entry) {
                    messages.remove(i);
                    entriesByUuid.remove(message.getUuid());
                    removed = true;
                }
            }
        }
        if (removed) {
            messageAdapter.notifyDataSetChanged();
            if (messages.isEmpty()) {
                showEmptyState();
            }
        }
    }

    private void showEmptyState() {
        progress.setVisibility(View.GONE);
        emptyView.setVisibility(View.VISIBLE);
    }
}
