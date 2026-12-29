package im.conversations.android.xmpp.model.scheduled;

import androidx.annotation.Nullable;
import eu.siacs.conversations.xml.Element;
import eu.siacs.conversations.xml.Namespace;
import eu.siacs.conversations.xmpp.Jid;
import im.conversations.android.annotation.XmlElement;
import im.conversations.android.xmpp.model.Extension;

/**
 * A single stored scheduled message as returned inside a {@link ScheduledQuery} response.
 *
 * <pre>
 * &lt;item xmlns="urn:custom:scheduled:1" id="..." to="..." deliver_at="..." preview="..."&gt;
 *   &lt;message xmlns="jabber:client"&gt;...&lt;/message&gt;
 * &lt;/item&gt;
 * </pre>
 */
@XmlElement(name = "item")
public class ScheduledItem extends Extension {

    public ScheduledItem() {
        super(ScheduledItem.class);
    }

    public String getId() {
        return this.getAttribute("id");
    }

    public Jid getTo() {
        return this.getAttributeAsJid("to");
    }

    public long getDeliverAt() {
        return this.getLongAttribute("deliver_at");
    }

    public String getPreview() {
        return this.getAttribute("preview");
    }

    /**
     * Delivery trigger reported by the server, or null for time-based delivery.
     * {@code "online"} means the message waits for the recipient's next available presence.
     */
    @Nullable
    public String getTrigger() {
        return this.getAttribute("trigger");
    }

    /**
     * The full {@code <message/>} stanza embedded by the server: the primary data source for
     * the scheduled messages screen (body text, OOB attachments, encryption payloads).
     *
     * @return the nested message element, or null when the server only sent a preview
     */
    @Nullable
    public Element getMessageElement() {
        final Element message = this.findChild("message", Namespace.JABBER_CLIENT);
        return message != null ? message : this.findChild("message");
    }
}