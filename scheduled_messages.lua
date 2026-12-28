-- mod_scheduled_messages.lua
-- XEP-0901: Scheduled Message Delivery
-- Отложенная серверная доставка сообщений (xmlns="urn:custom:scheduled:1";
-- легаси "urn:custom:scheduled" поддерживается для старых сборок клиента)
--
-- Установка: скопировать в каталог модулей Prosody (например,
-- /usr/lib/prosody/modules/ или custom_plugins) и включить
-- в VirtualHost:  modules_enabled = { "scheduled_messages" }

local st = require "util.stanza";
local jid_bare = require "util.jid".bare;
local jid_prep = require "util.jid".prep;
local jid_split = require "util.jid".split;
local xml = require "util.xml";
local uuid_gen = require "util.uuid".generate;
local os_time = os.time;

local MODULE_VERSION = "1.1.0";
local XMLNS = "urn:custom:scheduled:1";
-- Обратная совместимость со старыми сборками APK (до версионирования)
local XMLNS_LEGACY = "urn:custom:scheduled";
local OMEMO_XMLNS = "eu.siacs.conversations.axolotl";
local PGP_XMLNS = "jabber:x:encrypted";

-- Ограничения (защита от распухания store и вечных таймеров)
local MAX_HORIZON = 365 * 24 * 3600; -- не дальше чем на год вперёд
local MAX_MESSAGES_PER_USER = 100;   -- максимум отложенных на пользователя
local MAX_STANZA_SIZE = 256 * 1024;  -- максимум размера сохраняемой станзы

-- keyval-стор: одно значение на пользователя — таблица { [msg_id] = record }.
-- Режим "map" не используется: на бэкенде internal пакетный store:get(username)
-- возвращает nil, из-за чего список и лимит всегда видели 0 записей.
local store = module:open_store("scheduled_messages");
local timers = {}; -- timers[user_bare_jid][msg_id] = timer_handle

-- Индекс задач с trigger="online": online_waiters[recipient_bare][user_jid] = { msg_id, ... }.
-- Позволяет находить задачи по presence получателя, не сканируя очередь всех
-- пользователей хоста при каждом присутствии.
local online_waiters = {};

local function add_waiter(recipient_bare, user_jid, msg_id)
    if not recipient_bare then return; end
    online_waiters[recipient_bare] = online_waiters[recipient_bare] or {};
    online_waiters[recipient_bare][user_jid] = online_waiters[recipient_bare][user_jid] or {};
    table.insert(online_waiters[recipient_bare][user_jid], msg_id);
end

local function remove_waiter(recipient_bare, user_jid, msg_id)
    local waiters = recipient_bare and online_waiters[recipient_bare];
    if not waiters then return; end
    local ids = waiters[user_jid];
    if not ids then return; end
    for i, id in ipairs(ids) do
        if id == msg_id then
            table.remove(ids, i);
            break;
        end
    end
    if not next(ids) then
        waiters[user_jid] = nil;
    end
    if not next(waiters) then
        online_waiters[recipient_bare] = nil;
    end
end

