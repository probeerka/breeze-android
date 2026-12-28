# XEP-0901: Scheduled Message Delivery

- **Status:** Custom extension (Cheogram/Conversations), version **1.1.0**
- **Namespace:** `urn:custom:scheduled:1`
- **Legacy namespace:** `urn:custom:scheduled` (pre-versioning clients; servers MUST keep answering requests in whichever namespace they arrived with)
- **Reference implementation:** Prosody module `mod_scheduled_messages` (`scheduled_messages.lua` in this repository); client counterpart: `ScheduledMessageManager`

## 1. Overview

The extension lets a client hand a fully generated `<message/>` stanza to the user's
home server for **delayed delivery**. The message is stored server-side and delivered
later through the **sender's outgoing pipeline**, so it only appears in the sender's
history (MAM archive, carbons to the sender's other resources) after actual delivery.
Scheduling survives the device being offline.

The queue is per-user (bare JID). A user may only manage their own queue.

## 2. Discovery

A server supporting the extension publishes both features (`urn:custom:scheduled:1`
and the legacy `urn:custom:scheduled`) in **two** places:

1. In the `disco#info` response of the **host/vhost** (`module:add_feature`):

```xml
<iq type='result' to='user@example.com/cpu' id='disco1'>
  <query xmlns='http://jabber.org/protocol/disco#info'>
    <identity category='server' type='im'/>
    <feature var='urn:custom:scheduled:1'/>
    <!-- legacy builds also look for this one -->
    <feature var='urn:custom:scheduled'/>
  </query>
</iq>
```

2. In the `disco#info` response of the user's **bare JID**: Prosody fires
   `account-disco-info` when answering disco#info requests addressed to user
   accounts, so the module adds both features there as well:

```xml
<iq type='result' to='user@example.com' id='disco2'>
  <query xmlns='http://jabber.org/protocol/disco#info'>
    <feature var='urn:custom:scheduled:1'/>
    <feature var='urn:custom:scheduled'/>
    <!-- since 1.1.0: module version via a data form -->
    <x xmlns='jabber:x:data' type='result'>
      <field var='FORM_TYPE' type='hidden'><value>urn:custom:scheduled:1</value></field>
      <field var='urn:custom:scheduled:1#version'><value>1.1.0</value></field>
    </x>
  </query>
</iq>
```

Since **1.1.0** the account disco#info response additionally carries a
`jabber:x:data` form exposing the server module version (field
`urn:custom:scheduled:1#version`). Clients MAY cache it and display it (e.g., on
the server info screen); the listing response below is the primary source.

Clients MUST treat the absence of `urn:custom:scheduled:1` as "scheduling not
supported" and hide scheduling UI. Cheogram checks the account (bare JID)
disco#info cache first and falls back to the domain (host) cache, so the status
is detected correctly regardless of which entity advertises the feature.

## 3. Stanzas

All IQs are addressed by the user to their own bare JID (`to='user@example.com'`).
Servers reject any IQ whose authenticated bare JID differs from the `to` address
(error `auth/forbidden`).

### 3.1 Scheduling (`<schedule/>`, IQ set)

The client embeds the complete, already-generated message stanza (body, OOB
attachments, encryption payloads such as OMEMO/PGP) inside `<schedule/>`:

```xml
<iq type='set' id='sched1' to='user@example.com'>
  <schedule xmlns='urn:custom:scheduled:1' deliver_at='1735689600'>
    <message xmlns='jabber:client' to='alice@example.org' type='chat' id='m1'>
      <body>hello later</body>
    </message>
  </schedule>
</iq>
```

- `deliver_at` — absolute Unix time in **seconds**; MUST be in the future and no
  more than one year ahead (`MAX_HORIZON = 365 days`). Not required when
  `trigger="online"` is used (see below).
- `trigger` (optional) — delivery trigger. The value `online` means the message
  is delivered as soon as the recipient becomes available (next available
  presence), instead of at `deliver_at`. With `trigger="online"` the server does
  **not** require a future `deliver_at` (it stores `deliver_at=0`) and does not
  start a countdown timer; any other value of `trigger` is ignored and the entry
  is treated as time-based. See section 5.6.
- The embedded `<message/>` SHOULD carry `xmlns='jabber:client'`; a `<message/>`
  without an explicit namespace (inherited from `<schedule/>`) is also accepted.
- The message `id` attribute, if present, is used as the queue entry id; otherwise
  the server generates a UUID.

Example of an online-triggered schedule (no `deliver_at`):

```xml
<iq type='set' id='sched2' to='user@example.com'>
  <schedule xmlns='urn:custom:scheduled:1' trigger='online'>
    <message xmlns='jabber:client' to='alice@example.org' type='chat' id='m2'>
      <body>hello when you are online</body>
    </message>
  </schedule>
</iq>
```

Successful response (echoing the request namespace):

```xml
<iq type='result' id='sched1' to='user@example.com/cpu'>
  <schedule xmlns='urn:custom:scheduled:1' id='f47ac10b-58cc-4372-a567-0e02b2c3d479'/>
</iq>
```

Limits enforced by the reference server: at most **100 entries per user** and
**256 KiB** per stored stanza.

### 3.2 Listing (`<query/>`, IQ get)

```xml
<iq type='get' id='list1' to='user@example.com'>
  <query xmlns='urn:custom:scheduled:1' to='alice@example.org'/>
</iq>
```

- Optional recipient filter: attribute `to` (bare JID). The legacy attribute `jid`
  is still accepted for backward compatibility. Without a filter the whole queue
  of the user is returned.
- Entries are sorted by `deliver_at` ascending (nearest first).

Response; each `<item/>` carries metadata attributes plus, as the **primary data
source**, the full embedded `<message/>` stanza (body text, OOB URL, encryption
payloads). The `preview` attribute is kept only for backward compatibility with
old clients and may be truncated.

Since **1.1.0** the response `<query/>` carries a `version` attribute with the
server module version; clients SHOULD cache it and MAY display it (e.g., as
"Available (v1.1.0)" on the server info screen).

```xml
<iq type='result' id='list1' to='user@example.com/cpu'>
  <query xmlns='urn:custom:scheduled:1' version='1.1.0'>
    <item id='f47ac10b-...' to='alice@example.org' deliver_at='1735689600' preview='hello later'>
      <message xmlns='jabber:client' to='alice@example.org' type='chat' id='m1'>
        <body>hello later</body>
      </message>
    </item>
    <!-- online-triggered entry: deliver_at is 0, trigger marks the mode -->
    <item id='a1b2c3d4-...' to='bob@example.org' deliver_at='0' trigger='online' preview=''>
      <message xmlns='jabber:client' to='bob@example.org' type='chat' id='m2'>
        <body>hello when you are online</body>
      </message>
    </item>
  </query>
</iq>
```

An empty `<query/>` (no `<item/>` children) means the queue is empty; a reply
without any `<query/>` element indicates a malformed response.

### 3.3 Cancelling (`<cancel/>`, IQ set)

```xml
<iq type='set' id='cancel1' to='user@example.com'>
  <cancel xmlns='urn:custom:scheduled:1' id='f47ac10b-...'/>
</iq>
```

Response: empty `<iq type='result'/>`. There is no update operation in the
protocol; "reschedule" is implemented client-side as cancel + re-schedule.

## 4. Error conditions

| Condition | Type | When |
|---|---|---|
| `bad-request` | modify | invalid/missing `deliver_at` (time-based entries only), time in the past, more than one year ahead, invalid or missing `to` in the message stanza, missing `id` in `<cancel/>` |
| `resource-constraint` | wait | user queue limit (100) reached |
| `conflict` | cancel | an entry with the same id already exists |
| `not-acceptable` | modify | stored stanza exceeds the size limit |
| `item-not-found` | cancel | `<cancel/>` for an unknown or already-delivered id |
| `internal-server-error` | wait | storage backend failure |
| `forbidden` | auth | IQ addressed to another user's queue |
| `not-allowed` | cancel | virtual host mismatch |

## 5. Delivery rules

1. When `deliver_at` is reached, the server removes the entry from the queue
   **before** sending (at-most-once semantics; a crash during delivery loses the
   message rather than duplicating it).
2. The stanza is routed through the **sender's outgoing c2s pipeline** (Prosody:
   `core_process_stanza` with a synthetic origin bound to the sender), so:
   - `mod_mam` archives it into the sender's history (it becomes visible there
     only after actual delivery, never at scheduling time);
   - `mod_carbons` copies it as `<sent/>` to the sender's other online resources.
