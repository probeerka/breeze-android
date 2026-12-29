package eu.siacs.conversations.ui;

import android.content.DialogInterface;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.util.Log;
import android.util.Xml;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;
import androidx.core.widget.ImageViewCompat;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.common.base.Strings;
import com.google.common.util.concurrent.FutureCallback;
import com.google.common.util.concurrent.Futures;
import eu.siacs.conversations.Config;
import eu.siacs.conversations.R;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.http.AesGcmURL;
import eu.siacs.conversations.ui.adapter.MessageAdapter;
import eu.siacs.conversations.ui.util.DateSeparator;
import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.manager.ScheduledMessageManager;
import eu.siacs.conversations.xmpp.manager.ScheduledMessageManager.ScheduledEntry;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;
import java.io.IOException;
import java.io.StringReader;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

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

    // Thumbnail pipeline for image entries: plain http(s) OOB URLs are decoded on a
    // worker thread and kept in a memory cache; aesgcm:// (OMEMO) attachments cannot be
    // previewed without downloading and decrypting the whole file, so they get a
    // placeholder card instead
    private static final int THUMBNAIL_MAX_BYTES = 20 * 1024 * 1024;
    private static final List<String> IMAGE_EXTENSIONS =
            Arrays.asList(".jpg", ".jpeg", ".png", ".webp", ".gif");
    private final LruCache<String, Bitmap> thumbnailCache =
            new LruCache<String, Bitmap>((int) (Runtime.getRuntime().maxMemory() / 8)) {
                @Override
                protected int sizeOf(final String key, final Bitmap bitmap) {
                    return bitmap.getByteCount();
                }
            };
    private final ExecutorService thumbnailExecutor = Executors.newCachedThreadPool();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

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
        // read-only screen: taps and long presses open the action menu instead of
        // starting multi selection; wired per row in getView below
        this.messageAdapter =
                new MessageAdapter(this, messages) {
                    @Override
                    public void startSelection(final Message message) {
                        final ScheduledEntry entry =
                                message == null ? null : entriesByUuid.get(message.getUuid());
                        if (entry != null) {
                            showEntryActionsDialog(entry);
                        }
                    }

                    @NonNull
                    @Override
                    public View getView(
                            final int position,
                            final View convertView,
                            final @NonNull ViewGroup parent) {
                        final View view = super.getView(position, convertView, parent);
                        final Message message = getItem(position);
                        final ScheduledEntry entry =
                                message == null ? null : entriesByUuid.get(message.getUuid());
                        if (entry != null) {
                            // Show the scheduled delivery date+time explicitly on every row,
                            // independent of the day separators
                            final TextView timeView = view.findViewById(R.id.message_time);
                            if (timeView != null) {
                                if (entry.isWhenOnline()) {
                                    timeView.setText(
                                            getString(R.string.scheduled_when_online_badge));
                                } else {
                                    timeView.setText(
                                            "🕒 " + formatDeliverAt(entry.deliverAtUnixSec));
                                }
                            }
                            // Replace the adapters own listeners so a tap or long press
                            // anywhere on the row (bubble, body, margins) opens the actions
                            final View.OnClickListener clickListener =
                                    v -> showEntryActionsDialog(entry);
                            final View.OnLongClickListener longClickListener =
                                    v -> {
                                        showEntryActionsDialog(entry);
                                        return true;
                                    };
                            view.setOnClickListener(clickListener);
                            view.setOnLongClickListener(longClickListener);
                            for (final int id :
                                    new int[] {
                                        R.id.message_box, R.id.message_body, R.id.message_image
                                    }) {
                                final View inner = view.findViewById(id);
                                if (inner != null) {
                                    inner.setOnClickListener(clickListener);
                                    inner.setOnLongClickListener(longClickListener);
                                }
                            }
                            // Image entries: the adapter renders a download button because
                            // the virtual message has no local file; swap it for an inline
                            // thumbnail loaded straight from the OOB URL
                            if (message.getType() == Message.TYPE_IMAGE
                                    && !Strings.isNullOrEmpty(entry.oobUrl)) {
                                final View downloadButton =
                                        view.findViewById(R.id.download_button);
                                if (downloadButton != null) {
                                    downloadButton.setVisibility(View.GONE);
                                }
                                final ImageView image = view.findViewById(R.id.message_image);
                                if (image != null) {
                                    image.setVisibility(View.VISIBLE);
                                    bindScheduledThumbnail(image, entry.oobUrl);
                                }
                            }
                        }
                        return view;
                    }
                };
        this.scheduledMessagesList.setAdapter(messageAdapter);
    }

    @Override
    protected void refreshUiReal() {}

    @Override
    protected void onDestroy() {
        thumbnailExecutor.shutdownNow();
        thumbnailCache.evictAll();
        super.onDestroy();
    }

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
        // "When online" tasks first, then time-based ones by nearest delivery;
        // the list renders top-down
        Collections.sort(
                entries,
                (a, b) -> {
                    final boolean aOnline = a.isWhenOnline();
                    final boolean bOnline = b.isWhenOnline();
                    if (aOnline != bOnline) {
                        return aOnline ? -1 : 1;
                    }
                    return Long.compare(a.deliverAtUnixSec, b.deliverAtUnixSec);
                });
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
        }
    }

    /**
     * Builds an in-memory representation of a scheduled entry for rendering. The message is never
     * written to the database: it only exists as long as this screen shows the queue. It is
     * rendered as plain unencrypted text so that the body TextView is always shown.
     */
    private Message toVirtualMessage(final ScheduledEntry entry) {
        final String text = resolveText(entry);
        if (Strings.isNullOrEmpty(text)) {
            return null;
        }
        final Message message =
                new Message(conversation, text, Message.ENCRYPTION_NONE, Message.STATUS_WAITING);
        message.setEncryption(Message.ENCRYPTION_NONE);
        message.setBody(text);
        // Online-triggered entries have no real delivery time (server stores 0); use now so the
        // row groups under today's date separator instead of the epoch
        message.setTime(
                entry.isWhenOnline()
                        ? System.currentTimeMillis()
                        : entry.deliverAtUnixSec * 1000L);
        message.setThread(conversation.getThread());
        // Only attach attachment params when there actually is an OOB URL: otherwise the
        // adapter would treat the message as a file and hide the text body
        if (!Strings.isNullOrEmpty(entry.oobUrl)) {
            final Message.FileParams fileParams = new Message.FileParams();
            fileParams.url = entry.oobUrl;
            if (isImageUrl(entry.oobUrl)) {
                // Mark image entries as TYPE_IMAGE so the adapter skips the
                // "check size" download button; the preview itself is rendered
                // in getView() via bindScheduledThumbnail()
                message.setType(Message.TYPE_IMAGE);
                fileParams.size = 1L;
            }
            message.setFileParams(fileParams);
            message.setOob(true);
            // Surface the caption (from <desc> or a "caption\nurl" body) so the base adapter
            // renders it below the thumbnail / file card instead of the raw URL.
            final String caption = extractCaption(entry);
            if (caption != null) {
                message.setMediaCaption(caption);
            }
        }
        return message;
    }

    /** True when the OOB URL points at a plain image file (query and fragment ignored). */
    private static boolean isImageUrl(final String url) {
        if (Strings.isNullOrEmpty(url)) {
            return false;
        }
        String path = url;
        final int fragment = path.indexOf('#');
        if (fragment >= 0) {
            path = path.substring(0, fragment);
        }
        final int query = path.indexOf('?');
        if (query >= 0) {
            path = path.substring(0, query);
        }
        final String lower = path.toLowerCase(Locale.US);
        for (final String extension : IMAGE_EXTENSIONS) {
            if (lower.endsWith(extension)) {
                return true;
            }
        }
        return false;
    }

    /** Text of a scheduled entry: body, then the embedded message XML, then preview, then OOB URL. */
    private String resolveText(final ScheduledEntry entry) {
        String text = entry.body;
        if (text == null) {
            text = extractBodyFromMessageXml(entry.messageXml);
        }
        if (Strings.isNullOrEmpty(text)) {
            text = entry.preview;
        }
        if (Strings.isNullOrEmpty(text) && !Strings.isNullOrEmpty(entry.oobUrl)) {
            text = entry.oobUrl;
        }
        return text;
    }

    /** Extracts the {@code <body>} text out of a serialized {@code <message/>} stanza. */
    private static String extractBodyFromMessageXml(final String messageXml) {
        if (Strings.isNullOrEmpty(messageXml)) {
            return null;
        }
        try {
            final XmlPullParser parser = Xml.newPullParser();
            parser.setInput(new StringReader(messageXml));
            int eventType = parser.getEventType();
            while (eventType != XmlPullParser.END_DOCUMENT) {
                if (eventType == XmlPullParser.START_TAG && "body".equals(parser.getName())) {
                    return parser.nextText();
                }
                eventType = parser.next();
            }
        } catch (final XmlPullParserException | IOException e) {
            Log.w(Config.LOGTAG, "could not extract body from scheduled message xml", e);
        }
        return null;
    }

    /**
     * Extracts the media caption of a scheduled entry: the {@code <desc>} of the embedded OOB
     * element, or the user text of a {@code "caption\nurl"} body suffix. Returns {@code null}
     * when the entry carries no caption.
     */
    @Nullable
    private String extractCaption(final ScheduledEntry entry) {
        final String desc = extractDescFromMessageXml(entry.messageXml);
        if (!Strings.isNullOrEmpty(desc)) {
            return desc;
        }
        final String body = entry.body;
        final String url = entry.oobUrl;
        if (!Strings.isNullOrEmpty(body)
                && !Strings.isNullOrEmpty(url)
                && body.endsWith("\n" + url)) {
            final String prefix = body.substring(0, body.length() - url.length() - 1);
            if (!prefix.isEmpty()) {
                return prefix;
            }
        }
        return null;
    }

    /** Extracts the {@code <desc>} (OOB caption) out of a serialized {@code <message/>} stanza. */
    @Nullable
    private static String extractDescFromMessageXml(final String messageXml) {
        if (Strings.isNullOrEmpty(messageXml)) {
            return null;
        }
        try {
            final XmlPullParser parser = Xml.newPullParser();
            parser.setInput(new StringReader(messageXml));
            int eventType = parser.getEventType();
            while (eventType != XmlPullParser.END_DOCUMENT) {
                if (eventType == XmlPullParser.START_TAG && "desc".equals(parser.getName())) {
                    return parser.nextText();
                }
                eventType = parser.next();
            }
        } catch (final XmlPullParserException | IOException e) {
            Log.w(Config.LOGTAG, "could not extract desc from scheduled message xml", e);
        }
        return null;
    }

    /** Formats a unix timestamp in the local time zone and locale. */
    private static String formatDeliverAt(final long deliverAtUnixSec) {
        return DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, Locale.getDefault())
                .format(new Date(deliverAtUnixSec * 1000L));
    }

    /**
     * Renders the thumbnail of a scheduled media entry into {@code imageView}. Plain http(s)
     * URLs are decoded on a worker thread and kept in {@link #thumbnailCache}; aesgcm://
     * (OMEMO) attachments would require downloading and decrypting the whole file, so they
     * get a placeholder card instead.
     */
    private void bindScheduledThumbnail(final ImageView imageView, final String url) {
        // Tag guards against recycled rows: the async result is only applied while the
        // view still shows the same entry
        imageView.setTag(R.id.message_image, url);
        if (url.toLowerCase(Locale.US).startsWith(AesGcmURL.PROTOCOL_NAME + "://")) {
            showEncryptedImagePlaceholder(imageView);
            return;
        }
        final Bitmap cached = thumbnailCache.get(url);
        if (cached != null) {
            applyScheduledThumbnail(imageView, cached);
            return;
        }
        showEncryptedImagePlaceholder(imageView);
        thumbnailExecutor.execute(
                () -> {
                    Bitmap bitmap = null;
                    try {
                        bitmap = downloadThumbnail(url);
                    } catch (final IOException e) {
                        Log.d(Config.LOGTAG, "unable to load scheduled message thumbnail", e);
                    }
                    final Bitmap result = bitmap;
                    if (result != null) {
                        thumbnailCache.put(url, result);
                    }
                    mainHandler.post(
                            () -> {
                                if (result != null
                                        && url.equals(imageView.getTag(R.id.message_image))) {
                                    applyScheduledThumbnail(imageView, result);
                                }
                            });
                });
    }

    /** Neutral card shown while loading and for OMEMO-encrypted attachments. */
    private void showEncryptedImagePlaceholder(final ImageView imageView) {
        imageView.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        ImageViewCompat.setImageTintList(
                imageView,
                ColorStateList.valueOf(
                        MaterialColors.getColor(
                                imageView, com.google.android.material.R.attr.colorOnSurface)));
        imageView.setImageResource(R.drawable.ic_image_48dp);
    }

    /** Shows a decoded thumbnail and sizes the view to it, capped at the preview width. */
    private void applyScheduledThumbnail(final ImageView imageView, final Bitmap bitmap) {
        imageView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        imageView.setImageBitmap(bitmap);
        final int target = (int) getResources().getDimension(R.dimen.image_preview_width);
        final int width = bitmap.getWidth();
        final int height = bitmap.getHeight();
        final int scaledWidth;
        final int scaledHeight;
        if (width >= height) {
            scaledWidth = Math.min(width, target);
            scaledHeight = (int) ((double) height * scaledWidth / width);
        } else {
            scaledHeight = Math.min(height, target);
            scaledWidth = (int) ((double) width * scaledHeight / height);
        }
        imageView.setLayoutParams(new LinearLayout.LayoutParams(scaledWidth, scaledHeight));
    }

    /** Downloads a remote image and decodes it, sampling down to the preview size. */
    private Bitmap downloadThumbnail(final String url) throws IOException {
        final HttpUrl httpUrl = HttpUrl.parse(url);
        if (httpUrl == null) {
            return null;
        }
        final OkHttpClient client =
                xmppConnectionService.getHttpConnectionManager()
                        .buildHttpClient(httpUrl, account, 10, false);
        final Request request = new Request.Builder().url(httpUrl).get().build();
        try (final Response response = client.newCall(request).execute()) {
            final ResponseBody body = response.body();
            if (!response.isSuccessful()
                    || body == null
                    || body.contentLength() > THUMBNAIL_MAX_BYTES) {
                return null;
            }
            final byte[] bytes = body.bytes();
            final BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return null;
            }
            final BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize =
                    calcInSampleSize(
                            bounds.outWidth,
                            bounds.outHeight,
                            (int) getResources().getDimension(R.dimen.image_preview_width));
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        }
    }

    /** Mirrors FileBackend.calcSampleSize: largest power-of-two sample that stays above target. */
    private static int calcInSampleSize(final int width, final int height, final int target) {
        int inSampleSize = 1;
        if (width > target || height > target) {
            int halfWidth = width / 2;
            int halfHeight = height / 2;
            while ((halfHeight / inSampleSize) > target && (halfWidth / inSampleSize) > target) {
                inSampleSize *= 2;
            }
        }
        return inSampleSize;
    }

    /** Wire message for cancel + re-schedule operations; keeps the original encryption. */
    private Message buildReplacementMessage(
            final ScheduledEntry entry, final String text, @Nullable final String captionOverride) {
        if (Strings.isNullOrEmpty(text)) {
            return null;
        }
        final int encryption = manager.cachedEncryption(entry.id);
        final Message message =
                new Message(
                        conversation,
                        text,
                        encryption >= 0 ? encryption : conversation.getNextEncryption());
        message.setThread(conversation.getThread());
        if (!Strings.isNullOrEmpty(entry.oobUrl)) {
            // Media entry: let MessageGenerator rebuild <body>=caption\nurl + <x oob> (with
            // <desc>) from the file params; passing the URL as plain body text would duplicate it
            message.setType(Message.TYPE_FILE);
            final String caption =
                    captionOverride != null ? captionOverride : extractCaption(entry);
            if (!Strings.isNullOrEmpty(caption)) {
                message.setMediaCaption(caption);
            }
            if (text.equals(entry.oobUrl) || Strings.isNullOrEmpty(text)) {
                message.setBody("");
            }
            final Message.FileParams fileParams = new Message.FileParams();
            fileParams.url = entry.oobUrl;
            message.setFileParams(fileParams);
            message.setOob(true);
        }
        return message;
    }

    private void showEntryActionsDialog(final ScheduledEntry entry) {
        new MaterialAlertDialogBuilder(this)
                .setItems(
                        new CharSequence[] {
                            getString(R.string.scheduled_edit_text),
                            getString(R.string.scheduled_reschedule),
                            getString(R.string.scheduled_send_now),
                            getString(R.string.scheduled_cancel)
                        },
                        (dialog, which) -> {
                            switch (which) {
                                case 0 -> editText(entry);
                                case 1 -> reschedule(entry);
                                case 2 -> sendNow(entry);
                                case 3 -> cancelSending(entry);
                            }
                        })
                .show();
    }

    /** Asks for a new text and replaces the scheduled message with it (cancel + re-schedule). */
    private void editText(final ScheduledEntry entry) {
        final boolean isMedia = !Strings.isNullOrEmpty(entry.oobUrl);
        final EditText input = new EditText(this);
        // For media entries edit the caption itself rather than the raw body / download URL
        final String initial = isMedia ? extractCaption(entry) : resolveText(entry);
        input.setText(Strings.nullToEmpty(initial));
        input.setSelection(input.getText().length());
        final AlertDialog dialog =
                new MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.scheduled_edit_title)
                        .setView(input)
                        .setNegativeButton(R.string.cancel, null)
                        .setPositiveButton(R.string.save, null)
                        .create();
        dialog.setOnShowListener(
                d ->
                        dialog.getButton(DialogInterface.BUTTON_POSITIVE)
                                .setOnClickListener(
                                        v -> {
                                            final String text = input.getText().toString().trim();
                                            if (text.isEmpty()) {
                                                Toast.makeText(
                                                                this,
                                                                R.string.scheduled_empty_text,
                                                                Toast.LENGTH_SHORT)
                                                        .show();
                                                return;
                                            }
                                            dialog.dismiss();
                                            // For media the edited text becomes the new caption;
                                            // plain text messages keep a null override.
                                            final String captionOverride = isMedia ? text : null;
                                            replaceScheduledMessage(
                                                    entry,
                                                    buildReplacementMessage(entry, text, captionOverride),
                                                    entry.deliverAtUnixSec,
                                                    entry.trigger);
                                        }));
        dialog.show();
    }

    private void reschedule(final ScheduledEntry entry) {
        // Allow converting between timed delivery and "when online" for single conversations
        final Runnable onWhenOnline =
                conversation != null && conversation.getMode() == Conversation.MODE_SINGLE
                        ? () -> rescheduleWhenOnline(entry)
                        : null;
        ScheduledMessagesDialog.pickDeliveryTime(
                this,
                entry.deliverAtUnixSec,
                onWhenOnline,
                deliverAtUnixSec -> {
                    final Message replacement =
                            buildReplacementMessage(entry, resolveText(entry), null);
                    if (replacement == null) {
                        Toast.makeText(this, R.string.scheduled_empty_text, Toast.LENGTH_SHORT)
                                .show();
                        return;
                    }
                    replaceScheduledMessage(entry, replacement, deliverAtUnixSec, null);
                });
    }

    /** Converts a scheduled entry to recipient-presence-triggered delivery. */
    private void rescheduleWhenOnline(final ScheduledEntry entry) {
        final Message replacement =
                buildReplacementMessage(entry, resolveText(entry), null);
        if (replacement == null) {
            Toast.makeText(this, R.string.scheduled_empty_text, Toast.LENGTH_SHORT).show();
            return;
        }
        replaceScheduledMessage(
                entry,
                replacement,
                System.currentTimeMillis() / 1000,
                ScheduledMessageManager.TRIGGER_ONLINE);
    }

    /** Cancel + re-schedule, because the protocol offers no update operation. */
    private void replaceScheduledMessage(
            final ScheduledEntry entry,
            final Message replacement,
            final long deliverAtUnixSec,
            @Nullable final String trigger) {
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
                        final var scheduleFuture =
                                manager.scheduleMessage(replacement, deliverAtUnixSec, trigger);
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
        final int encryption = manager.cachedEncryption(entry.id);
        final String text = Strings.nullToEmpty(resolveText(entry));
        final Message message =
                new Message(
                        conversation,
                        text,
                        encryption >= 0 ? encryption : conversation.getNextEncryption());
        message.setThread(conversation.getThread());
        if (!Strings.isNullOrEmpty(entry.oobUrl)) {
            // Media entry: rebuild <body>=caption\nurl + <x oob> (with <desc>) via MessageGenerator
            // instead of sending the bare URL as plain text; clearing the duplicated body lets the
            // generator own it
            message.setType(Message.TYPE_FILE);
            final String caption = extractCaption(entry);
            if (!Strings.isNullOrEmpty(caption)) {
                message.setMediaCaption(caption);
            }
            if (text.equals(entry.oobUrl) || Strings.isNullOrEmpty(text)) {
                message.setBody("");
            }
            final Message.FileParams fileParams = new Message.FileParams();
            fileParams.url = entry.oobUrl;
            message.setFileParams(fileParams);
            message.setOob(true);
        }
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
