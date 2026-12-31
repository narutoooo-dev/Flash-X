// Exchange a verified phone session (bot, or anonymous-number
// code delivered to the owner's Flash Messenger chat) for a Supabase session.
// Called by the app after check_phone_verification returns "verified".
// Body: { session_id, code }. Service-role only logic inside.
//
// Idempotent until the verification session expires: if the response is
// lost/truncated on the wire after the server consumed the session (the
// 2026-12-20 17:48 EET device FLASH_ERROR: server sign-in succeeded,
// app never received it), the app retries the same exchange and gets a
// fresh session instead of not_verified. The code + verified status +
// short expiry remain the credential.
const SUPABASE_URL = Deno.env.get("SUPABASE_URL") ?? "";
const SERVICE_KEY = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY") ?? "";
const ANON_KEY = Deno.env.get("SUPABASE_ANON_KEY") ?? "";
async function sha256Hex(text) {
  const buf = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  return [
    ...new Uint8Array(buf)
  ].map((b)=>b.toString(16).padStart(2, "0")).join("");
}
async function rest(path, method, body, key = SERVICE_KEY) {
  const res = await fetch(`${SUPABASE_URL}${path}`, {
    method,
    headers: {
      apikey: key,
      Authorization: `Bearer ${key}`,
      "Content-Type": "application/json",
      Prefer: "return=representation"
    },
    body: body === undefined ? undefined : JSON.stringify(body)
  });
  const json = await res.json().catch(()=>({}));
  return {
    status: res.status,
    json
  };
}
async function findIdentity(phoneHash) {
  const { json } = await rest(`/rest/v1/phone_identities?phone_hash=eq.${phoneHash}&select=user_id`, "GET");
  return Array.isArray(json) && json[0]?.user_id ? json[0].user_id : null;
}
async function findAuthUserByEmail(email) {
  for(let page = 1; page <= 10; page++){
    const { json } = await rest(`/auth/v1/admin/users?page=${page}&per_page=200`, "GET");
    const users = Array.isArray(json?.users) ? json.users : [];
    const hit = users.find((u)=>u.email === email);
    if (hit?.id) return hit.id;
    if (users.length < 200) break;
  }
  return null;
}
Deno.serve(async (req)=>{
  const { session_id, code } = await req.json().catch(()=>({}));
  if (!session_id || !code) return Response.json({
    error: "bad_request"
  }, {
    status: 400
  });
  const { json: rows } = await rest(`/rest/v1/phone_verification_sessions?id=eq.${session_id}&select=*`, "GET");
  const session = Array.isArray(rows) ? rows[0] : null;
  if (!session || session.status !== "verified" || session.code_hash !== await sha256Hex(String(code)) || new Date(session.expires_at).getTime() < Date.now()) {
    return Response.json({
      error: "not_verified"
    }, {
      status: 403
    });
  }
  // Find or create the account for this verified phone hash.
  // Anonymous (+888) login: the session was verified by the code
  // delivered to the number owner's Flash Messenger chat, and the
  // account is that owner (session.user_id), not a new account
  // keyed by the collectible number.
  const isAnonymous = session.channel === "flash_messenger";
  let userId = isAnonymous ? session.user_id : await findIdentity(session.phone_hash);
  // Two-Step Verification gate: an existing account with a 2SV password
  // gets NO session from phone verification alone. The app answers
  // session_password_needed with the original login password screen;
  // auth.checkPassword verifies the SRP proof server-side
  // (flash_2sv_check_login) and stamps two_step_passed_at on THIS
  // phone session, then the app retries this exchange. Nothing is
  // consumed or rotated before the proof, and already signed-in
  // sessions on other devices are untouched.
  if (userId) {
    const { json: tsRows } = await rest(`/rest/v1/two_step_passwords?user_id=eq.${userId}&select=user_id`, "GET");
    const hasTwoStep = Array.isArray(tsRows) && tsRows.length > 0;
    const passedAt = session.two_step_passed_at ? new Date(session.two_step_passed_at).getTime() : 0;
    const proofFresh = passedAt > 0 && Date.now() - passedAt < 10 * 60 * 1000;
    if (hasTwoStep && !proofFresh) {
      return Response.json({
        error: "session_password_needed"
      }, {
        status: 403
      });
    }
  }
  let email = `phone-${session.phone_hash.slice(0, 32)}@phone.flashmessenger.app`;
  if (isAnonymous) {
    if (!userId) {
      return Response.json({
        error: "not_verified"
      }, {
        status: 403
      });
    }
    const { json: authUser } = await rest(`/auth/v1/admin/users/${userId}`, "GET");
    if (!authUser?.email) {
      return Response.json({
        error: "session_failed"
      }, {
        status: 500
      });
    }
    email = authUser.email;
  }
  const password = crypto.randomUUID() + crypto.randomUUID();
  if (!userId) {
    const created = await rest("/auth/v1/admin/users", "POST", {
      email,
      password,
      email_confirm: true
    });
    userId = created.json?.id ?? null;
    if (!userId) {
      // Auth user may already exist (earlier partial attempt): recover it
      // instead of failing the whole login.
      userId = await findAuthUserByEmail(email);
      if (!userId) return Response.json({
        error: "create_failed"
      }, {
        status: 500
      });
      const rotated = await rest(`/auth/v1/admin/users/${userId}`, "PUT", {
        password
      });
      if (rotated.status >= 300) {
        return Response.json({
          error: "rotate_failed"
        }, {
          status: 500
        });
      }
    }
    const profile = await rest("/rest/v1/profiles", "POST", {
      id: userId,
      display_name: ""
    });
    if (profile.status >= 300 && profile.status !== 409) {
      return Response.json({
        error: "profile_failed"
      }, {
        status: 500
      });
    }
    const identity = await rest("/rest/v1/phone_identities", "POST", {
      user_id: userId,
      phone_hash: session.phone_hash
    });
    if (identity.status >= 300 && !await findIdentity(session.phone_hash)) {
      return Response.json({
        error: "identity_failed"
      }, {
        status: 500
      });
    }
  } else {
    // Rotate password and sign in server-side to mint a session.
    const rotated = await rest(`/auth/v1/admin/users/${userId}`, "PUT", {
      password
    });
    if (rotated.status >= 300) {
      return Response.json({
        error: "rotate_failed"
      }, {
        status: 500
      });
    }
  }
  await rest(`/rest/v1/phone_verification_sessions?id=eq.${session_id}`, "PATCH", {
    consumed_at: session.consumed_at ?? new Date().toISOString(),
    user_id: userId
  });
  let signIn = await rest("/auth/v1/token?grant_type=password", "POST", {
    email,
    password
  }, ANON_KEY);
  if (!signIn.json?.access_token) {
    signIn = await rest("/auth/v1/token?grant_type=password", "POST", {
      email,
      password
    }, ANON_KEY);
  }
  if (!signIn.json?.access_token) {
    return Response.json({
      error: "session_failed"
    }, {
      status: 500
    });
  }
  // Minimal payload: only what the app consumes. Smaller response, less
  // chance of a truncated read on a poor connection.
  return Response.json({
    access_token: signIn.json.access_token,
    refresh_token: signIn.json.refresh_token,
    user: {
      id: signIn.json.user?.id ?? userId
    }
  });
});
