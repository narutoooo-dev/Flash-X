package org.telegram.messenger.flash;

import org.telegram.tlgen.*;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.TLEnumObject;

/**
 * Two-Step Verification behind the ORIGINAL screens only
 * (TwoStepVerificationActivity / Setup / LoginActivity password page).
 *
 * Root cause of the 2026-12-27 device failure: account.getPassword
 * answered has_password=false with no new_algo/current_algo/srp_B and
 * updatePasswordSettings had no handler, so the original setup screen
 * fabricated a raw PASSWORD_HASH_INVALID dialog and no password could
 * ever be set.
 *
 * Now the server (migration 202612270010) stores only the SRP verifier
 * in an RLS-locked table and verifies proofs in security-definer RPCs.
 * This class only translates TL <-> RPC; the password itself never
 * leaves the device (the original SRPHelper derives the verifier /
 * proof locally, exactly like Telegram).
 *
 * Error contract with the original screens:
 *  - PASSWORD_HASH_INVALID / SRP_ID_INVALID / EMAIL_UNCONFIRMED_6 /
 *    EMAIL_INVALID / FLOOD_WAIT_N are codes the original UI maps to its
 *    own localized text or retry logic, so they pass through.
 *  - Everything else is a specific Arabic (Fusha) sentence, because
 *    the original screens show error.text verbatim in a dialog; a raw
 *    code must never reach the user again.
 */
final class FlashTwoStep {

    private FlashTwoStep() {}

    // Specific, user-readable failures (Fusha). Never raw codes.
    private static final String ERR_GENERIC =
            "تعذّر إتمام العملية الآن. تحقّق من الاتصال ثم حاول مرة أخرى.";
    private static final String ERR_SESSION =
            "انتهت جلسة تسجيل الدخول. ابدأ تسجيل الدخول من جديد.";
    private static final String ERR_EMAIL_SEND =
            "حُفظت كلمة المرور، لكن تعذّر إرسال رمز التأكيد إلى البريد "
            + "الإلكتروني الآن. يمكنك تأكيد البريد لاحقًا من الإعدادات.";
    private static final String ERR_EMAIL_NOT_CONFIGURED =
            "حُفظت كلمة المرور، لكن إرسال رموز البريد الإلكتروني غير "
            + "مفعّل على الخادم بعد. يمكنك تأكيد البريد لاحقًا من "
            + "الإعدادات بعد تفعيله.";
    private static final String ERR_EMAIL_CODE =
            "رمز التأكيد غير صحيح أو منتهي الصلاحية. اطلب رمزًا جديدًا "
            + "ثم حاول مرة أخرى.";
    private static final String ERR_NO_RECOVERY =
            "لا يوجد بريد إلكتروني لاسترداد كلمة المرور على هذا الحساب.";

    static boolean handle(TLObject request, RequestDelegate cb) {
        if (request instanceof TLMethod_account_getPassword) {
            getPassword(cb);
            return true;
        }
        if (request instanceof TLMethod_account_getPasswordSettings) {
            getPasswordSettings(
                    ((TLMethod_account_getPasswordSettings) request).password, cb);
            return true;
        }
        if (request instanceof TLMethod_account_updatePasswordSettings) {
            TLMethod_account_updatePasswordSettings req =
                    (TLMethod_account_updatePasswordSettings) request;
            updatePasswordSettings(req.password, req.new_settings, cb);
            return true;
        }
        if (request instanceof TLMethod_account_confirmPasswordEmail) {
            confirmPasswordEmail(
                    ((TLMethod_account_confirmPasswordEmail) request).code, cb);
            return true;
        }
        if (request instanceof TLMethod_account_resendPasswordEmail) {
            resendPasswordEmail(cb);
            return true;
        }
        if (request instanceof TLMethod_account_cancelPasswordEmail) {
            rpc("flash_2sv_cancel_email", new JSONObject(), (row, err) -> {
                if (err != null) {
                    FlashBridge.err(cb, 500, ERR_GENERIC);
                } else {
                    FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                }
            });
            return true;
        }
        return false;
    }

