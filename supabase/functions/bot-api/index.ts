// Flash Bot API — Telegram Bot API-compatible subset on Naruto's server.
// URL shape:  POST /functions/v1/bot-api/bot<token>/<method>
// Methods: getMe, sendMessage, getUpdates (long-poll), setWebhook,
// deleteWebhook, getWebhookInfo, answerInlineQuery, answerCallbackQuery,
// getMyCommands, setMyCommands, deleteMyCommands, getChat, sendChatAction,
// editMessageText, deleteMessage, setChatMenuButton, getChatMenuButton,
// createInvoiceLink, refundStarPayment, verifyInitData (Flash extension:
// server-side initData verification for mini app backends).
// Auth: the bot token itself; only its sha256 exists in the DB
// (bot_api_auth RPC, service-role only). verify_jwt=false on deploy.
// Webhook delivery: retry queue in bot_updates; delivery is attempted on
// setWebhook and opportunistically on any Bot API call for that bot, plus
// POST /__deliver guarded by BOT_API_CRON_SECRET for a future cron/pg_net
// scheduler (no scheduler is configured yet — honest limit).
const SUPABASE_URL = Deno.env.get("SUPABASE_URL") ?? "";
const SERVICE_KEY = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY") ?? "";
const CRON_SECRET = Deno.env.get("BOT_API_CRON_SECRET") ?? "";

