package eu.siacs.conversations.xmpp.manager;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;
import androidx.annotation.Nullable;
import com.google.common.base.Strings;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import eu.siacs.conversations.Config;
import eu.siacs.conversations.crypto.PgpEngine;
import eu.siacs.conversations.crypto.axolotl.XmppAxolotlMessage;
import eu.siacs.conversations.entities.Account;
import eu.siacs.conversations.entities.Conversation;
import eu.siacs.conversations.entities.Message;
import eu.siacs.conversations.services.XmppConnectionService;
import eu.siacs.conversations.xml.Namespace;
import eu.siacs.conversations.xmpp.Jid;
import eu.siacs.conversations.xmpp.XmppConnection;
import im.conversations.android.xmpp.IqErrorException;
import im.conversations.android.xmpp.model.error.Condition;
import im.conversations.android.xmpp.model.scheduled.CancelScheduled;
import im.conversations.android.xmpp.model.scheduled.Schedule;
import im.conversations.android.xmpp.model.scheduled.ScheduledItem;
import im.conversations.android.xmpp.model.scheduled.ScheduledQuery;
import im.conversations.android.xmpp.model.stanza.Iq;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Client-side counterpart of the server module advertising {@code urn:custom:scheduled:1}.
 *
 * <p>Schedules messages for server-side delivery by embedding a fully generated (and possibly
 * encrypted) {@code <message/>} stanza into a {@code <schedule/>} IQ addressed to the account's
 * bare JID. The message is never written to the socket directly and is not added to the local
 * history at scheduling time: the server delivers it later through the sender's outgoing
 * pipeline, so the copy appears in the sender's history via MAM/Carbons only after actual
 * delivery. The full plaintext plus encryption setting are cached locally, so the list dialog
 * can offer editing and show more than "[Encrypted OMEMO]".
 */
public class ScheduledMessageManager extends AbstractManager {

    public static final String FEATURE = Namespace.SCHEDULED;

    /** Delivery trigger value understood by the server: deliver on recipient's next presence. */
    public static final String TRIGGER_ONLINE = "online";

    /** Mirror of the server-side MAX_HORIZON limit. */
    private static final long MAX_HORIZON_SECONDS = 365L * 24 * 3600;

    /** How often to regenerate the message uuid and retry after a conflict error. */
    private static final int MAX_CONFLICT_RETRIES = 3;

    private static final String ENCRYPTED_PREVIEW_PREFIX = "[Encrypted";

    private static final String PREVIEW_KEY_PREFIX = "preview_";

    private static final String ENCRYPTION_KEY_PREFIX = "enc_";

    private static final String SERVER_VERSION_KEY = "server_module_version";

    private final ExecutorService executor =
            Executors.newSingleThreadExecutor(
                    runnable -> new Thread(runnable, "ScheduledMessageManager"));

    public ScheduledMessageManager(
            final XmppConnectionService context, final XmppConnection connection) {
        super(context, connection);
    }

    public boolean hasFeature() {
        final var discoManager = getManager(DiscoManager.class);
        // The server module may advertise the feature for the account (via its
        // account-disco-info hook) or for the whole vhost; check both caches
        if (discoManager.hasAccountFeature(FEATURE)) {
            return true;
        }
        return discoManager.hasServerFeature(FEATURE);
    }

    public enum ErrorType {
        LIMIT_REACHED,
        NOT_SUPPORTED,
        FORBIDDEN,
        BAD_REQUEST,
        MESSAGE_TOO_LARGE,
        ENCRYPTION_FAILED,
        UNKNOWN
    }

    public static class ScheduledException extends Exception {

        public final ErrorType errorType;

        public ScheduledException(final ErrorType errorType, final String message) {
            super(message);
            this.errorType = errorType;
        }
    }

    public static class ScheduledEntry {
        public final String id;
        public final Jid to;
        public final long deliverAtUnixSec;
        public final String preview;

        /** Full body text parsed from the embedded {@code <message/>}, or null. */
        @Nullable
        public final String body;

        /** Attachment URL from {@code <x xmlns="jabber:x:oob"><url/></x>}, or null. */
        @Nullable
        public final String oobUrl;

        /** Serialized embedded {@code <message/>} stanza, or null when absent. */
        @Nullable
        public final String messageXml;

        /** Server-reported delivery trigger ({@link #TRIGGER_ONLINE}), or null for time-based. */
        @Nullable
        public final String trigger;

        public ScheduledEntry(
                final String id,
                final Jid to,
                final long deliverAtUnixSec,
                final String preview) {
            this(id, to, deliverAtUnixSec, preview, null, null, null, null);
        }

