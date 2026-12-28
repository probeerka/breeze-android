package im.conversations.android.xmpp.model.scheduled;

import androidx.annotation.Nullable;
import im.conversations.android.annotation.XmlElement;
import im.conversations.android.xmpp.model.Extension;

/**
 * Request element carrying a {@code <message/>} stanza to be delivered later, or the empty
 * response element confirming storage of a scheduled message.
 *
 * <pre>
 * &lt;schedule xmlns="urn:custom:scheduled:1" deliver_at="1234567890"&gt;
 *   &lt;message xmlns="jabber:client" to="..." id="..."&gt;...&lt;/message&gt;
 * &lt;/schedule&gt;
 * </pre>
 */
@XmlElement
public class Schedule extends Extension {

    public Schedule() {
        super(Schedule.class);
    }

    public void setDeliverAt(final long unixSeconds) {
        this.setAttribute("deliver_at", unixSeconds);
    }

    public long getDeliverAt() {
        return this.getLongAttribute("deliver_at");
    }

    public String getId() {
        return this.getAttribute("id");
    }

    /**
     * Delivery trigger; {@code "online"} asks the server to deliver the message as soon as the
     * recipient becomes available, instead of at {@link #getDeliverAt()}.
     */
    public void setTrigger(@Nullable final String trigger) {
        this.setAttribute("trigger", trigger);
    }

    @Nullable
    public String getTrigger() {
        return this.getAttribute("trigger");
    }
}