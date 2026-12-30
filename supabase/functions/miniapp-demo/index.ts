// Flash X demo mini app — server verification + TEST payment (PROPOSAL).
// Not deployed by track D. Coordinator: review, then deploy as Edge Function
// "miniapp-demo" on the Flash X Supabase project only, verify_jwt=false
// (the mini app page has no Supabase session; initData is the credential),
// and set demo-miniapp/config.js verifyUrl to its URL.
//
// Contracts implemented here (see ../REPORT.md):
//   POST {action:"verify", bot_username, init_data}
//     -> {ok:true, user:{id,username,first_name,is_premium,photo_url},
//         auth_date, balances:{stars, gram_nano}}
//   POST {action:"test_payment", bot_username, init_data,
//         currency:"stars"|"gram", amount, idempotency_key}
//     -> {ok:true, test:true, receipt_id, currency, amount,
//         balances:{stars, gram_nano}}   // balances UNCHANGED, read-only
//   Errors -> {ok:false, error:"<code>", error_ar:"<Fusha message>"}
//
// initData signing (track B miniapp_launch): the raw bot token does not
// exist server-side, only sha256(token) hex in bot_tokens.token_hash, so
//   secret = HMAC_SHA256(key="WebAppData", msg=token_hash_hex)
//   hash   = HMAC_SHA256(key=secret, msg=data_check_string)
// data_check_string = sorted "key=value" lines joined with "\n", hash excluded.
// This differs from Telegram (which uses the raw token); bot developers on
// Flash X must use sha256 hex of their token instead. Never log init_data,
// token_hash, or the service-role key.

const SUPABASE_URL = Deno.env.get("SUPABASE_URL")!;
const SERVICE_KEY = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!;
const DEMO_BOT_USERNAME = "flashxexamplebot";
const INIT_DATA_TTL_SECONDS = 86400;
const TEST_AMOUNTS: Record<string, number> = { stars: 1, gram: 10_000_000 };

const CORS = {
  "Access-Control-Allow-Origin": "https://flash.deltadev.me",
  "Access-Control-Allow-Headers": "content-type",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
};

function reply(status: number, body: unknown): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { ...CORS, "Content-Type": "application/json" },
  });
}
function fail(status: number, error: string, error_ar: string): Response {
  return reply(status, { ok: false, error, error_ar });
}

async function rest(path: string, init: RequestInit = {}): Promise<unknown> {
  const res = await fetch(`${SUPABASE_URL}/rest/v1/${path}`, {
    ...init,
    headers: {
      apikey: SERVICE_KEY,
      Authorization: `Bearer ${SERVICE_KEY}`,
      "Content-Type": "application/json",
      ...(init.headers ?? {}),
    },
  });
  const data = await res.json().catch(() => null);
  if (!res.ok) throw new Error(`rest_${res.status}`);
  return data;
}