        public ScheduledEntry(
                final String id,
                final Jid to,
                final long deliverAtUnixSec,
                final String preview,
                @Nullable final String body,
                @Nullable final String oobUrl,
                @Nullable final String messageXml) {
            this(id, to, deliverAtUnixSec, preview, body, oobUrl, messageXml, null);
        }

        public ScheduledEntry(
                final String id,
                final Jid to,
                final long deliverAtUnixSec,
                final String preview,
                @Nullable final String body,
                @Nullable final String oobUrl,
                @Nullable final String messageXml,
                @Nullable final String trigger) {
            this.id = id;
            this.to = to;
            this.deliverAtUnixSec = deliverAtUnixSec;
            this.preview = preview;
            this.body = body;
            this.oobUrl = oobUrl;
            this.messageXml = messageXml;
            this.trigger = trigger;
        }

        /** True when the server delivers this entry on the recipient's next available presence. */
        public boolean isWhenOnline() {
            return TRIGGER_ONLINE.equals(trigger);
        }
    }

    /**
     * Hand a message to the server for delayed delivery.
     *
     * @param message          transient message entity carrying plaintext body and encryption
     * @param deliverAtUnixSec absolute delivery time in unix seconds, in the future and within
     *                         one year
     * @return future completing with the server-assigned id of the scheduled message
     */
    public ListenableFuture<String> scheduleMessage(
            final Message message, final long deliverAtUnixSec) {
        return scheduleMessage(message, deliverAtUnixSec, null);
    }

    /**
     * Hand a message to the server for delayed delivery.
     *
     * @param message          transient message entity carrying plaintext body and encryption
     * @param deliverAtUnixSec absolute delivery time in unix seconds; ignored when {@code trigger}
     *                         is {@link #TRIGGER_ONLINE}
     * @param trigger          optional delivery trigger; {@link #TRIGGER_ONLINE} defers delivery
     *                         until the recipient's next available presence
     * @return future completing with the server-assigned id of the scheduled message
     */
    public ListenableFuture<String> scheduleMessage(
            final Message message,
            final long deliverAtUnixSec,
            @Nullable final String trigger) {
        // Local files cannot be scheduled (they would need uploading first); a message that
        // already carries a remote URL (HTTP File Upload result) is scheduled as an OOB stanza
        if (message.isFileOrImage() && !message.hasFileOnRemoteHost()) {
            return Futures.immediateFailedFuture(
                    new ScheduledException(ErrorType.BAD_REQUEST, "attachments cannot be scheduled"));
        }
        if (!TRIGGER_ONLINE.equals(trigger)) {
            final long now = System.currentTimeMillis() / 1000;
            if (deliverAtUnixSec <= now) {
                return Futures.immediateFailedFuture(
                        new ScheduledException(ErrorType.BAD_REQUEST, "delivery time must be in the future"));
            }
            if (deliverAtUnixSec > now + MAX_HORIZON_SECONDS) {
                return Futures.immediateFailedFuture(
                        new ScheduledException(
                                ErrorType.BAD_REQUEST, "delivery time is too far in the future"));
            }
        }
        // Mirror what XmppConnectionService.sendMessage does before generating a packet: the
        // server rejects a stored <message> without a usable 'to' attribute
        if (message.getCounterpart() == null
                && !message.isPrivateMessage()
                && message.getConversation() instanceof Conversation conversation
                && conversation.getAddress() != null) {
            message.setCounterpart(conversation.getAddress().asBareJid());
        }
        // Cache the full plaintext locally: server previews are truncated and editing
        // requires re-sending the original content
        cachePreview(message.getUuid(), message.getRawBody(), message.getEncryption());
        return Futures.transformAsync(
                buildPacket(message),
                packet -> sendWithRetry(message, packet, deliverAtUnixSec, trigger, 0),
                MoreExecutors.directExecutor());
    }

    /**
     * List scheduled messages stored on the server, optionally filtered by recipient.
     *
     * <p>Previews starting with "[Encrypted" are replaced with the locally cached plaintext when
     * available.
     */
    public ListenableFuture<List<ScheduledEntry>> queryScheduledMessages(final Jid filterJid) {
        return queryScheduledMessages(getAccount(), filterJid, false);
    }

    /**
     * Overload filtering by recipient using the {@code to} attribute understood by the updated
     * server module, which embeds a full {@code <message/>} (body + media) into each item.
     */
    public ListenableFuture<List<ScheduledEntry>> queryScheduledMessages(
            final Account account, final Jid filterTo) {
        return queryScheduledMessages(account, filterTo, true);
    }