async function sha256Hex(text: string): Promise<string> {
  const buf = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  return [...new Uint8Array(buf)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

async function rest(path: string, method: string, body?: unknown,
                    prefer = "return=representation") {
  const res = await fetch(`${SUPABASE_URL}${path}`, {
    method,
    headers: {
      apikey: SERVICE_KEY,
      Authorization: `Bearer ${SERVICE_KEY}`,
      "Content-Type": "application/json",
      Prefer: prefer,
    },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const json = await res.json().catch(() => ({}));
  return { status: res.status, json };
}

function ok(result: unknown) {
  return Response.json({ ok: true, result });
}
function fail(code: number, description: string) {
  return Response.json({ ok: false, error_code: code, description }, { status: code });
}

type Bot = Record<string, any>;

function botUser(bot: Bot) {
  return {
    id: bot.numeric_id,
    is_bot: true,
    first_name: bot.display_name ?? "",
    username: bot.username,
    can_join_groups: !!bot.can_join_groups,
    can_read_all_group_messages: !!bot.can_read_all_group_messages,
    supports_inline_queries: !!bot.supports_inline,
  };
}

async function authBot(token: string): Promise<Bot | null> {
  if (!/^\d+:[0-9a-f]{64}$/.test(token)) return null;
  const hash = await sha256Hex(token);
  const { json } = await rest("/rest/v1/rpc/bot_api_auth", "POST", {
    p_token_hash: hash,
  });
  return json && typeof json === "object" && json.id ? json : null;
}

async function resolveChat(bot: Bot, chatId: unknown) {
  // Returns { chat } row or null. chat_id: @username, user numeric_id,
  // or chat numeric_id (group/channel the bot belongs to / its DM chat).
  const raw = String(chatId ?? "").trim();
  if (!raw) return null;
  if (raw.startsWith("@") || !/^-?\d+$/.test(raw)) {
    const username = raw.replace(/^@/, "").toLowerCase();
    const { json } = await rest(
      `/rest/v1/profiles?username=eq.${encodeURIComponent(username)}&select=*`, "GET");
    const user = Array.isArray(json) ? json[0] : null;
    return user ? dmChat(bot, user) : null;
  }
  const numeric = Math.abs(Number(raw));
  const { json: chats } = await rest(
    `/rest/v1/chats?numeric_id=eq.${numeric}&select=*`, "GET");
  const chat = Array.isArray(chats) ? chats[0] : null;
  if (chat && chat.bot_id === bot.id) return chat;
  if (chat && chat.type !== "direct") {
    // Original: a bot may only post where it was added. Before this
    // any bot token could post into ANY group/channel by numeric id.
    const { json: member } = await rest(
      `/rest/v1/bot_chat_members?bot_id=eq.${bot.id}` +
        `&chat_id=eq.${chat.id}&select=bot_id&limit=1`, "GET");
    return Array.isArray(member) && member.length > 0 ? chat : null;
  }
  const { json: users } = await rest(
    `/rest/v1/profiles?numeric_id=eq.${numeric}&select=*`, "GET");
  const user = Array.isArray(users) ? users[0] : null;
  return user ? dmChat(bot, user) : null;
}

async function dmChat(bot: Bot, user: Record<string, any>) {
  const { json: blocked } = await rest(
    `/rest/v1/bot_blocks?bot_id=eq.${bot.id}&user_id=eq.${user.id}` +
      "&select=bot_id&limit=1", "GET");
  if (Array.isArray(blocked) && blocked.length > 0) return null;
  const { json: existing } = await rest(
    `/rest/v1/chats?bot_id=eq.${bot.id}&type=eq.direct&owner_id=eq.${user.id}&select=*`,
    "GET");
  if (Array.isArray(existing) && existing[0]) return existing[0];
  const { json: created } = await rest("/rest/v1/chats", "POST", {
    type: "direct", title: bot.display_name, owner_id: user.id, bot_id: bot.id,
  });
  const chat = Array.isArray(created) ? created[0] : null;
  if (!chat) return null;
  await rest("/rest/v1/chat_members", "POST", {
    chat_id: chat.id, user_id: user.id, role: "member",
  });
  return chat;
}

function messageObject(bot: Bot, chat: Record<string, any>, msg: Record<string, any>) {
  return {
    message_id: msg.seq ?? Math.abs(hashCode(msg.id)),
    message_uuid: msg.id,
    from: botUser(bot),
    chat: {
      id: chat.numeric_id,
      type: chat.type === "direct" ? "private" : chat.type === "channel" ? "channel" : "supergroup",
      title: chat.title ?? undefined,
      username: chat.username ?? undefined,
    },
    date: Math.floor(new Date(msg.created_at).getTime() / 1000),
    // Forum topic id = root service seq (v45); 1 is General.
    message_thread_id: msg.topic_seq && msg.topic_seq !== 1
      ? msg.topic_seq
      : undefined,
    is_topic_message: !!(msg.topic_seq && msg.topic_seq !== 1),
    text: msg.text ?? undefined,
    reply_markup: msg.media?.reply_markup ?? undefined,
  };
}

function hashCode(s: string): number {
  let h = 0;
  for (let i = 0; i < s.length; i++) h = (Math.imul(31, h) + s.charCodeAt(i)) | 0;
  return h;
}

function webhookUrlAllowed(url: string): boolean {
  try {
    const u = new URL(url);
    if (u.protocol !== "https:") return false;
    const host = u.hostname.toLowerCase();
    if (host === "localhost" || host.endsWith(".local") || host.endsWith(".internal")) return false;
    if (/^(10\.|127\.|192\.168\.|169\.254\.|172\.(1[6-9]|2\d|3[01])\.)/.test(host)) return false;
    if (host === "::1" || host.startsWith("fe80:") || host.startsWith("fc") || host.startsWith("fd")) return false;
    return true;
  } catch {
    return false;
  }
}

// Deliver due webhook updates for one bot (retry queue with backoff).
async function deliverWebhook(bot: Bot): Promise<number> {
  if (!bot.webhook_url) return 0;
  const { json: due } = await rest(
    `/rest/v1/bot_updates?bot_id=eq.${bot.id}&status=eq.pending` +
      `&next_retry_at=lte.${new Date().toISOString()}&order=id.asc&limit=20&select=*`,
    "GET");
  if (!Array.isArray(due) || due.length === 0) return 0;
  const { json: secrets } = await rest(
    `/rest/v1/bot_webhook_secrets?bot_id=eq.${bot.id}&select=secret`, "GET");
  const secret = Array.isArray(secrets) ? secrets[0]?.secret : null;
  let delivered = 0;
  for (const row of due) {
    const update = { update_id: row.id, ...row.update };
    let error = "";
    try {
      const res = await fetch(bot.webhook_url, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          ...(secret ? { "X-Telegram-Bot-Api-Secret-Token": secret } : {}),
        },
        body: JSON.stringify(update),
        signal: AbortSignal.timeout(10000),
      });
      if (!res.ok) error = `HTTP ${res.status}`;
      await res.text().catch(() => "");
    } catch (e) {
      error = String(e).slice(0, 300);
    }
    if (!error) {
      delivered++;
      await rest(`/rest/v1/bot_updates?id=eq.${row.id}`, "PATCH", {
        status: "delivered", delivered_at: new Date().toISOString(),
        attempts: row.attempts + 1, last_error: null,
      });
    } else {
      const attempts = row.attempts + 1;
      const backoff = Math.min(2 ** attempts, 300);
      await rest(`/rest/v1/bot_updates?id=eq.${row.id}`, "PATCH", {
        status: attempts >= 10 ? "failed" : "pending",
        attempts, last_error: error,
        next_retry_at: new Date(Date.now() + backoff * 1000).toISOString(),
      });
      await rest(`/rest/v1/bots?id=eq.${bot.id}`, "PATCH", {
        webhook_last_error: error,
        webhook_last_error_at: new Date().toISOString(),
      });
      break; // preserve order; retry later
    }
  }
  return delivered;
}


// ---- mini apps: menu button shapes ----
// Stored bots.menu_button (BotFather shape):
//   {"type":"default"} | {"type":"commands"} |
//   {"type":"web_app","text":"...","url":"https://..."}
// Bot API shape returned/accepted here:
//   {"type":"web_app","text":"...","web_app":{"url":"https://..."}}
function normalizeMenuButton(raw: any) {
  const type = raw?.type ?? "default";
  if (type === "commands") return { type: "commands" };
  if (type === "web_app") {
    return {
      type: "web_app",
      text: raw?.text || "Menu",
      web_app: { url: raw?.web_app?.url ?? raw?.url ?? "" },
    };
  }
  return { type: "default" };
}
function storedMenuButton(apiShape: any) {
  const n: any = normalizeMenuButton(apiShape);
  if (n.type === "web_app") {
    return { type: "web_app", text: n.text, url: n.web_app.url };
  }
  return n;
}
async function hmacHex(key: ArrayBuffer | Uint8Array, msg: string) {
  const cryptoKey = await crypto.subtle.importKey(
    "raw", key, { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  const sig = await crypto.subtle.sign(
    "HMAC", cryptoKey, new TextEncoder().encode(msg));
  return [...new Uint8Array(sig)]
    .map((b) => b.toString(16).padStart(2, "0")).join("");
}

Deno.serve(async (req) => {
  const url = new URL(req.url);
  const parts = url.pathname.split("/").filter(Boolean);
  // .../bot-api/bot<token>/<method>  or  .../bot-api/__deliver
  const tail = parts.slice(parts.indexOf("bot-api") + 1);

  if (tail[0] === "__deliver") {
    if (!CRON_SECRET || req.headers.get("x-flash-cron-secret") !== CRON_SECRET) {
      return fail(403, "Forbidden");
    }
    const { json: bots } = await rest(
      "/rest/v1/bots?webhook_url=not.is.null&is_active=eq.true&deleted_at=is.null&select=*",
      "GET");
    let total = 0;
    for (const bot of Array.isArray(bots) ? bots : []) {
      total += await deliverWebhook(bot);
    }
    return ok({ delivered: total });
  }

  const tokenPart = tail[0] ?? "";
  const method = tail[1] ?? "";
  if (!tokenPart.startsWith("bot") || !method) return fail(404, "Not Found");
  const bot = await authBot(tokenPart.slice(3));
  if (!bot) return fail(401, "Unauthorized");

  const params: Record<string, any> = {};
  for (const [k, v] of url.searchParams) params[k] = v;
  if (req.method === "POST") {
    const body = await req.json().catch(() => ({}));
    Object.assign(params, body);
  }

  // Opportunistic webhook delivery for this bot (retry queue drain).
  if (bot.webhook_url && method !== "getUpdates") {
    // @ts-ignore EdgeRuntime is provided by Supabase
    globalThis.EdgeRuntime?.waitUntil?.(deliverWebhook(bot).catch(() => 0));
  }

  switch (method) {
    case "getMe": {
      const { json } = await rest(
        `/rest/v1/bot_apps?bot_id=eq.${bot.id}&is_main=eq.true` +
          "&is_enabled=eq.true&select=id&limit=1", "GET");
      return ok({
        ...botUser(bot),
        has_main_web_app: Array.isArray(json) && json.length > 0,
      });
    }

    case "getMyCommands":
      return ok(Array.isArray(bot.commands) ? bot.commands : []);

    case "setMyCommands": {
      const commands = Array.isArray(params.commands) ? params.commands : null;
      if (!commands) return fail(400, "Bad Request: commands not specified");
      for (const c of commands) {
        if (!/^[a-z0-9_]{1,32}$/.test(c?.command ?? "") || !c?.description) {
          return fail(400, "Bad Request: invalid command");
        }
      }
      const text = commands.map((c: any) => `${c.command} - ${c.description}`).join("\n");
      await rest(`/rest/v1/bots?id=eq.${bot.id}`, "PATCH", {
        commands, commands_text: text,
      });
      return ok(true);
    }

    case "deleteMyCommands":
      await rest(`/rest/v1/bots?id=eq.${bot.id}`, "PATCH", {
        commands: [], commands_text: "",
      });
      return ok(true);

    case "getBusinessConnection": {
      const connectionId = String(params.business_connection_id ?? "");
      if (!connectionId) {
        return fail(400, "Bad Request: business_connection_id not specified");
      }
      const { json: rows } = await rest(
        "/rest/v1/user_settings?select=user_id,business", "GET");
      for (const row of Array.isArray(rows) ? rows : []) {
        const bots = row.business?.connected_bots ?? [];
        const cfg = bots.find((b: any) =>
          b.bot_id === bot.id &&
          (b.connection_id ?? `${row.user_id}:${bot.id}`) === connectionId);
        if (cfg) {
          const { json: owners } = await rest(
            `/rest/v1/profiles?id=eq.${row.user_id}` +
              "&select=numeric_id,first_name,display_name,username",
            "GET");
          const owner = Array.isArray(owners) ? owners[0] : null;
          return ok({
            id: connectionId,
            user: {
              id: owner?.numeric_id,
              is_bot: false,
              first_name: owner?.first_name ?? owner?.display_name ?? "",
              username: owner?.username ?? undefined,
            },
            user_chat_id: owner?.numeric_id,
            date: cfg.date ?? 0,
            rights: cfg.rights ?? { reply: cfg.can_reply !== false },
            is_enabled: true,
          });
        }
      }
      return fail(400, "Bad Request: business connection not found");
    }

    case "sendMessage": {
      const text = String(params.text ?? "");
      if (!text) return fail(400, "Bad Request: message text is empty");
      if (text.length > 4096) return fail(400, "Bad Request: message is too long");
      // Business bot replying on behalf of the Premium owner: the
      // server RPC enforces connection, reply right, recipients,
      // paused peers and Premium; chat_id is the customer's id.
      if (params.business_connection_id) {
        const { status, json } = await rest(
          "/rest/v1/rpc/flash_business_bot_send", "POST", {
            p_bot: bot.id,
            p_connection_id: String(params.business_connection_id),
            p_chat_numeric: Number(params.chat_id ?? 0),
            p_text: text,
          });
        if (status >= 300 || !json?.message_uuid) {
          const detail = String(json?.message ?? "send failed");
          return fail(400, `Bad Request: ${detail}`);
        }
        await rest(`/rest/v1/bots?id=eq.${bot.id}`, "PATCH", {
          last_used_at: new Date().toISOString(),
        });
        return ok({
          message_id: json.message_id,
          message_uuid: json.message_uuid,
          business_connection_id: String(params.business_connection_id),
          chat: { id: Number(params.chat_id), type: "private" },
          date: json.date,
          text: json.text,
        });
      }
      const chat = await resolveChat(bot, params.chat_id);
      if (!chat) return fail(400, "Bad Request: chat not found");
      // message_thread_id (forum topic root seq) / reply_parameters:
      // resolve to the topic root message so the v45 trigger threads
      // the bot message into that topic, not General.
      const row: Record<string, any> = {
        chat_id: chat.id, sender_bot_id: bot.id, text, kind: "text",
      };
      // Inline/reply keyboards: the client already renders
      // media.reply_markup (BotFather shape) and callback taps
      // return via getBotCallbackAnswer; Bot API used to drop it,
      // so web_app/callback/url buttons never appeared.
      if (params.reply_markup && typeof params.reply_markup === "object") {
        row.media = { reply_markup: params.reply_markup };
      }
      if (Array.isArray(params.entities)) row.entities = params.entities;
      if (params.disable_notification) row.silent = true;
      const replyToSeq = Number(
        params.reply_parameters?.message_id ?? params.reply_to_message_id ?? 0);
      if (replyToSeq > 0) {
        const { json: target } = await rest(
          `/rest/v1/messages?chat_id=eq.${chat.id}&seq=eq.${replyToSeq}` +
            "&select=id&limit=1", "GET");
        const t = Array.isArray(target) ? target[0] : null;
        if (!t) return fail(400, "Bad Request: message to be replied not found");
        row.reply_to_id = t.id;
      }
      const threadId = Number(params.message_thread_id ?? 0);
      if (threadId > 1) {
        const { json: topics } = await rest(
          `/rest/v1/forum_topics?chat_id=eq.${chat.id}` +
            `&root_seq=eq.${threadId}&select=root_message_id`,
          "GET",
        );
        const topic = Array.isArray(topics) ? topics[0] : null;
        if (!topic?.root_message_id) {
          return fail(400, "Bad Request: message thread not found");
        }
        row.thread_root_id = topic.root_message_id;
        row.reply_to_id = topic.root_message_id;
      }
      const { status, json } = await rest("/rest/v1/messages", "POST", row);
      const msg = Array.isArray(json) ? json[0] : null;
      if (status >= 300 || !msg) return fail(500, "Internal Server Error: send failed");
      await rest(`/rest/v1/bots?id=eq.${bot.id}`, "PATCH", {
        last_used_at: new Date().toISOString(),
      });
      return ok(messageObject(bot, chat, msg));
    }

    case "editMessageText": {
      const uuid = params.message_uuid;
      if (!uuid || !params.text) {
        return fail(400, "Bad Request: message_uuid and text required on this server");
      }
      const { json } = await rest(
        `/rest/v1/messages?id=eq.${uuid}&sender_bot_id=eq.${bot.id}`, "PATCH",
        { text: String(params.text), edited_at: new Date().toISOString() });
      const msg = Array.isArray(json) ? json[0] : null;
      if (!msg) return fail(400, "Bad Request: message not found");
      const chat = await resolveChat(bot, params.chat_id);
      return ok(chat ? messageObject(bot, chat, msg) : true);
    }

    case "deleteMessage": {
      const uuid = params.message_uuid;
      if (!uuid) return fail(400, "Bad Request: message_uuid required on this server");
      await rest(`/rest/v1/messages?id=eq.${uuid}&sender_bot_id=eq.${bot.id}`, "PATCH", {
        deleted_at: new Date().toISOString(),
      });
      return ok(true);
    }

    case "getChat": {
      const chat = await resolveChat(bot, params.chat_id);
      if (!chat) return fail(400, "Bad Request: chat not found");
      return ok({
        id: chat.numeric_id,
        type: chat.type === "direct" ? "private" : chat.type,
        title: chat.title ?? undefined,
        username: chat.username ?? undefined,
        description: chat.description ?? undefined,
      });
    }

    case "sendChatAction":
      return ok(true);

    case "getUpdates": {
      if (bot.webhook_url) {
        return fail(409, "Conflict: can't use getUpdates method while webhook is active");
      }
      const offset = Number(params.offset ?? 0);
      const limit = Math.min(Math.max(Number(params.limit ?? 100), 1), 100);
      const timeout = Math.min(Math.max(Number(params.timeout ?? 0), 0), 25);
      if (offset > 0) {
        await rest(
          `/rest/v1/bot_updates?bot_id=eq.${bot.id}&id=lt.${offset}&status=eq.pending`,
          "PATCH", { status: "delivered", delivered_at: new Date().toISOString() });
      }
      const deadline = Date.now() + timeout * 1000;
      for (;;) {
        const { json } = await rest(
          `/rest/v1/bot_updates?bot_id=eq.${bot.id}&status=eq.pending` +
            (offset > 0 ? `&id=gte.${offset}` : "") +
            `&order=id.asc&limit=${limit}&select=id,update`,
          "GET");
        const rows = Array.isArray(json) ? json : [];
        if (rows.length > 0 || Date.now() >= deadline) {
          return ok(rows.map((r: any) => ({ update_id: r.id, ...r.update })));
        }
        await new Promise((r) => setTimeout(r, 1000));
      }
    }

    case "setWebhook": {
      const hook = String(params.url ?? "");
      if (!hook) return fail(400, "Bad Request: url not specified");
      if (!webhookUrlAllowed(hook)) {
        return fail(400, "Bad Request: webhook url must be public https");
      }
      const maxConn = Math.min(Math.max(Number(params.max_connections ?? 40), 1), 100);
      await rest(`/rest/v1/bots?id=eq.${bot.id}`, "PATCH", {
        webhook_url: hook,
        webhook_max_connections: maxConn,
        webhook_allowed_updates: params.allowed_updates ?? null,
        webhook_last_error: null, webhook_last_error_at: null,
      });
      if (params.secret_token) {
        await rest("/rest/v1/bot_webhook_secrets?on_conflict=bot_id", "POST", {
          bot_id: bot.id, secret: String(params.secret_token),
          updated_at: new Date().toISOString(),
        });
      } else {
        await rest(`/rest/v1/bot_webhook_secrets?bot_id=eq.${bot.id}`, "DELETE");
      }
      if (params.drop_pending_updates) {
        await rest(
          `/rest/v1/bot_updates?bot_id=eq.${bot.id}&status=eq.pending`, "PATCH",
          { status: "dropped" });
      }
      bot.webhook_url = hook;
      // @ts-ignore EdgeRuntime is provided by Supabase
      globalThis.EdgeRuntime?.waitUntil?.(deliverWebhook(bot).catch(() => 0));
      return ok(true);
    }

    case "deleteWebhook": {
      await rest(`/rest/v1/bots?id=eq.${bot.id}`, "PATCH", { webhook_url: null });
      await rest(`/rest/v1/bot_webhook_secrets?bot_id=eq.${bot.id}`, "DELETE");
      if (params.drop_pending_updates) {
        await rest(
          `/rest/v1/bot_updates?bot_id=eq.${bot.id}&status=eq.pending`, "PATCH",
          { status: "dropped" });
      }
      return ok(true);
    }

    case "getWebhookInfo": {
      const { json } = await rest(
        `/rest/v1/bot_updates?bot_id=eq.${bot.id}&status=eq.pending&select=id`, "GET");
      return ok({
        url: bot.webhook_url ?? "",
        has_custom_certificate: false,
        pending_update_count: Array.isArray(json) ? json.length : 0,
        last_error_date: bot.webhook_last_error_at
          ? Math.floor(new Date(bot.webhook_last_error_at).getTime() / 1000)
          : undefined,
        last_error_message: bot.webhook_last_error ?? undefined,
        max_connections: bot.webhook_max_connections ?? 40,
        allowed_updates: bot.webhook_allowed_updates ?? undefined,
      });
    }

    case "answerInlineQuery": {
      const qid = String(params.inline_query_id ?? "");
      if (!qid) return fail(400, "Bad Request: inline_query_id not specified");
      const { status } = await rest(
        "/rest/v1/bot_inline_results?on_conflict=query_id", "POST", {
          query_id: qid, bot_id: bot.id,
          results: Array.isArray(params.results) ? params.results : [],
          cache_time: Number(params.cache_time ?? 300),
          is_personal: !!params.is_personal,
        });
      if (status >= 300) return fail(500, "Internal Server Error: answer failed");
      return ok(true);
    }


    case "setChatMenuButton": {
      const menuButton = params.menu_button ?? { type: "default" };
      const normalized: any = normalizeMenuButton(menuButton);
      if (normalized.type === "web_app") {
        if (!webhookUrlAllowed(normalized.web_app.url)) {
          return fail(400, "Bad Request: menu button URL must be a public https URL");
        }
        if (!normalized.text || normalized.text.length > 64) {
          return fail(400, "Bad Request: menu button text must be 1-64 characters");
        }
      }
      const chatId = params.chat_id;
      if (chatId === undefined || chatId === null || chatId === "") {
        // Bot-wide default menu button.
        const { status } = await rest(`/rest/v1/bots?id=eq.${bot.id}`, "PATCH", {
          menu_button: storedMenuButton(menuButton),
        });
        if (status >= 300) return fail(500, "Internal Server Error: menu button update failed");
        return ok(true);
      }
      // Per-user override (private chat only, like Telegram).
      const chat = await resolveChat(bot, chatId);
      const userId = chat?.owner_id;
      if (!userId) return fail(400, "Bad Request: chat not found");
      const { status } = await rest(
        "/rest/v1/bot_menu_buttons?on_conflict=bot_id,user_id", "POST", {
          bot_id: bot.id, user_id: userId,
          menu_button: storedMenuButton(menuButton),
          updated_at: new Date().toISOString(),
        }, "resolution=merge-duplicates,return=representation");
      if (status >= 300) return fail(500, "Internal Server Error: menu button update failed");
      return ok(true);
    }

    case "getChatMenuButton": {
      const chatId = params.chat_id;
      if (chatId !== undefined && chatId !== null && chatId !== "") {
        const chat = await resolveChat(bot, chatId);
        if (chat?.owner_id) {
          const { json } = await rest(
            `/rest/v1/bot_menu_buttons?bot_id=eq.${bot.id}` +
              `&user_id=eq.${chat.owner_id}&select=menu_button`, "GET");
          const row = Array.isArray(json) ? json[0] : null;
          if (row) return ok(normalizeMenuButton(row.menu_button));
        }
      }
      return ok(normalizeMenuButton(bot.menu_button));
    }

    case "createInvoiceLink": {
      // Stars (XTR) and GRAM wallet invoices for mini apps. The link
      // opens the original invoice sheet in Flash X; payment itself is
      // settled only by the miniapp_invoice_pay RPC (server-verified).
      const currency = String(params.currency ?? "");
      if (currency !== "XTR" && currency !== "GRAM") {
        return fail(400, "Bad Request: currency must be XTR (Stars) or GRAM on this server");
      }
      const prices = Array.isArray(params.prices) ? params.prices : [];
      const amount = prices.reduce(
        (sum: number, x: any) => sum + Number(x?.amount ?? 0), 0);
      if (!Number.isInteger(amount) || amount <= 0) {
        return fail(400, "Bad Request: prices must sum to a positive integer amount");
      }
      if (!params.title || !params.payload) {
        return fail(400, "Bad Request: title and payload are required");
      }
      const { status, json } = await rest("/rest/v1/miniapp_invoices", "POST", {
        bot_id: bot.id,
        title: String(params.title).slice(0, 128),
        description: String(params.description ?? "").slice(0, 512),
        payload: String(params.payload).slice(0, 512),
        currency, amount,
      });
      const invoice = Array.isArray(json) ? json[0] : null;
      if (status >= 300 || !invoice) {
        return fail(500, "Internal Server Error: invoice creation failed");
      }
      return ok(`flashx://miniapp-invoice/${invoice.id}`);
    }

    case "refundStarPayment": {
      // Accepts our charge_id (telegram_payment_charge_id from
      // successful_payment). Reverses Stars or GRAM on the server.
      const chargeId = String(params.telegram_payment_charge_id ?? "");
      if (!chargeId) {
        return fail(400, "Bad Request: telegram_payment_charge_id is required");
      }
      const { json } = await rest(
        `/rest/v1/miniapp_invoices?bot_id=eq.${bot.id}` +
          `&charge_id=eq.${encodeURIComponent(chargeId)}&select=id`, "GET");
      const invoice = Array.isArray(json) ? json[0] : null;
      if (!invoice) return fail(400, "Bad Request: payment not found");
      const { status, json: result } = await rest(
        "/rest/v1/rpc/miniapp_invoice_refund_internal", "POST",
        { p_invoice: invoice.id });
      if (status >= 300) {
        return fail(400, `Bad Request: ${result?.message ?? "refund failed"}`);
      }
      return ok(true);
    }

    case "verifyInitData": {
      // Flash extension for mini app backends: verify initData issued
      // by miniapp_launch. Secret derivation matches the RPC:
      // secret = HMAC_SHA256(key="WebAppData", msg=sha256_hex(token)).
      const initData = String(params.init_data ?? "");
      if (!initData) return fail(400, "Bad Request: init_data is required");
      const fields = new URLSearchParams(initData);
      const givenHash = fields.get("hash") ?? "";
      fields.delete("hash");
      const pairs = [...fields.entries()]
        .sort(([a], [b]) => (a < b ? -1 : 1))
        .map(([k, v]) => `${k}=${v}`).join("\n");
      const tokenHash = await sha256Hex(tokenPart.slice(3));
      const secretHex = await hmacHex(
        new TextEncoder().encode("WebAppData"), tokenHash);
      const secretBytes = new Uint8Array(
        secretHex.match(/.{2}/g)!.map((h) => parseInt(h, 16)));
      const expected = await hmacHex(secretBytes, pairs);
      const authDate = Number(fields.get("auth_date") ?? 0);
      const ttl = Number(params.max_age_seconds ?? 86400);
      const fresh = authDate > 0 &&
        Math.floor(Date.now() / 1000) - authDate <= ttl;
      let user: any = null;
      try { user = JSON.parse(fields.get("user") ?? "null"); } catch { /* invalid */ }
      return ok({
        valid: expected === givenHash && fresh && !!user,
        fresh,
        auth_date: authDate || null,
        user: expected === givenHash ? user : null,
        start_param: fields.get("start_param"),
        query_id: fields.get("query_id"),
      });
    }

    case "getChatMemberCount": {
      const chat = await resolveChat(bot, params.chat_id);
      if (!chat) return fail(400, "Bad Request: chat not found");
      const { json } = await rest(
        `/rest/v1/chat_members?chat_id=eq.${chat.id}&select=user_id`, "GET");
      return ok(Array.isArray(json) ? json.length : 0);
    }

    case "getChatMember": {
      const chat = await resolveChat(bot, params.chat_id);
      if (!chat) return fail(400, "Bad Request: chat not found");
      const { json: users } = await rest(
        `/rest/v1/profiles?numeric_id=eq.${Math.abs(Number(params.user_id ?? 0))}` +
          "&select=id,numeric_id,display_name,username", "GET");
      const user = Array.isArray(users) ? users[0] : null;
      if (!user) return fail(400, "Bad Request: user not found");
      const { json: members } = await rest(
        `/rest/v1/chat_members?chat_id=eq.${chat.id}&user_id=eq.${user.id}` +
          "&select=role&limit=1", "GET");
      const member = Array.isArray(members) ? members[0] : null;
      const status = !member ? "left"
        : member.role === "owner" ? "creator"
        : member.role === "admin" ? "administrator"
        : member.role === "banned" ? "kicked" : "member";
      return ok({
        status,
        user: { id: user.numeric_id, is_bot: false,
          first_name: user.display_name ?? "",
          username: user.username ?? undefined },
      });
    }

    case "answerCallbackQuery":
      return ok(true);

    default:
      return fail(404, `Not Found: method ${method} is not supported on this server yet`);
  }
});


