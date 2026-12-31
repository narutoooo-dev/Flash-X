package org.telegram.messenger.flash;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.tlgen.TLGen_fragment_CollectibleInfo;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Anonymous (+888) collectible numbers on Flash X's own server,
 * Fragment-style: owner-priced inventory, Stars purchase, resale
 * listing, assign as the displayed profile number. Rendered only
 * inside original surfaces (Gift Market, the original collectible
 * phone sheet, the original profile phone row).
 */
public final class FlashNumbers {

    private FlashNumbers() {}

    private static final Map<String, JSONObject> infoCache =
            new ConcurrentHashMap<>();

    public static String normalize(String number) {
        return number == null ? "" : number.replaceAll("[^0-9]", "");
    }

    public static boolean isAnonymousNumber(String number) {
        return normalize(number).matches("888[0-9]{8}");
    }

    /** +888 XXXX XXXX, the original collectible format. */
    public static String format(String number) {
        String n = normalize(number);
        if (!n.matches("888[0-9]{8}")) return "+" + n;
        return "+888 " + n.substring(3, 7) + " " + n.substring(7);
    }

    public static JSONObject cachedInfo(String number) {
        return infoCache.get(normalize(number));
    }

    private static JSONObject unwrapObject(JSONArray rows) {
        try {
            Object v = rows == null || rows.length() == 0
                    ? null : rows.opt(0);
            if (v instanceof JSONObject) return (JSONObject) v;
            if (v instanceof String && !"null".equals(v)) {
                return new JSONObject((String) v);
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static JSONArray unwrapArray(JSONArray rows) {
        if (rows == null) return new JSONArray();
        Object v = rows.length() > 0 ? rows.opt(0) : null;
        if (v instanceof JSONArray) return (JSONArray) v;
        return rows;
    }

    public static void fetchInfo(String number,
            Consumer<JSONObject> done) {
        String n = normalize(number);
        if (!isAnonymousNumber(n)) {
            if (done != null) done.accept(null);
            return;
        }
        try {
            FlashBridge.client().rpc("flash_number_info",
                    new JSONObject().put("p_number", n),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject info = unwrapObject(rows);
                            if (info != null) {
                                infoCache.put(n, info);
                            } else {
                                infoCache.remove(n);
                            }
                            if (done != null) done.accept(info);
                        }
                        @Override public void onError(int c, String m) {
                            if (done != null) done.accept(null);
                        }
                    });
        } catch (Exception e) {
            if (done != null) done.accept(null);
        }
    }

    /** Market list: available, resale-listed and my own numbers. */
    public static void browse(String query,
            Consumer<JSONArray> done) {
        try {
            JSONObject args = new JSONObject()
                    .put("p_limit", 100).put("p_offset", 0);
            String q = normalize(query);
            if (!q.isEmpty()) args.put("p_query", q);
            FlashBridge.client().rpc("flash_numbers_browse", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONArray list = unwrapArray(rows);
                            for (int i = 0; i < list.length(); i++) {
                                JSONObject info = list.optJSONObject(i);
                                if (info != null) {
                                    infoCache.put(info.optString(
                                            "number", ""), info);
                                }
                            }
                            if (done != null) done.accept(list);
                        }
                        @Override public void onError(int c, String m) {
                            if (done != null) {
                                done.accept(new JSONArray());
                            }
                        }
                    });
        } catch (Exception e) {
            if (done != null) done.accept(new JSONArray());
        }
    }

    private static void rpc(String fn, JSONObject args, String number,
            Consumer<String> done) {
        try {
            FlashBridge.client().rpc(fn, args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject info = unwrapObject(rows);
                            if (info != null && info.has("number")
                                    && !info.isNull("number")) {
                                infoCache.put(info.optString(
                                        "number", ""), info);
                            } else if (number != null) {
                                infoCache.remove(normalize(number));
                            }
                            FlashBridge.afterNumberChange();
                            if (done != null) done.accept(null);
                        }
                        @Override public void onError(int c, String m) {
                            if (done != null) {
                                done.accept(m == null ? "" : m);
                            }
                        }
                    });
        } catch (Exception e) {
            if (done != null) done.accept(String.valueOf(e.getMessage()));
        }
    }

    public static void buy(String number, Consumer<String> done) {
        try {
            rpc("buy_anonymous_number", new JSONObject()
                    .put("p_number", normalize(number))
                    .put("p_idempotency_key", "anon-num:"
                            + java.util.UUID.randomUUID()),
                    number, done);
        } catch (Exception e) {
            if (done != null) done.accept(String.valueOf(e.getMessage()));
        }
    }

    public static void listForSale(String number, long priceStars,
            Consumer<String> done) {
        try {
            rpc("list_anonymous_number", new JSONObject()
                    .put("p_number", normalize(number))
                    .put("p_price", priceStars), number, done);
        } catch (Exception e) {
            if (done != null) done.accept(String.valueOf(e.getMessage()));
        }
    }

    public static void unlist(String number, Consumer<String> done) {
        try {
            rpc("unlist_anonymous_number", new JSONObject()
                    .put("p_number", normalize(number)), number, done);
        } catch (Exception e) {
            if (done != null) done.accept(String.valueOf(e.getMessage()));
        }
    }

    /** Assign as displayed profile number; empty clears it. */
    public static void assign(String number, Consumer<String> done) {
        try {
            JSONObject args = new JSONObject();
            String n = normalize(number);
            if (!n.isEmpty()) args.put("p_number", n);
            rpc("assign_anonymous_number", args, number, done);
        } catch (Exception e) {
            if (done != null) done.accept(String.valueOf(e.getMessage()));
        }
    }

    /** TL_collectibleInfo for the original phone sheet: real Stars
     *  price only, our own domain, no invented fiat/TON amount. */
    public static TLGen_fragment_CollectibleInfo collectibleObject(
            JSONObject info, String number) {
        TLGen_fragment_CollectibleInfo res =
                FlashBridge.collectibleInfoObject(info, number);
        long price = 0;
        if (info != null) {
            price = info.isNull("resale_stars")
                    ? info.optLong("price_stars", 0)
                    : info.optLong("resale_stars", 0);
        }
        res.crypto_currency = price > 0 ? "XTR" : "";
        res.crypto_amount = price;
        res.url = "https://flash.deltadev.me/number/+"
                + normalize(number);
        return res;
    }
}