-- Анонсируем фичу в Service Discovery (disco#info); легаси-namespace
-- оставляем, чтобы старые сборки клиента продолжали её находить
module:add_feature(XMLNS);
module:add_feature(XMLNS_LEGACY);

-- Дополнительно анонсируем фичи в disco#info аккаунта (bare JID): Prosody
-- вызывает account-disco-info при ответах на запросы к пользовательским адресам
module:hook("account-disco-info", function(event)
    event.reply:tag("feature", { var = XMLNS }):up();
    event.reply:tag("feature", { var = XMLNS_LEGACY }):up();
    -- Отдаём версию модуля через форму jabber:x:data, чтобы клиент мог показать
    -- её на экране «Информация о сервере» без отдельного запроса очереди
    local form = event.reply:tag("x", { xmlns = "jabber:x:data", type = "result" });
    local form_type = form:tag("field", { var = "FORM_TYPE", type = "hidden" });
    form_type:tag("value"):text(XMLNS);
    form_type:up();
    local version_field = form:tag("field", { var = XMLNS .. "#version" });
    version_field:tag("value"):text(MODULE_VERSION);
    version_field:up();
    form:up();
end);

module:log("info", "Loaded mod_scheduled_messages v%s (%s)", MODULE_VERSION, XMLNS);

local function extract_preview(msg_stanza)
    if msg_stanza:get_child("encrypted", OMEMO_XMLNS) then
        return "[Encrypted OMEMO]";
    end
    if msg_stanza:get_child("x", PGP_XMLNS) then
        return "[Encrypted PGP]";
    end
    local body = msg_stanza:get_child_text("body");
    if body and #body > 0 then
        if #body > 120 then
            return body:sub(1, 117) .. "...";
        end
        return body;
    end
    return "";
end

-- Готовит сохранённый XML к вложению в ответ iq-get как дочерний <message>:
-- парсит строку, клонирует станзу и выставляет корневой xmlns='jabber:client',
-- чтобы клиент распознал её как XMPP-станзу сообщения. У прямых потомков без
-- явного namespace (<body>) проставляем его явно: парсер не гарантирует
-- разрешение наследования, а клиенту нужен корректный namespace для Body.
-- Элементы с собственным xmlns (jabber:x:oob, OMEMO/PGP и т.п.) не трогаем.
local function build_embedded_message(stanza_str, preview)
    if not stanza_str or stanza_str == "" then
        return nil;
    end
    local parsed, err = xml.parse(stanza_str);
    if not parsed then
        module:log("warn", "Failed to parse stored stanza for embedding: %s", tostring(err));
        return nil;
    end
    local msg_el = st.clone(parsed);
    msg_el.attr.xmlns = "jabber:client";
    msg_el:maptags(function(tag)
        if tag.name == "body" and not tag.attr.xmlns then
            tag.attr.xmlns = "jabber:client";
        end
        return tag;
    end);
    -- Если тело по какой-то причине не нашлось при парсинге, но есть превью —
    -- добавляем его как <body>, чтобы клиент гарантированно отобразил текст
    if not msg_el:get_child("body") and preview and preview ~= "" then
        msg_el:tag("body"):text(preview):up();
    end
    return msg_el;
end

local function cancel_timer(user_jid, msg_id)
    if timers[user_jid] then
        if timers[user_jid][msg_id] then
            timers[user_jid][msg_id]:stop();
            timers[user_jid][msg_id] = nil;
        end
        if not next(timers[user_jid]) then
            timers[user_jid] = nil; -- не копим пустые таблицы
        end
    end
end

local function deliver_message(user_jid, msg_id)
    local username, host = jid_split(user_jid);
    if not username then return; end

    cancel_timer(user_jid, msg_id);

    local items = store:get(username) or {};
    local item = items[msg_id];
    if not item or not item.stanza then
        return;
    end

    -- Задача с trigger="online" доставляется по presence получателя:
    -- убираем её из индекса ожидающих
    if item.trigger == "online" then
        remove_waiter(jid_bare(item.to), user_jid, msg_id);
    end

    -- Парсим ДО удаления из хранилища, чтобы не потерять сообщение при сбое парсинга
    local parsed, err = xml.parse(item.stanza);
    if not parsed then
        module:log("error", "Failed to parse stored scheduled message %s for %s: %s", msg_id, user_jid, tostring(err));
        items[msg_id] = nil; -- битую запись не оставляем
        store:set(username, next(items) and items or nil);
        return;
    end

    -- Удаляем из хранилища до отправки, чтобы избежать дублей при сбое;
    -- пустая таблица удаляет ключ целиком (keyval-стор)
    items[msg_id] = nil;
    store:set(username, next(items) and items or nil);

    -- xml.parse уже возвращает станзу, preserialize/deserialize не нужен
    local out_stanza = parsed;
    out_stanza.attr.xmlns = nil; -- внутренний формат Prosody
    out_stanza.attr.from = user_jid; -- bare JID отправителя, без ресурса
    out_stanza.attr.id = msg_id;

    -- Убираем хинты, из-за которых mod_mam и mod_carbons пропускают станзу
    -- (клиент мог поставить их при первичной постановке в очередь)
    out_stanza:maptags(function(tag)
        if tag.attr.xmlns == "urn:xmpp:hints"
            and (tag.name == "no-store" or tag.name == "no-copy") then
            return nil;
        end
        return tag;
    end);

    module:log("debug", "Delivering scheduled message %s from %s to %s", msg_id, user_jid, tostring(out_stanza.attr.to));

    -- Пропускаем станзу через исходящий пайплайн отправителя: core_process_stanza
    -- выстреливает pre-message/* на хосте отправителя, где её перехватывают
    -- mod_mam (архивация) и mod_carbons (рассылка <sent/> на другие клиенты).
    -- fake_origin не совпадает ни с одной реальной сессией, поэтому карбоны
    -- получат все онлайн-клиенты отправителя, включая Cheogram.
    -- module:send не вызываем — core_process_stanza сам доставит станзу получателю.
    local fake_origin = {
        type = "c2s";
        username = username;
        host = host;
        full_jid = user_jid;
        send = function() end;
        log = module._log;
    };
    prosody.core_process_stanza(fake_origin, out_stanza);
end

-- Счётчик для растягивания доставки просроченных сообщений (после рестарта)
local overdue_seq = 0;

local function arm_timer(user_jid, msg_id, deliver_at)
    cancel_timer(user_jid, msg_id);

    local delay = deliver_at - os_time();
    if delay <= 0 then
        -- Время уже наступило/прошло (например, после рестарта):
        -- отправляем почти сразу, но растягиваем, чтобы не было шторма
        overdue_seq = overdue_seq % 100 + 1;
        delay = 0.05 * overdue_seq;
    end

    timers[user_jid] = timers[user_jid] or {};
    timers[user_jid][msg_id] = module:add_timer(delay, function()
        deliver_message(user_jid, msg_id);
    end);
end

-- Проверка прав доступа (клиент может управлять только своим bare JID)
local function check_auth(event)
    local origin, stanza = event.origin, event.stanza;
    local from_bare = jid_bare(stanza.attr.from);
    -- IQ может прийти без 'to' (адресован себе) — тогда считаем адресатом from_bare
    local to_bare = (stanza.attr.to and jid_bare(stanza.attr.to)) or from_bare;

    if not from_bare or from_bare ~= to_bare then
        origin.send(st.error_reply(stanza, "auth", "forbidden"));
        return nil;
    end

    local username, host = jid_split(from_bare);
    if host ~= module.host or not username then
        origin.send(st.error_reply(stanza, "cancel", "not-allowed"));
        return nil;
    end

    return from_bare, username;
end

-- Ищет дочерний элемент в версионированном или легаси namespace и возвращает
-- его вместе с фактическим xmlns запроса — ответ отправляем тем же namespace
local function get_child_either_ns(stanza, name)
    local el = stanza:get_child(name, XMLNS);
    if el then
        return el, XMLNS;
    end
    el = stanza:get_child(name, XMLNS_LEGACY);
    if el then
        return el, XMLNS_LEGACY;
    end
    return nil, nil;
end

-- 1 & 3. Обработка IQ SET: <schedule> и <cancel>
local function handle_schedule(event)
    local origin, stanza = event.origin, event.stanza;
    local user_jid, username = check_auth(event);
    if not user_jid then return true; end

    local schedule_el, req_xmlns = get_child_either_ns(stanza, "schedule");
    local trigger = schedule_el and schedule_el.attr.trigger;
    local deliver_at = tonumber(schedule_el and schedule_el.attr.deliver_at);

    if trigger == "online" then
        -- Доставка при появлении получателя в сети: отсчёт времени не нужен,
        -- запись ждёт available-presence получателя (см. handle_presence)
        deliver_at = 0;
    else
        trigger = nil; -- любое другое значение триггера игнорируем
        -- deliver_at: число, не NaN/inf, в будущем, не дальше MAX_HORIZON
        if not deliver_at or deliver_at ~= deliver_at or deliver_at == math.huge then
            origin.send(st.error_reply(stanza, "modify", "bad-request", "Invalid deliver_at"));
            return true;
        end

        local now = os_time();
        if deliver_at <= now then
            origin.send(st.error_reply(stanza, "modify", "bad-request", "deliver_at must be in the future"));
            return true;
        end
        if deliver_at - now > MAX_HORIZON then
            origin.send(st.error_reply(stanza, "modify", "bad-request", "deliver_at is too far in the future"));
            return true;
        end
    end

    -- Принимаем <message> с явным xmlns='jabber:client' или вовсе без xmlns
    -- (унаследованный от <schedule>), но не произвольные namespace
    local msg_stanza = schedule_el:get_child("message", "jabber:client");
    if not msg_stanza then
        local fallback = schedule_el:get_child("message");
        if fallback and fallback.attr.xmlns == nil then
            msg_stanza = fallback;
        end
    end

    -- Валидируем 'to' сразу (jid.prep): в момент срабатывания таймера
    -- отправлять ошибку отправителю уже поздно
    local to_jid = msg_stanza and msg_stanza.attr.to and jid_prep(msg_stanza.attr.to);
    if not to_jid or to_jid == "" then
        origin.send(st.error_reply(stanza, "modify", "bad-request", "Invalid or missing 'to' in message stanza"));
        return true;
    end
    local _, to_host = jid_split(to_jid);
    if not to_host then
        origin.send(st.error_reply(stanza, "modify", "bad-request", "Invalid 'to' JID"));
        return true;
    end

    -- Читаем единую таблицу пользователя один раз (keyval: значение — таблица)
    local items = store:get(username) or {};

    -- Лимит количества отложенных сообщений на пользователя
    local count = 0;
    for _ in pairs(items) do count = count + 1; end
    if count >= MAX_MESSAGES_PER_USER then
        origin.send(st.error_reply(stanza, "wait", "resource-constraint", "Too many scheduled messages"));
        return true;
    end

    local msg_id = msg_stanza.attr.id;
    if not msg_id or msg_id == "" then
        msg_id = uuid_gen();
        msg_stanza.attr.id = msg_id;
    end

    -- Не даём клиентскому id молча перезаписать существующую отложенную отправку
    if items[msg_id] then
        origin.send(st.error_reply(stanza, "cancel", "conflict"));
        return true;
    end

    -- Очищаем xmlns='jabber:client' при сериализации, чтобы не мешать роутингу;
    -- 'to' нормализуем через jid.prep, чтобы роутер не споткнулся при доставке
    local msg_clone = st.clone(msg_stanza);
    msg_clone.attr.xmlns = nil;
    msg_clone.attr.to = to_jid;

    local stanza_str = tostring(msg_clone);
    if #stanza_str > MAX_STANZA_SIZE then
        origin.send(st.error_reply(stanza, "modify", "not-acceptable", "Message stanza too large"));
        return true;
    end

    local record = {
        id = msg_id,
        to = jid_bare(to_jid),
        deliver_at = deliver_at,
        -- Extract from the original stanza: msg_clone has had its xmlns cleared,
        -- and get_child_text("body") matches the body's inherited namespace against
        -- the parent's attr.xmlns, which no longer matches after clearing.
        preview = extract_preview(msg_stanza),
        stanza = stanza_str,
    };
    if trigger then
        record.trigger = trigger;
    end

    items[msg_id] = record;
    local ok, err = store:set(username, next(items) and items or nil);
    if not ok then
        module:log("error", "Failed to save scheduled message for %s: %s", user_jid, tostring(err));
        origin.send(st.error_reply(stanza, "wait", "internal-server-error"));
        return true;
    end

    if trigger == "online" then
        add_waiter(record.to, user_jid, msg_id);
    else
        arm_timer(user_jid, msg_id, deliver_at);
    end

    module:log("info", "Scheduled message %s for %s: preview=%s", msg_id, user_jid,
        record.preview ~= "" and record.preview or "<empty>");

    local reply = st.reply(stanza):tag("schedule", { xmlns = req_xmlns, id = msg_id }):up();
    origin.send(reply);
    return true;
end
module:hook("iq-set/bare/" .. XMLNS .. ":schedule", handle_schedule);
module:hook("iq-set/bare/" .. XMLNS_LEGACY .. ":schedule", handle_schedule);

local function handle_cancel(event)
    local origin, stanza = event.origin, event.stanza;
    local user_jid, username = check_auth(event);
    if not user_jid then return true; end

    local cancel_el = get_child_either_ns(stanza, "cancel");
    local msg_id = cancel_el and cancel_el.attr.id;

    if not msg_id or msg_id == "" then
        origin.send(st.error_reply(stanza, "modify", "bad-request", "Missing id attribute"));
        return true;
    end

    local items = store:get(username) or {};
    local existing = items[msg_id];
    if not existing then
        origin.send(st.error_reply(stanza, "cancel", "item-not-found"));
        return true;
    end

    cancel_timer(user_jid, msg_id);
    if existing.trigger == "online" then
        remove_waiter(existing.to, user_jid, msg_id);
    end
    items[msg_id] = nil;
    store:set(username, next(items) and items or nil);

    origin.send(st.reply(stanza));
    return true;
end
module:hook("iq-set/bare/" .. XMLNS .. ":cancel", handle_cancel);
module:hook("iq-set/bare/" .. XMLNS_LEGACY .. ":cancel", handle_cancel);

-- 2. Обработка IQ GET: <query>
local function handle_query(event)
    local origin, stanza = event.origin, event.stanza;
    local user_jid, username = check_auth(event);
    if not user_jid then return true; end

    local query_el, req_xmlns = get_child_either_ns(stanza, "query");
    -- Опциональный фильтр по собеседнику: атрибут 'to' (новый экран),
    -- для обратной совместимости поддерживается и старый 'jid'
    local filter_to = query_el and (query_el.attr.to or query_el.attr.jid);
    if filter_to then
        filter_to = jid_bare(filter_to);
    end

    -- st.reply():tag() возвращает дочерний элемент (query), а не iq;
    -- отправлять клиенту нужно именно iq, поэтому держим их отдельно
    local reply = st.reply(stanza);
    -- version: клиент кэширует его и показывает на экране «Информация о сервере"
    local query = reply:tag("query", { xmlns = req_xmlns, version = MODULE_VERSION });
    local stored_items = store:get(username);
    local items = stored_items or {};

    local raw_count = 0;
    local kept = 0;
    local skipped = 0;
    -- Сортируем по времени доставки (ближайшие сверху)
    local sorted = {};
    for id, item in pairs(items) do
        raw_count = raw_count + 1;
        if type(item) == "table" and item.to and item.deliver_at then
            if not filter_to or jid_bare(item.to) == filter_to then
                table.insert(sorted, item);
                kept = kept + 1;
            end
        else
            skipped = skipped + 1;
            module:log("warn", "Scheduled message %s for %s has unexpected shape (%s), skipping",
                tostring(id), username, type(item));
        end
    end
    table.sort(sorted, function(a, b) return a.deliver_at < b.deliver_at; end);

    for _, item in ipairs(sorted) do
        local item_el = query:tag("item", {
            id = item.id,
            to = item.to,
            deliver_at = tostring(item.deliver_at),
            preview = item.preview or "",
        });
        if item.trigger == "online" then
            item_el.attr.trigger = "online";
        end
        -- Основной источник данных для клиента — полноценный вложенный <message>
        -- с текстом и медиа; атрибут preview оставлен для обратной совместимости
        local msg_el = build_embedded_message(item.stanza, item.preview);
        if msg_el then
            item_el:add_child(msg_el);
        else
            module:log("warn", "Could not embed message body for scheduled %s of %s",
                tostring(item.id), username);
        end
        item_el:up();
    end

    -- Диагностика: store_get=false при непустой очереди означал бы проблему
    -- чтения единой таблицы пользователя на бэкенде
    module:log("info", "Scheduled list query for %s: store_get=%s raw=%d kept=%d skipped=%d",
        username, tostring(stored_items ~= nil), raw_count, kept, skipped);

    origin.send(reply);
    return true;
end
module:hook("iq-get/bare/" .. XMLNS .. ":query", handle_query);
module:hook("iq-get/bare/" .. XMLNS_LEGACY .. ":query", handle_query);

-- Доставка задач с trigger="online": срабатывает на available-presence получателя
-- (у доступного presence нет атрибута type). Прочие типы presence игнорируем.
local function handle_presence(event)
    local stanza = event.stanza;
    if stanza.attr.type ~= nil then return; end -- интересует только доступный presence (available)
    local from_bare = jid_bare(stanza.attr.from);
    if not from_bare then return; end
    local waiters = online_waiters[from_bare];
    if not waiters then return; end
    -- Снимок id до доставки: deliver_message правит индекс online_waiters
    for user_jid, msg_ids in pairs(waiters) do
        local ids = {};
        for _, msg_id in ipairs(msg_ids) do
            table.insert(ids, msg_id);
        end
        for _, msg_id in ipairs(ids) do
            module:log("debug", "Recipient %s is online: delivering scheduled message %s", from_bare, msg_id);
            deliver_message(user_jid, msg_id);
        end
    end
    online_waiters[from_bare] = nil;
end
module:hook("presence/bare", handle_presence);
module:hook("presence/host", handle_presence);

-- Восстановление таймеров при загрузке/рестарте модуля
function module.load()
    if not store.users then
        module:log("warn", "Storage backend does not support listing users; timers will not be restored across restarts");
        return;
    end

    local restored = 0;
    for username in store:users() do
        local user_jid = username .. "@" .. module.host;
        local items = store:get(username);
        -- Пустые/битые записи пропускаем дёшево; при опустении очереди ключ
        -- удаляется целиком (см. store:set(...) в deliver_message), так что
        -- store:users() не копит пустых пользователей
        if items then
            for msg_id, item in pairs(items) do
                if type(item) == "table" then
                    if item.trigger == "online" then
                        -- Таймер не ставим: доставка по presence получателя
                        add_waiter(jid_bare(item.to), user_jid, msg_id);
                    elseif item.deliver_at then
                        arm_timer(user_jid, msg_id, item.deliver_at);
                        restored = restored + 1;
                    end
                end
            end
        end
    end
    if restored > 0 then
        module:log("info", "Restored %d scheduled message(s) for host %s", restored, module.host);
    end
end

-- Очистка таймеров при выгрузке модуля
-- (module:add_timer чистит их сам, но таблицу timers сбросим явно)
function module.unload()
    for user_jid, user_timers in pairs(timers) do
        for msg_id, timer in pairs(user_timers) do
            timer:stop();
        end
    end
    timers = {};
    online_waiters = {};
end