3. Hints that would suppress archiving/copying (`no-store`, `no-copy` from
   `urn:xmpp:hints`) are stripped before delivery.
4. After a server restart, pending timers are restored from storage; overdue
   messages are delivered almost immediately, spread out slightly to avoid bursts.
5. Encrypted payloads (OMEMO/PGP) are stored and delivered verbatim; the server
   never decrypts them. Previews of encrypted messages are reported as
   `[Encrypted OMEMO]` / `[Encrypted PGP]`.
6. Entries with `trigger="online"` are delivered when the recipient sends an
   **available presence** (a presence stanza without a `type` attribute). The
   reference server keeps an in-memory index `recipient_bare -> sender -> ids`
   so incoming presences do not scan every user's queue; the index is rebuilt
   from storage on module load and cleaned up on delivery or cancellation.
   Delivery itself follows rules 1–3 above (same at-most-once semantics, same
   outgoing-pipeline routing). Such entries report `deliver_at='0'` and carry
   `trigger='online'` in listing responses.

## 6. Versioning

The namespace is versioned (`:1`). Servers advertising both namespaces MUST
answer every request with the **same namespace the request used**, so old clients
(legacy namespace) and new clients (`:1`) interoperate against one queue. New
clients MUST use `urn:custom:scheduled:1` exclusively.