    // ---------- account.getPassword ----------

    private static void getPassword(RequestDelegate cb) {
        if (FlashBridge.client().isLoggedIn()) {
            rpc("flash_2sv_get_password", new JSONObject(), (row, err) -> {
                if (row == null) {
                    // Settings must still open (no crash, no logout) if
                    // the lookup fails, but new_algo must ALWAYS be
                    // present or the setup screen dead-ends again; the
                    // server payload is the only source of real params,
                    // so surface a specific retryable error instead of
                    // fabricating algo material locally.
                    FlashBridge.err(cb, 500, ERR_GENERIC);
                    return;
                }
                FlashBridge.ok(cb, toPassword(row));
            });
            return;
        }
        // Login path (SESSION_PASSWORD_NEEDED): no Supabase session yet.
        // The bot-verified phone session (id + code) is the credential;
        // the server resolves the account from it and issues the SRP
        // challenge for the original login password screen.
        String session = FlashBridge.pendingPhoneSessionId();
        String code = FlashBridge.pendingPhoneCode();
        if (session.isEmpty() || code.isEmpty()) {
            FlashBridge.err(cb, 401, ERR_SESSION);
            return;
        }
        try {
            JSONObject args = new JSONObject()
                    .put("p_session", session).put("p_code", code);
            FlashBridge.client().rpcAnon("flash_2sv_get_password_login",
                    args, new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = unwrap(rows);
                            if (row == null
                                    || !"ok".equals(row.optString("status"))) {
                                FlashBridge.err(cb, 401, ERR_SESSION);
                                return;
                            }
                            FlashBridge.ok(cb, toPassword(row));
                        }
                        @Override public void onError(int c, String m) {
                            FlashBridge.err(cb, 500, ERR_GENERIC);
                        }
                    });
        } catch (Exception e) {
            FileLog.e(e);
            FlashBridge.err(cb, 500, ERR_GENERIC);
        }
    }

    private static TLGen_account_Password_password toPassword(JSONObject row) {
        TLGen_account_Password_password res = new TLGen_account_Password_password();
        res.has_password = row.optBoolean("has_password", false);
        res.has_recovery = row.optBoolean("has_recovery", false);
        res.has_secure_values = row.optBoolean("has_secure_values", false);
        res.hint = row.optString("hint", "");
        res.email_unconfirmed_pattern =
                row.optString("email_unconfirmed_pattern", "");
        res.login_email_pattern = row.optString("login_email_pattern", "");
        // The generated serializer writes the flags field as-is and
        // the original login password page receives this object via
        // a serialize/deserialize round-trip, so every boolean must
        // also set its flag bit or it vanishes on that page
        // (has_recovery bit 0 / has_secure_values bit 1 were lost,
        // hiding the recovery path at login).
        if (res.has_recovery) res.flags |= 1;
        if (res.has_secure_values) res.flags |= 2;
        if (res.has_password) {
            res.current_algo = algo(row.optJSONObject("current_algo"));
            res.srp_B = hex(row.optString("srp_b", ""));
            res.srp_id = row.optLong("srp_id", 0);
            res.flags |= 4;
        }
        if (!res.hint.isEmpty()) res.flags |= 8;
        if (!res.email_unconfirmed_pattern.isEmpty()) res.flags |= 16;
        if (!res.login_email_pattern.isEmpty()) res.flags |= 64;
        // new_algo / new_secure_algo / secure_random are mandatory in
        // the original flow (setup derives the verifier from new_algo).
        res.new_algo = algo(row.optJSONObject("new_algo"));
        TLGen_SecurePasswordKdfAlgo_securePasswordKdfAlgoPBKDF2HMACSHA512iter100000 secure =
                new TLGen_SecurePasswordKdfAlgo_securePasswordKdfAlgoPBKDF2HMACSHA512iter100000();
        secure.salt = hex(row.optString("new_secure_algo_salt", ""));
        res.new_secure_algo = secure;
        res.secure_random = hex(row.optString("secure_random", ""));
        return res;
    }

    private static TLGen_PasswordKdfAlgo_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow
            algo(JSONObject json) {
        TLGen_PasswordKdfAlgo_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow
                algo = new TLGen_PasswordKdfAlgo_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow();
        if (json != null) {
            algo.salt1 = hex(json.optString("salt1", ""));
            algo.salt2 = hex(json.optString("salt2", ""));
            algo.g = json.optInt("g", 3);
            algo.p = hex(json.optString("p", ""));
        }
        return algo;
    }

    // ---------- account.getPasswordSettings ----------

    private static void getPasswordSettings(
            TLGen_InputCheckPasswordSRP password, RequestDelegate cb) {
        JSONObject args = proofArgs(password);
        if (args == null) {
            FlashBridge.err(cb, 400, "PASSWORD_HASH_INVALID");
            return;
        }
        rpc("flash_2sv_get_settings", args, (row, err) -> {
            String status = row == null ? "" : row.optString("status", "");
            if (!"ok".equals(status)) {
                statusError(cb, status);
                return;
            }
            TLGen_account_PasswordSettings res =
                    new TLGen_account_PasswordSettings();
            String email = row.optString("email", "");
            if (!email.isEmpty()) {
                res.flags |= 1;
                res.email = email;
            }
            String secret = row.optString("secure_secret", "");
            if (!secret.isEmpty() && !"null".equals(secret)) {
                TLGen_SecureSecretSettings secure =
                        new TLGen_SecureSecretSettings();
                TLGen_SecurePasswordKdfAlgo_securePasswordKdfAlgoPBKDF2HMACSHA512iter100000
                        secureAlgo = new TLGen_SecurePasswordKdfAlgo_securePasswordKdfAlgoPBKDF2HMACSHA512iter100000();
                secureAlgo.salt = hex(row.optString("secure_algo_salt", ""));
                secure.secure_algo = secureAlgo;
                secure.secure_secret = hex(secret);
                secure.secure_secret_id = row.optLong("secure_secret_id", 0);
                res.flags |= 2;
                res.secure_settings = secure;
            }
            FlashBridge.ok(cb, res);
        });
    }

    // ---------- account.updatePasswordSettings ----------

    private static void updatePasswordSettings(
            TLGen_InputCheckPasswordSRP password,
            TLGen_account_PasswordInputSettings settings,
            RequestDelegate cb) {
        if (settings == null) {
            FlashBridge.err(cb, 400, ERR_GENERIC);
            return;
        }
        try {
            JSONObject args = new JSONObject();
            if (password instanceof TLGen_InputCheckPasswordSRP_inputCheckPasswordSRP) {
                TLGen_InputCheckPasswordSRP_inputCheckPasswordSRP srp =
                        (TLGen_InputCheckPasswordSRP_inputCheckPasswordSRP) password;
                args.put("p_current_kind", "srp")
                        .put("p_srp_id", srp.srp_id)
                        .put("p_a", hex(srp.A))
                        .put("p_m1", hex(srp.M1));
            } else {
                // TL_inputCheckPasswordEmpty: first-time setup only.
                // The server refuses this when a password already
                // exists, so it can never bypass/change one.
                args.put("p_current_kind", "empty")
                        .put("p_srp_id", 0).put("p_a", "").put("p_m1", "");
            }
            args.put("p_flags", settings.flags);
            if ((settings.flags & 1) != 0
                    && settings.new_algo instanceof TLGen_PasswordKdfAlgo_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow) {
                TLGen_PasswordKdfAlgo_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow
                        algo = (TLGen_PasswordKdfAlgo_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow)
                        settings.new_algo;
                args.put("p_new_salt1", hex(algo.salt1))
                        .put("p_new_salt2", hex(algo.salt2))
                        .put("p_new_g", algo.g)
                        .put("p_new_p", hex(algo.p))
                        .put("p_new_verifier",
                                hex(settings.new_password_hash))
                        .put("p_hint", settings.hint == null
                                ? "" : settings.hint);
            } else {
                // Clearing (new_algo Unknown + empty hash) or email-only.
                args.put("p_new_salt1", "").put("p_new_salt2", "")
                        .put("p_new_g", 0).put("p_new_p", "")
                        .put("p_new_verifier",
                                hex(settings.new_password_hash))
                        .put("p_hint", settings.hint == null
                                ? "" : settings.hint);
            }
            args.put("p_email", (settings.flags & 2) != 0
                    && settings.email != null ? settings.email : JSONObject.NULL);
            if ((settings.flags & 4) != 0
                    && settings.new_secure_settings != null) {
                TLGen_SecureSecretSettings secure =
                        settings.new_secure_settings;
                String salt = "";
                if (secure.secure_algo instanceof TLGen_SecurePasswordKdfAlgo_securePasswordKdfAlgoPBKDF2HMACSHA512iter100000) {
                    salt = hex(((TLGen_SecurePasswordKdfAlgo_securePasswordKdfAlgoPBKDF2HMACSHA512iter100000)
                            secure.secure_algo).salt);
                }
                args.put("p_secure_algo_salt", salt)
                        .put("p_secure_secret", hex(secure.secure_secret))
                        .put("p_secure_secret_id", secure.secure_secret_id);
            } else {
                args.put("p_secure_algo_salt", JSONObject.NULL)
                        .put("p_secure_secret", JSONObject.NULL)
                        .put("p_secure_secret_id", 0);
            }
            final String pendingEmail = (settings.flags & 2) != 0
                    ? settings.email : null;
            rpc("flash_2sv_update_settings", args, (row, err) -> {
                String status = row == null ? "" : row.optString("status", "");
                if ("ok".equals(status)) {
                    FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                } else if ("email_unconfirmed".equals(status)) {
                    // Password saved; email pending. Send the code via
                    // the existing flash-email-verify function, then
                    // answer EMAIL_UNCONFIRMED_6 so the ORIGINAL
                    // confirm screen opens. If sending fails, say so
                    // specifically (password is already saved).
                    // The verifier + pending email were already saved
                    // atomically by flash_2sv_update_settings BEFORE
                    // this email step; a send failure never rolls the
                    // password back and never loops the setup screen.
                    sendEmailCode(pendingEmail, failure -> {
                        if (failure == null) {
                            FlashBridge.err(cb, 400, "EMAIL_UNCONFIRMED_6");
                        } else if ("not_configured".equals(failure)) {
                            FlashBridge.err(cb, 503,
                                    ERR_EMAIL_NOT_CONFIGURED);
                        } else {
                            FlashBridge.err(cb, 503, ERR_EMAIL_SEND);
                        }
                    });
                } else if ("email_invalid".equals(status)) {
                    FlashBridge.err(cb, 400, "EMAIL_INVALID");
                } else if ("algo_invalid".equals(status)) {
                    FlashBridge.err(cb, 400,
                            "تعذّر حفظ كلمة المرور بهذه المعلمات. "
                            + "أعد فتح الشاشة وحاول مرة أخرى.");
                } else {
                    statusError(cb, status);
                }
            });
        } catch (Exception e) {
            FileLog.e(e);
            FlashBridge.err(cb, 500, ERR_GENERIC);
        }
    }

    // ---------- recovery email confirm / resend ----------

    private static void confirmPasswordEmail(String code,
                                             RequestDelegate cb) {
        pendingEmail(email -> {
            if (email == null || email.isEmpty()) {
                FlashBridge.err(cb, 400, ERR_EMAIL_CODE);
                return;
            }
            emailFunction("verify", email, code, ok -> {
                if (!ok) {
                    // Original confirm screen maps CODE_INVALID to its
                    // own localized text.
                    FlashBridge.err(cb, 400, "CODE_INVALID");
                    return;
                }
                rpc("flash_2sv_confirm_email", new JSONObject(),
                        (row, err) -> {
                            if (row != null && "ok".equals(
                                    row.optString("status"))) {
                                FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                            } else {
                                FlashBridge.err(cb, 400, ERR_EMAIL_CODE);
                            }
                        });
            });
        });
    }

    private static void resendPasswordEmail(RequestDelegate cb) {
        pendingEmail(email -> {
            if (email == null || email.isEmpty()) {
                FlashBridge.err(cb, 400, ERR_NO_RECOVERY);
                return;
            }
            sendEmailCode(email, failure -> {
                if (failure == null) {
                    FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
                } else if ("not_configured".equals(failure)) {
                    FlashBridge.err(cb, 503, ERR_EMAIL_NOT_CONFIGURED);
                } else {
                    FlashBridge.err(cb, 503, ERR_EMAIL_SEND);
                }
            });
        });
    }

    private interface EmailCallback {
        void onEmail(String email);
    }

    private static void pendingEmail(EmailCallback callback) {
        rpc("flash_2sv_pending_email", new JSONObject(), (row, err) ->
                callback.onEmail(row == null ? ""
                        : row.optString("pending_email", "")));
    }

    private interface BoolCallback {
        void onDone(boolean ok);
    }

    /** failure == null on success; "not_configured" when the email
     *  provider secret is missing server-side; "failed" otherwise.
     *  The client deadline (45 s in FlashSupabaseClient.request)
     *  guarantees this fires exactly once: no hanging spinner. */
    private interface EmailSendCallback {
        void onDone(String failure);
    }

    private static void sendEmailCode(String email,
                                      EmailSendCallback callback) {
        if (email == null || email.trim().isEmpty()) {
            callback.onDone("failed");
            return;
        }
        emailFunction("send", email.trim(), null, ok ->
                callback.onDone(ok ? null : lastEmailFailure));
    }

    private static volatile String lastEmailFailure = "failed";

    /** Existing flash-email-verify Edge Function (code hash + expiry +
     *  attempts server-side; on verify it writes profiles.recovery_email). */
    private static void emailFunction(String action, String email,
                                      String code, BoolCallback callback) {
        try {
            JSONObject body = new JSONObject()
                    .put("action", action)
                    .put("email", email)
                    .put("purpose", "TwoStepVerification");
            if (code != null) body.put("code", code);
            FlashBridge.client().request("POST",
                    FlashServerConfig.FUNCTIONS_URL + "/flash-email-verify",
                    body, true, new FlashSupabaseClient.Callback<JSONObject>() {
                        @Override public void onSuccess(JSONObject json) {
                            callback.onDone(true);
                        }
                        @Override public void onError(int c, String m) {
                            FileLog.e("FlashTwoStep email " + action
                                    + " http=" + c);
                            lastEmailFailure = m != null && m.contains(
                                    "FLASH_EMAIL_NOT_CONFIGURED")
                                    ? "not_configured" : "failed";
                            callback.onDone(false);
                        }
                    });
        } catch (Exception e) {
            FileLog.e(e);
            callback.onDone(false);
        }
    }

    // ---------- login: auth.checkPassword ----------

    /**
     * Verify the SRP proof for the pending bot-verified phone session.
     * On success the server stamps two_step_passed_at and FlashBridge
     * exchanges the session (phone-login refuses to mint a session for
     * a 2SV account without that stamp).
     */
    static void checkLoginPassword(TLGen_InputCheckPasswordSRP password,
                                   Runnable onOk, RequestDelegate cb) {
        String session = FlashBridge.pendingPhoneSessionId();
        String code = FlashBridge.pendingPhoneCode();
        if (session.isEmpty() || code.isEmpty()
                || !(password instanceof TLGen_InputCheckPasswordSRP_inputCheckPasswordSRP)) {
            FlashBridge.err(cb, 401, ERR_SESSION);
            return;
        }
        TLGen_InputCheckPasswordSRP_inputCheckPasswordSRP srp =
                (TLGen_InputCheckPasswordSRP_inputCheckPasswordSRP) password;
        try {
            JSONObject args = new JSONObject()
                    .put("p_session", session)
                    .put("p_code", code)
                    .put("p_srp_id", srp.srp_id)
                    .put("p_a", hex(srp.A))
                    .put("p_m1", hex(srp.M1));
            FlashBridge.client().rpcAnon("flash_2sv_check_login", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = unwrap(rows);
                            String status = row == null ? ""
                                    : row.optString("status", "");
                            if ("ok".equals(status)) {
                                onOk.run();
                            } else if ("session_invalid".equals(status)) {
                                FlashBridge.err(cb, 401, ERR_SESSION);
                            } else {
                                statusError(cb, status);
                            }
                        }
                        @Override public void onError(int c, String m) {
                            FlashBridge.err(cb, 500, ERR_GENERIC);
                        }
                    });
        } catch (Exception e) {
            FileLog.e(e);
            FlashBridge.err(cb, 500, ERR_GENERIC);
        }
    }

    // ---------- login: forgot password (recovery email) ----------

    /** auth.requestPasswordRecovery: mail a code to the verified
     *  recovery email (flash-email-verify recovery_send, bound to the
     *  pending bot-verified phone session; no session exists yet). */
    static void requestPasswordRecovery(RequestDelegate cb) {
        String session = FlashBridge.pendingPhoneSessionId();
        String code = FlashBridge.pendingPhoneCode();
        if (session.isEmpty() || code.isEmpty()) {
            FlashBridge.err(cb, 401, ERR_SESSION);
            return;
        }
        recoveryFunction("recovery_send", null, (ok, pattern) -> {
            if (!ok) {
                FlashBridge.err(cb, 503,
                        "تعذّر إرسال رمز الاسترداد إلى البريد الإلكتروني "
                        + "الآن. حاول مرة أخرى لاحقًا.");
                return;
            }
            TLGen_auth_PasswordRecovery res =
                    new TLGen_auth_PasswordRecovery();
            res.email_pattern = pattern;
            FlashBridge.ok(cb, res);
        });
    }

    // The original login recovery flow first sends
    // auth.checkRecoveryPassword(code) and only later
    // auth.recoverPassword(code, new_settings). The emailed code is
    // single-use server-side (recovery_verify consumes it and stamps
    // two_step_recovery_at), so the checked code is remembered here
    // for the immediately following recoverPassword instead of
    // verifying the same code twice and failing the second time.
    // In-memory only, bound to the pending phone session.
    private static volatile String checkedRecoverySession = "";
    private static volatile String checkedRecoveryCode = "";

    /** auth.checkRecoveryPassword: pre-check of the emailed code on
     *  the original login recovery screen. Previously unhandled, so
     *  it fell through to the silent FLASH_UNSUPPORTED dead-end. */
    static void checkRecoveryPassword(String emailCode,
                                      RequestDelegate cb) {
        String session = FlashBridge.pendingPhoneSessionId();
        String code = FlashBridge.pendingPhoneCode();
        if (session.isEmpty() || code.isEmpty()
                || emailCode == null || emailCode.isEmpty()) {
            FlashBridge.err(cb, 401, ERR_SESSION);
            return;
        }
        recoveryFunction("recovery_verify", emailCode, (ok, pattern) -> {
            if (!ok) {
                // Original screen maps CODE_INVALID to its own
                // localized wrong-code field error.
                FlashBridge.err(cb, 400, "CODE_INVALID");
                return;
            }
            checkedRecoverySession = session;
            checkedRecoveryCode = emailCode;
            FlashBridge.ok(cb, new TLEnumObject<>(TLGen_Bool.boolTrue));
        });
    }

    /** auth.recoverPassword: verify the emailed code, replace (or
     *  reset) the verifier server-side, then exchange the phone
     *  session exactly like a successful checkPassword. */
    static void recoverPassword(TLMethod_auth_recoverPassword req,
                                Runnable onOk, RequestDelegate cb) {
        String session = FlashBridge.pendingPhoneSessionId();
        String code = FlashBridge.pendingPhoneCode();
        if (session.isEmpty() || code.isEmpty() || req == null
                || req.code == null || req.code.isEmpty()) {
            FlashBridge.err(cb, 401, ERR_SESSION);
            return;
        }
        if (session.equals(checkedRecoverySession)
                && req.code.equals(checkedRecoveryCode)) {
            // Already verified by checkRecoveryPassword above: the
            // code row is consumed and two_step_recovery_at is
            // stamped, which is all flash_2sv_recover_password
            // requires. Go straight to the verifier replacement.
            checkedRecoverySession = "";
            checkedRecoveryCode = "";
            finishRecoverPassword(req, session, code, onOk, cb);
            return;
        }
        recoveryFunction("recovery_verify", req.code, (ok, pattern) -> {
            if (!ok) {
                FlashBridge.err(cb, 400, ERR_EMAIL_CODE);
                return;
            }
            finishRecoverPassword(req, session, code, onOk, cb);
        });
    }

    private static void finishRecoverPassword(
            TLMethod_auth_recoverPassword req, String session,
            String code, Runnable onOk, RequestDelegate cb) {
            try {
                JSONObject args = new JSONObject()
                        .put("p_session", session)
                        .put("p_code", code);
                TLGen_account_PasswordInputSettings settings = req.new_settings;
                if (settings != null && (settings.flags & 1) != 0
                        && settings.new_algo instanceof TLGen_PasswordKdfAlgo_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow) {
                    TLGen_PasswordKdfAlgo_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow
                            algo = (TLGen_PasswordKdfAlgo_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow)
                            settings.new_algo;
                    args.put("p_flags", settings.flags)
                            .put("p_new_salt1", hex(algo.salt1))
                            .put("p_new_salt2", hex(algo.salt2))
                            .put("p_new_g", algo.g)
                            .put("p_new_p", hex(algo.p))
                            .put("p_new_verifier",
                                    hex(settings.new_password_hash))
                            .put("p_hint", settings.hint == null
                                    ? "" : settings.hint);
                } else {
                    // Reset only: empty verifier removes 2SV server-side.
                    args.put("p_flags", 0)
                            .put("p_new_salt1", "").put("p_new_salt2", "")
                            .put("p_new_g", 0).put("p_new_p", "")
                            .put("p_new_verifier", "")
                            .put("p_hint", "");
                }
                FlashBridge.client().rpcAnon("flash_2sv_recover_password",
                        args, new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                JSONObject row = unwrap(rows);
                                String status = row == null ? ""
                                        : row.optString("status", "");
                                if ("ok".equals(status)) {
                                    onOk.run();
                                } else if ("session_invalid".equals(status)) {
                                    FlashBridge.err(cb, 401, ERR_SESSION);
                                } else if ("recovery_expired".equals(status)) {
                                    FlashBridge.err(cb, 400, ERR_EMAIL_CODE);
                                } else {
                                    FlashBridge.err(cb, 500, ERR_GENERIC);
                                }
                            }
                            @Override public void onError(int c, String m) {
                                FlashBridge.err(cb, 500, ERR_GENERIC);
                            }
                        });
            } catch (Exception e) {
                FileLog.e(e);
                FlashBridge.err(cb, 500, ERR_GENERIC);
            }
    }

    private interface RecoveryCallback {
        void onDone(boolean ok, String emailPattern);
    }

    private static void recoveryFunction(String action, String emailCode,
                                         RecoveryCallback callback) {
        try {
            JSONObject body = new JSONObject()
                    .put("action", action)
                    .put("session_id", FlashBridge.pendingPhoneSessionId())
                    .put("session_code", FlashBridge.pendingPhoneCode())
                    .put("purpose", "TwoStepRecovery");
            if (emailCode != null) body.put("code", emailCode);
            FlashBridge.client().request("POST",
                    FlashServerConfig.FUNCTIONS_URL + "/flash-email-verify",
                    body, false, new FlashSupabaseClient.Callback<JSONObject>() {
                        @Override public void onSuccess(JSONObject json) {
                            callback.onDone(true, json == null ? ""
                                    : json.optString("email_pattern", ""));
                        }
                        @Override public void onError(int c, String m) {
                            FileLog.e("FlashTwoStep recovery " + action
                                    + " http=" + c);
                            callback.onDone(false, "");
                        }
                    });
        } catch (Exception e) {
            FileLog.e(e);
            callback.onDone(false, "");
        }
    }

    // ---------- helpers ----------

    private interface RowCallback {
        void onRow(JSONObject row, String error);
    }

    private static void rpc(String fn, JSONObject args, RowCallback callback) {
        try {
            FlashBridge.client().rpc(fn, args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            callback.onRow(unwrap(rows), null);
                        }
                        @Override public void onError(int c, String m) {
                            FileLog.e("FlashTwoStep " + fn + " http=" + c);
                            callback.onRow(null, m);
                        }
                    });
        } catch (Exception e) {
            FileLog.e(e);
            callback.onRow(null, String.valueOf(e));
        }
    }

    /** PostgREST jsonb scalar: object directly, or [{fn: {...}}]. */
    private static JSONObject unwrap(JSONArray rows) {
        if (rows == null || rows.length() == 0) return null;
        JSONObject first = rows.optJSONObject(0);
        if (first == null) return null;
        if (first.has("status") || first.has("has_password")
                || first.has("pending_email")) {
            return first;
        }
        java.util.Iterator<String> keys = first.keys();
        while (keys.hasNext()) {
            JSONObject inner = first.optJSONObject(keys.next());
            if (inner != null) return inner;
        }
        return first;
    }

    private static JSONObject proofArgs(TLGen_InputCheckPasswordSRP password) {
        if (!(password instanceof TLGen_InputCheckPasswordSRP_inputCheckPasswordSRP)) {
            return null;
        }
        TLGen_InputCheckPasswordSRP_inputCheckPasswordSRP srp =
                (TLGen_InputCheckPasswordSRP_inputCheckPasswordSRP) password;
        try {
            return new JSONObject()
                    .put("p_srp_id", srp.srp_id)
                    .put("p_a", hex(srp.A))
                    .put("p_m1", hex(srp.M1));
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }
    }

    /** Map server status to what the original screens understand. */
    private static void statusError(RequestDelegate cb, String status) {
        if (status == null) status = "";
        if ("invalid".equals(status)) {
            // Original screens map this to the localized wrong-password
            // field error; it is only returned for a real wrong proof.
            FlashBridge.err(cb, 400, "PASSWORD_HASH_INVALID");
        } else if ("srp_id_invalid".equals(status)) {
            // Original screens refetch getPassword and retry once.
            FlashBridge.err(cb, 400, "SRP_ID_INVALID");
        } else if ("password_not_set".equals(status)
                || "not_set".equals(status)) {
            FlashBridge.err(cb, 400,
                    "لا توجد كلمة مرور للتحقق بخطوتين على هذا الحساب بعد.");
        } else if (status.startsWith("flood_wait_")) {
            FlashBridge.err(cb, 420,
                    "FLOOD_WAIT_" + status.substring("flood_wait_".length()));
        } else {
            FlashBridge.err(cb, 500, ERR_GENERIC);
        }
    }

    private static String hex(byte[] bytes) {
        if (bytes == null) return "";
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            out.append(Character.forDigit((b >> 4) & 0xF, 16));
            out.append(Character.forDigit(b & 0xF, 16));
        }
        return out.toString();
    }

    private static byte[] hex(String text) {
        if (text == null || text.isEmpty() || "null".equals(text)) {
            return new byte[0];
        }
        int len = text.length() / 2;
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) {
            out[i] = (byte) Integer.parseInt(
                    text.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }
}

