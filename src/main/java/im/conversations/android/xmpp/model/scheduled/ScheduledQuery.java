package im.conversations.android.xmpp.model.scheduled;

import androidx.annotation.Nullable;
import eu.siacs.conversations.xmpp.Jid;
import im.conversations.android.annotation.XmlElement;
import im.conversations.android.xmpp.model.Extension;

/**
 * Query element listing stored scheduled messages, optionally filtered by recipient.
 *
 * <pre>
 * &lt;query xmlns="urn:custom:scheduled:1" jid="recipient@example.com"/&gt;
 * &lt;query xmlns="urn:custom:scheduled:1" to="recipient@example.com"/&gt;
 * </pre>
 */
@XmlElement(name = "query")
public class ScheduledQuery extends Extension {

    public ScheduledQuery() {
        super(ScheduledQuery.class);
    }

    public void setJid(final Jid jid) {
        this.setAttribute("jid", jid);
    }

    /** Recipient filter understood by the updated server module ({@code to} attribute). */
    public void setTo(final Jid jid) {
        this.setAttribute("to", jid);
    }

    /**
     * Version of the server module that answered the listing request, or null when the server
     * does not report one (pre-1.1.0 modules).
     */
    @Nullable
    public String getVersion() {
        return this.getAttribute("version");
    }
}