async function hmac(key: Uint8Array, msg: string): Promise<Uint8Array> {
  const cryptoKey = await crypto.subtle.importKey(
    "raw", key, { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  return new Uint8Array(
    await crypto.subtle.sign("HMAC", cryptoKey, new TextEncoder().encode(msg)));
}
function hex(bytes: Uint8Array): string {
  return [...bytes].map((b) => b.toString(16).padStart(2, "0")).join("");
}
function timingSafeEqual(a: string, b: string): boolean {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

interface VerifiedUser {
  numericId: number;
  username: string;
  firstName: string;
  isPremium: boolean;
  photoUrl: string;
  authDate: number;
}

async function verifyInitData(
  botUsername: string,
  initData: string,
): Promise<VerifiedUser> {
  if (botUsername !== DEMO_BOT_USERNAME) throw new Error("bot_not_demo");
  const params = new URLSearchParams(initData);
  const hash = params.get("hash") ?? "";
  if (!/^[0-9a-f]{64}$/.test(hash)) throw new Error("init_data_invalid");
  params.delete("hash");
  const pairs: string[] = [];
  for (const [k, v] of params.entries()) pairs.push(`${k}=${v}`);
  pairs.sort();
  const dataCheckString = pairs.join("\n");

  const bots = await rest(
    `bots?username=eq.${encodeURIComponent(botUsername)}` +
    `&is_active=eq.true&deleted_at=is.null&select=id`) as { id: string }[];
  if (!bots.length) throw new Error("bot_not_found");
  const tokens = await rest(
    `bot_tokens?bot_id=eq.${bots[0].id}&select=token_hash`) as
    { token_hash: string }[];
  if (!tokens.length) throw new Error("bot_token_missing");

  const secret = await hmac(
    new TextEncoder().encode("WebAppData"), tokens[0].token_hash);
  const expected = hex(await hmac(secret, dataCheckString));
  if (!timingSafeEqual(expected, hash)) throw new Error("init_data_bad_hash");

  const authDate = Number(params.get("auth_date") ?? 0);
  const now = Math.floor(Date.now() / 1000);
  if (!authDate || now - authDate > INIT_DATA_TTL_SECONDS || authDate > now + 300) {
    throw new Error("init_data_expired");
  }
  const user = JSON.parse(params.get("user") ?? "{}");
  if (typeof user.id !== "number") throw new Error("init_data_invalid");
  return {
    numericId: user.id,
    username: String(user.username ?? ""),
    firstName: String(user.first_name ?? ""),
    isPremium: Boolean(user.is_premium),
    photoUrl: String(user.photo_url ?? ""),
    authDate,
  };
}

async function profileAndBalances(numericId: number) {
  const profiles = await rest(
    `profiles?numeric_id=eq.${numericId}&select=id,username,is_premium,avatar_url`) as
    { id: string; username: string | null; is_premium: boolean;
      avatar_url: string | null }[];
  if (!profiles.length) throw new Error("profile_not_found");
  const p = profiles[0];
  const stars = await rest(
    `stars_balances?user_id=eq.${p.id}&select=balance`) as { balance: number }[];
  const wallet = await rest(
    `wallet_accounts?user_id=eq.${p.id}&select=balance,frozen`) as
    { balance: number; frozen: boolean }[];
  return {
    profile: p,
    balances: {
      stars: stars.length ? Number(stars[0].balance) : 0,
      gram_nano: wallet.length ? Number(wallet[0].balance) : 0,
    },
    walletFrozen: wallet.length ? Boolean(wallet[0].frozen) : false,
  };
}

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") return new Response(null, { headers: CORS });
  if (req.method !== "POST") {
    return fail(405, "method_not_allowed", "طريقة الطلب غير مسموحة.");
  }
  let body: Record<string, unknown>;
  try {
    body = await req.json();
  } catch {
    return fail(400, "bad_json", "طلب غير صالح.");
  }
  const action = String(body.action ?? "");
  const botUsername = String(body.bot_username ?? "").toLowerCase();
  const initData = String(body.init_data ?? "");
  if (!initData || initData.length > 8192) {
    return fail(400, "init_data_invalid", "بيانات الدخول غير صالحة.");
  }

  let verified: VerifiedUser;
  try {
    verified = await verifyInitData(botUsername, initData);
  } catch (e) {
    const code = e instanceof Error ? e.message : "verify_failed";
    return fail(401, code, "تعذّر التحقق من هويتك من الخادم. أعد فتح المثال من البوت.");
  }

  try {
    const { profile, balances, walletFrozen } =
      await profileAndBalances(verified.numericId);
    const user = {
      id: verified.numericId,
      username: profile.username ?? verified.username,
      first_name: verified.firstName,
      is_premium: profile.is_premium,
      photo_url: profile.avatar_url ?? verified.photoUrl,
    };
    if (action === "verify") {
      return reply(200, { ok: true, user, auth_date: verified.authDate, balances });
    }
    if (action === "test_payment") {
      const currency = String(body.currency ?? "");
      const amount = Number(body.amount ?? 0);
      const idempotencyKey = String(body.idempotency_key ?? "");
      if (!(currency in TEST_AMOUNTS) || amount !== TEST_AMOUNTS[currency]) {
        return fail(400, "test_amount_invalid",
          "المبلغ التجريبي غير صالح؛ المثال يقبل مبلغًا تجريبيًا ثابتًا فقط.");
      }
      if (!/^[A-Za-z0-9-]{8,128}$/.test(idempotencyKey)) {
        return fail(400, "idempotency_key_invalid", "مفتاح منع التكرار غير صالح.");
      }
      if (currency === "gram" && walletFrozen) {
        return fail(403, "wallet_frozen", "محفظة GRAM مجمّدة؛ لا يمكن إتمام حتى الدفع التجريبي.");
      }
      // Read-only sufficiency check for realism; NO balance is debited.
      const available = currency === "stars" ? balances.stars : balances.gram_nano;
      if (available < amount) {
        return fail(402, "insufficient_balance_for_test",
          "رصيدك أقل من المبلغ التجريبي، لذلك رفض الخادم العملية كما يحدث في الدفع الحقيقي. لم يُخصم شيء.");
      }
      // Record the test receipt via RPC (see seed SQL proposal). The RPC is
      // idempotent on (user_id, idempotency_key) and never touches
      // stars_balances / wallet_accounts / ledgers.
      const receipt = await rest("rpc/miniapp_demo_test_payment", {
        method: "POST",
        body: JSON.stringify({
          p_user: profile.id,
          p_currency: currency,
          p_amount: amount,
          p_idempotency_key: idempotencyKey,
        }),
      }) as { receipt_id: string };
      const after = await profileAndBalances(verified.numericId);
      return reply(200, {
        ok: true,
        test: true,
        receipt_id: receipt.receipt_id,
        currency,
        amount,
        user,
        balances: after.balances, // must equal balances above
      });
    }
    return fail(400, "action_unknown", "إجراء غير معروف.");
  } catch (_e) {
    return fail(500, "server_error", "حدث خطأ في الخادم. حاول مرة أخرى.");
  }
});