    private ListenableFuture<List<ScheduledEntry>> queryScheduledMessages(
            final Account account, final Jid filterJid, final boolean useToAttribute) {
        final var iq = new Iq(Iq.Type.GET);
        iq.setTo(account.getJid().asBareJid());
        iq.setFrom(account.getJid());
        final var query = iq.addExtension(new ScheduledQuery());
        if (filterJid != null) {
            if (useToAttribute) {
                query.setTo(filterJid.asBareJid());
            } else {
                query.setJid(filterJid.asBareJid());
            }
        }
        final var accountJid = account.getJid().asBareJid();
        return Futures.transform(
                connection.sendIqPacket(iq),
                response -> {
                    final var queryResponse = response.getExtension(ScheduledQuery.class);
                    if (queryResponse == null) {
                        // A well-formed reply always carries the <query/> element, even when
                        // nothing is scheduled; its absence means the response was not parsed
                        // as expected, so surface it instead of showing an empty list
                        Log.e(
                                Config.LOGTAG,
                                accountJid
                                        + ": scheduled messages query response contained no query element");
                        throw new IllegalStateException(
                                "server response contained no query element");
                    }
                    // Cache the module version reported in the response for the server info screen
                    final var serverVersion = queryResponse.getVersion();
                    if (!Strings.isNullOrEmpty(serverVersion)) {
                        previews().edit().putString(SERVER_VERSION_KEY, serverVersion).apply();
                    }
                    final var entries = new ArrayList<ScheduledEntry>();
                    for (final var item : queryResponse.getExtensions(ScheduledItem.class)) {
                        entries.add(toEntry(item));
                    }
                    Log.d(
                            Config.LOGTAG,
                            accountJid
                                    + ": scheduled messages query returned "
                                    + entries.size()
                                    + " item(s)");
                    return entries;
                },
                MoreExecutors.directExecutor());
    }

    /**
     * Remove a scheduled message from the server. An {@code item-not-found} error means the
     * message was already delivered and is reported as success.
     */
    public ListenableFuture<Void> cancelScheduledMessage(final String serverId) {
        final ListenableFuture<Void> future =
                Futures.transform(
                        deleteScheduledMessage(serverId),
                        deleted -> {
                            forgetPreview(serverId);
                            return null;
                        },
                        MoreExecutors.directExecutor());
        return future;
    }

    /**
     * Same wire operation as {@link #cancelScheduledMessage} but distinguishes "deleted now"
     * from "already delivered" ({@code item-not-found}), which callers such as editing need.
     */
    public ListenableFuture<Boolean> deleteScheduledMessage(final String serverId) {
        final var iq = new Iq(Iq.Type.SET);
        iq.setTo(getAccount().getJid().asBareJid());
        iq.setFrom(getAccount().getJid());
        final var cancel = iq.addExtension(new CancelScheduled());
        cancel.setId(serverId);
        final var future =
                Futures.transform(
                        connection.sendIqPacket(iq),
                        response -> {
                            removeLocalCopy(serverId);
                            return true;
                        },
                        MoreExecutors.directExecutor());
        return Futures.<Boolean, IqErrorException>catchingAsync(
                future,
                IqErrorException.class,
                throwable -> {
                    if (throwable.getErrorCondition() instanceof Condition.ItemNotFound) {
                        Log.d(
                                Config.LOGTAG,
                                getAccount().getJid().asBareJid()
                                        + ": scheduled message "
                                        + serverId
                                        + " already delivered");
                        return Futures.<Boolean>immediateFuture(false);
                    }
                    return Futures.<Boolean>immediateFailedFuture(mapError(throwable));
                },
                MoreExecutors.directExecutor());
    }

    // ------------------------------------------------------------------------------------------------

