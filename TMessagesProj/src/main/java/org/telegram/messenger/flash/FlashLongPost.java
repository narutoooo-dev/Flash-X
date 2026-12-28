package org.telegram.messenger.flash;

import org.json.JSONObject;

// Long post editor (2026-12-29): NO new screen. Writing happens in the
// original composer (plain, cap from AppGlobalConfig
// message_length_limit_default/premium) and the original RichEditor
// (headings/lists/tables/checklists/inline media, cap from
// rich_message_length_limit + rich_message_posting), both fed by
// FlashExtra from app_config.long_post + app_limits.long_post_chars in
// the SAME app-config load (no extra RPC, no per-keystroke calls).
// This holder only remembers that server state for the send/edit
// pre-check in FlashBridge; the server trigger guard_long_post_trg
// (migration 202612280013) is the authority: >4096 writing is
// Premium (Admin access premium|all|off, limit 4096..32768),
// reading/forwarding free for everyone.
final class FlashLongPost {
    static final int FREE_MAX = 4096;
    private static volatile boolean known;
    private static volatile boolean enabled = true;
    private static volatile String access = "premium";
    private static volatile int maxChars = 32768;

    private FlashLongPost() {}

    /** Called by FlashExtra TL_help_getAppConfig with the long_post
     *  app_config row (null = server default premium/32768). */
    static void update(JSONObject config) {
        if (config != null) {
            enabled = config.optBoolean("enabled", true);
            String a = config.optString("access", "premium");
            access = "all".equals(a) || "off".equals(a) ? a : "premium";
            maxChars = Math.max(FREE_MAX,
                    Math.min(32768, config.optInt("max_chars", 32768)));
        }
        known = true;
    }

    static boolean enabled() { return enabled && !"off".equals(access); }
    static int maxChars() { return enabled() ? maxChars : FREE_MAX; }

    /** Plain-composer cap for a free account. */
    static int freeMax() {
        return enabled() && "all".equals(access) ? maxChars : FREE_MAX;
    }

    /** Original rich_message_posting value: rich writing is the
     *  Premium surface unless Admin opened long posts to everyone.
     *  "disabled" is never sent: short rich posts keep working for
     *  Premium even when long posts are off (length cap drops). */
    static String richPosting() {
        return enabled() && "all".equals(access) ? "enabled" : "premium";
    }

    /** Send/edit pre-check (UX only; server re-checks). Returns null
     *  when allowed or when state was never loaded this process
     *  (stale-state false blocks are worse than a server refusal,
     *  which FlashBridge maps to the same codes). Forwarding never
     *  reaches here: it goes through sendToChat with the source
     *  marker and stays free. */
    static String guard(int flatLength, boolean premium) {
        if (!known || flatLength <= FREE_MAX) return null;
        if (!enabled()) return "LONG_POST_DISABLED";
        if (flatLength > maxChars) return "MESSAGE_TOO_LONG";
        if ("premium".equals(access) && !premium) {
            return "LONG_POST_PREMIUM_REQUIRED";
        }
        return null;
    }
}