    private ListenableFuture<im.conversations.android.xmpp.model.stanza.Message> buildPacket(
            final Message message) {
        switch (message.getEncryption()) {
            case Message.ENCRYPTION_NONE:
                return supplyAsync(
                        () -> context.getMessageGenerator().generateChat(message));
            case Message.ENCRYPTION_PGP:
            case Message.ENCRYPTION_DECRYPTED:
                // encryptIfNeeded performs the OpenKeychain round-trip asynchronously and leaves
                // the ciphertext on the message; generatePgpChat then wraps it in
                // <x xmlns="jabber:x:encrypted">
                return Futures.transformAsync(
                        PgpEngine.encryptIfNeeded(context.getPgpEngine(), message),
                        unused ->
                                supplyAsync(
                                        () ->
                                                context.getMessageGenerator()
                                                        .generatePgpChat(message)),
                        MoreExecutors.directExecutor());
            case Message.ENCRYPTION_AXOLOTL:
                return supplyAsync(
                        () -> {
                            message.setFingerprint(
                                    getAccount().getAxolotlService().getOwnFingerprint());
                            final XmppAxolotlMessage axolotlMessage =
                                    getAccount().getAxolotlService().encrypt(message);
                            if (axolotlMessage == null) {
                                throw new ScheduledException(
                                        ErrorType.ENCRYPTION_FAILED, "OMEMO encryption failed");
                            }
                            return context.getMessageGenerator().generateAxolotlChat(message, axolotlMessage);
                        });
            default:
                return Futures.immediateFailedFuture(
                        new ScheduledException(
                                ErrorType.BAD_REQUEST,
                                "unsupported encryption " + message.getEncryption()));
        }
    }

    private ListenableFuture<String> sendWithRetry(
            final Message message,
            final im.conversations.android.xmpp.model.stanza.Message packet,
            final long deliverAtUnixSec,
            @Nullable final String trigger,
            final int attempt) {
        final var recipient = packet.getTo();
        if (recipient == null) {
            return Futures.immediateFailedFuture(
                    new ScheduledException(
                            ErrorType.BAD_REQUEST, "generated message has no recipient"));
        }
        Log.d(
                Config.LOGTAG,
                getAccount().getJid().asBareJid()
                        + ": scheduling message id="
                        + packet.getId()
                        + " to="
                        + recipient
                        + " type="
                        + packet.getType()
                        + " deliver_at="
                        + deliverAtUnixSec
                        + " (attempt "
                        + attempt
                        + ")");
        final var iq = new Iq(Iq.Type.SET);
        iq.setTo(getAccount().getJid().asBareJid());
        iq.setFrom(getAccount().getJid());
        final var schedule = iq.addExtension(new Schedule());
        if (TRIGGER_ONLINE.equals(trigger)) {
            schedule.setTrigger(TRIGGER_ONLINE);
        } else {
            schedule.setDeliverAt(deliverAtUnixSec);
        }
        schedule.addChild(packet);
        final var future =
                Futures.transform(
                        connection.sendIqPacket(iq),
                        response -> {
                            final var scheduleResponse = response.getExtension(Schedule.class);
                            final var serverId =
                                    scheduleResponse == null ? null : scheduleResponse.getId();
                            if (Strings.isNullOrEmpty(serverId)) {
                                throw new IllegalStateException(
                                        "server did not return a schedule id");
                            }
                            rememberServerId(message, serverId);
                            return serverId;
                        },
                        MoreExecutors.directExecutor());
        return Futures.catchingAsync(
                future,
                IqErrorException.class,
                throwable -> {
                    if (throwable.getErrorCondition() instanceof Condition.Conflict
                            && attempt < MAX_CONFLICT_RETRIES) {
                        Log.d(
                                Config.LOGTAG,
                                getAccount().getJid().asBareJid()
                                        + ": schedule id conflict, regenerating uuid (attempt "
                                        + (attempt + 1)
                                        + ")");
                        forgetPreview(message.getUuid());
                        message.setUuid(UUID.randomUUID().toString());
                        cachePreview(
                                message.getUuid(), message.getRawBody(), message.getEncryption());
                        return Futures.transformAsync(
                                buildPacket(message),
                                retryPacket ->
                                        sendWithRetry(
                                                message,
                                                retryPacket,
                                                deliverAtUnixSec,
                                                trigger,
                                                attempt + 1),
                                MoreExecutors.directExecutor());
                    }
                    return Futures.immediateFailedFuture(mapError(throwable));
                },
                MoreExecutors.directExecutor());
    }

    private ScheduledException mapError(final IqErrorException exception) {
        final var condition = exception.getErrorCondition();
        if (condition instanceof Condition.ResourceConstraint) {
            return new ScheduledException(
                    ErrorType.LIMIT_REACHED, "too many scheduled messages on the server");
        } else if (condition instanceof Condition.ServiceUnavailable) {
            return new ScheduledException(
                    ErrorType.NOT_SUPPORTED, "scheduled messages are not available");
        } else if (condition instanceof Condition.Forbidden
                || condition instanceof Condition.NotAllowed
                || condition instanceof Condition.NotAuthorized) {
            return new ScheduledException(ErrorType.FORBIDDEN, "scheduling is not allowed");
        } else if (condition instanceof Condition.NotAcceptable) {
            return new ScheduledException(ErrorType.MESSAGE_TOO_LARGE, "message is too large");
        } else if (condition instanceof Condition.BadRequest) {
            return new ScheduledException(ErrorType.BAD_REQUEST, "server rejected the request");
        }
        return new ScheduledException(ErrorType.UNKNOWN, Strings.nullToEmpty(exception.getMessage()));
    }

    private ScheduledEntry toEntry(final ScheduledItem item) {
        var preview = Strings.nullToEmpty(item.getPreview());
        if (preview.startsWith(ENCRYPTED_PREVIEW_PREFIX)) {
            final var cached = previews().getString(PREVIEW_KEY_PREFIX + item.getId(), null);
            if (cached != null) {
                preview = cached;
            }
        }
        // Primary data source: the full <message/> embedded by the server. Fall back to the
        // legacy preview-only entry when an older server sent no nested message.
        String body = null;
        String oobUrl = null;
        String messageXml = null;
        final var messageEl = item.getMessageElement();
        if (messageEl != null) {
            body = messageEl.findChildContent("body");
            final var oob = messageEl.findChild("x", Namespace.OOB);
            if (oob != null) {
                oobUrl = oob.findChildContent("url", Namespace.OOB);
            }
            messageXml = messageEl.toString();
        }
        return new ScheduledEntry(
                item.getId(),
                item.getTo(),
                item.getDeliverAt(),
                preview,
                body,
                oobUrl,
                messageXml,
                item.getTrigger());
    }

    /** Full plaintext cached at scheduling time, or null when not cached. */
    @Nullable
    public String cachedText(final String serverId) {
        return previews().getString(PREVIEW_KEY_PREFIX + serverId, null);
    }

    /** Encryption originally used for the scheduled message, or -1 when unknown. */
    public int cachedEncryption(final String serverId) {
        return previews().getInt(ENCRYPTION_KEY_PREFIX + serverId, -1);
    }

    /**
     * Version of the server module as reported in the {@code version} attribute of a listing
     * response, persisted across restarts; null until a response carrying a version is seen.
     */
    @Nullable
    public String getServerModuleVersion() {
        return previews().getString(SERVER_VERSION_KEY, null);
    }

    private SharedPreferences previews() {
        return context.getSharedPreferences(
                "scheduled_message_previews_" + getAccount().getJid().asBareJid(),
                Context.MODE_PRIVATE);
    }

    private void cachePreview(final String key, final String plaintext, final int encryption) {
        if (Strings.isNullOrEmpty(key) || Strings.isNullOrEmpty(plaintext)) {
            return;
        }
        previews()
                .edit()
                .putString(PREVIEW_KEY_PREFIX + key, plaintext)
                .putInt(ENCRYPTION_KEY_PREFIX + key, encryption)
                .apply();
    }

    /** Drops the local history copy of the scheduled message, if present (legacy cleanup). */
    private void removeLocalCopy(final String serverId) {
        for (final Conversation conversation : context.getConversations()) {
            final Message local = conversation.findMessageWithUuid(serverId);
            if (local != null) {
                conversation.remove(local);
                if (getDatabase().deleteMessage(local.getUuid())) {
                    Log.d(
                            Config.LOGTAG,
                            getAccount().getJid().asBareJid()
                                    + ": removed local copy of cancelled scheduled message "
                                    + serverId);
                }
                context.updateConversationUi();
                return;
            }
        }
    }

    private void rememberServerId(final Message message, final String serverId) {
        final var plaintext = message.getRawBody();
        if (Strings.isNullOrEmpty(plaintext)) {
            return;
        }
        previews()
                .edit()
                .putString(PREVIEW_KEY_PREFIX + serverId, plaintext)
                .putInt(ENCRYPTION_KEY_PREFIX + serverId, message.getEncryption())
                .remove(PREVIEW_KEY_PREFIX + message.getUuid())
                .remove(ENCRYPTION_KEY_PREFIX + message.getUuid())
                .apply();
    }

    private void forgetPreview(final String key) {
        if (Strings.isNullOrEmpty(key)) {
            return;
        }
        previews()
                .edit()
                .remove(PREVIEW_KEY_PREFIX + key)
                .remove(ENCRYPTION_KEY_PREFIX + key)
                .apply();
    }

    private <T> ListenableFuture<T> supplyAsync(final Callable<T> callable) {
        final var result = SettableFuture.<T>create();
        executor.execute(
                () -> {
                    try {
                        result.set(callable.call());
                    } catch (final Throwable throwable) {
                        result.setException(throwable);
                    }
                });
        return result;
    }
}