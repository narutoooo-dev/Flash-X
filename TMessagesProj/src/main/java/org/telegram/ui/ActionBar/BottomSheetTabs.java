package org.telegram.ui.ActionBar;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.AndroidUtilities.lerp;
import static org.telegram.messenger.LocaleController.getString;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.ColorUtils;
import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import androidx.customview.widget.ExploreByTouchHelper;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ContactsController;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ArticleViewer;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.AnimatedColor;
import org.telegram.ui.Components.AnimatedFloat;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.Text;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.bots.BotButtons;
import org.telegram.ui.bots.BotSensors;
import org.telegram.ui.bots.BotWebViewAttachedSheet;
import org.telegram.ui.web.BotWebViewContainer;
import org.telegram.ui.bots.BotWebViewSheet;
import org.telegram.ui.bots.WebViewRequestProps;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;

public class BottomSheetTabs extends FrameLayout {

    private final Paint backgroundPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    public boolean drawTabs = true;
    public boolean doNotDismiss = false;

    private final ActionBarLayout actionBarLayout;

    private TabsAccessibilityHelper accessibilityHelper;

    public BottomSheetTabs(Context context, ActionBarLayout actionBarLayout) {
        super(context);
        this.actionBarLayout = actionBarLayout;

        setNavigationBarColor(Theme.getColor(Theme.key_windowBackgroundGray));

        accessibilityHelper = new TabsAccessibilityHelper(this);
        ViewCompat.setAccessibilityDelegate(this, accessibilityHelper);

        // Flash X: bring back minimized mini apps saved before a
        // process restart (descriptors only, no live WebView).
        ensureRestoredTabs(currentAccount);
        updateMultipleTitle();
        updateVisibility(false);
    }

    @Override
    protected boolean dispatchHoverEvent(MotionEvent event) {
        if (drawTabs && !getTabs().isEmpty() && accessibilityHelper != null && accessibilityHelper.dispatchHoverEvent(event)) {
            return true;
        }
        return super.dispatchHoverEvent(event);
    }

    public void openTab(WebTabData tab) {
        BaseFragment lastFragment = LaunchActivity.getLastFragment();
        if (lastFragment == null || lastFragment.getParentActivity() == null) return;
        if (lastFragment instanceof ChatActivity) {
            if (((ChatActivity) lastFragment).getChatActivityEnterView() != null) {
                ((ChatActivity) lastFragment).getChatActivityEnterView().closeKeyboard();
                ((ChatActivity) lastFragment).getChatActivityEnterView().hidePopup(true, false);
            }
        }
        if (tab.articleViewer != null) {
            BaseFragment fragment = actionBarLayout.getSheetFragment();
            final ArticleViewer articleViewer = tab.articleViewer;
            BottomSheetTabDialog.checkSheet(articleViewer.sheet);
            fragment.addSheet(articleViewer.sheet);
            articleViewer.sheet.reset();
            articleViewer.setParentActivity(fragment.getParentActivity(), fragment);
            articleViewer.sheet.attachInternal(fragment);
            articleViewer.sheet.animateOpen(true, true, null);
            removeTab(tab, false);
            return;
        }
        Utilities.Callback<BaseFragment> open = fragment -> {
            if (fragment == null) return;
            if (fragment instanceof ChatActivity) {
                if (((ChatActivity) fragment).getChatActivityEnterView() != null) {
                    ((ChatActivity) fragment).getChatActivityEnterView().closeKeyboard();
                    ((ChatActivity) fragment).getChatActivityEnterView().hidePopup(true, false);
                }
            }
            if (fragment.getContext() == null || fragment.getParentActivity() == null) {
                return;
            }
            if (tab.props != null && tab.props.botUser == null) {
                // Restored after a process restart: no live bot user.
                tab.props.botUser = MessagesController.getInstance(tab.props.currentAccount).getUser(tab.props.botId);
            }
            BotWebViewSheet sheet = new BotWebViewSheet(fragment.getContext(), fragment.getResourceProvider());
            sheet.setParentActivity(fragment.getParentActivity());
            if (sheet.restoreState(fragment, tab)) {
                removeTab(tab, false);
                sheet.show();
            }
        };
        open.run(lastFragment);
        if (tab.needsContext && (!(lastFragment instanceof ChatActivity) || ((ChatActivity) lastFragment).getDialogId() != tab.props.botId)) {
            doNotDismiss = true;
            BaseFragment chatActivity = ChatActivity.of(tab.props.botId);
            AndroidUtilities.runOnUIThread(() -> {
                lastFragment.presentFragment(chatActivity);
                doNotDismiss = false;
            }, 220);
        }
    }

    public WebTabData tryReopenTab(WebViewRequestProps props) {
        ArrayList<WebTabData> tabs = this.tabs.get(currentAccount);
        if (tabs == null) this.tabs.put(currentAccount, tabs = new ArrayList<>());

        if (props == null) return null;
        for (int i = 0; i < tabs.size(); ++i) {
            WebTabData tab = tabs.get(i);
            if (props.equals(tab.props)) {
                openTab(tab);
                return tab;
            }
        }
        return null;
    }

    public static String urlWithoutFragment(String url) {
        if (url == null) return null;
        int index = url.indexOf('#');
        if (index >= 0) return url.substring(0, index + 1);
        return url;
    }

    public WebTabData tryReopenTab(String url) {
        if (TextUtils.isEmpty(url)) return null;
        final ArrayList<WebTabData> tabs = getTabs();
        for (int i = 0; i < tabs.size(); ++i) {
            WebTabData tab = tabs.get(i);
            if (tab.articleViewer != null && !tab.articleViewer.pagesStack.isEmpty()) {
                Object lastPage = tab.articleViewer.pagesStack.get(tab.articleViewer.pagesStack.size() - 1);
                if (lastPage instanceof ArticleViewer.CachedWeb) {
                    ArticleViewer.CachedWeb web = (ArticleViewer.CachedWeb) lastPage;
                    BotWebViewContainer.MyWebView webView = web.webView;
                    if (webView == null && tab.articleViewer.pages != null && tab.articleViewer.pages[0] != null) {
                        webView = tab.articleViewer.pages[0].getWebView();
                    }
                    if (webView != null && TextUtils.equals(urlWithoutFragment(webView.canGoBack() ? webView.getUrl() : webView.getOpenURL()), urlWithoutFragment(url))) {
                        openTab(tab);
                        return tab;
                    }
                }
            }
        }
        return null;
    }

    public WebTabData tryReopenTab(TLRPC.WebPage webpage) {
        if (webpage == null) return null;
        final ArrayList<WebTabData> tabs = getTabs();
        for (int i = 0; i < tabs.size(); ++i) {
            WebTabData tab = tabs.get(i);
            if (tab.articleViewer != null && !tab.articleViewer.pagesStack.isEmpty()) {
                Object lastPage = tab.articleViewer.pagesStack.get(tab.articleViewer.pagesStack.size() - 1);
                if (lastPage instanceof TLRPC.WebPage) {
                    TLRPC.WebPage pageWebPage = (TLRPC.WebPage) lastPage;
                    if (pageWebPage != null && pageWebPage.id == webpage.id) {
                        openTab(tab);
                        return tab;
                    }
                }
            }
        }
        return null;
    }

    public WebTabData tryReopenTab(MessageObject messageObject) {
        if (messageObject == null) return null;
        if (messageObject.messageOwner == null) return null;
        if (messageObject.messageOwner.media == null) return null;
        if (messageObject.messageOwner.media.webpage == null) return null;
        return tryReopenTab(messageObject.messageOwner.media.webpage);
    }

    private int backgroundColor;
    private AnimatedColor backgroundColorAnimated = new AnimatedColor(this, 0, 200, CubicBezierInterpolator.EASE_OUT_QUINT);
    private int tabColor;
    private AnimatedColor tabColorAnimated = new AnimatedColor(this, 0, 200, CubicBezierInterpolator.EASE_OUT_QUINT);
    private boolean tabIsDark;
    private AnimatedFloat tabDarkAnimated = new AnimatedFloat(this, 0, 200, CubicBezierInterpolator.EASE_OUT_QUINT);

    public void setNavigationBarColor(int color) {
        setNavigationBarColor(color, true);
    }

    public void setNavigationBarColor(int color, boolean animated) {
        if (color != backgroundColor) {
            if (!actionBarLayout.startedTracking || actionBarLayout.animationInProgress) {
                animated = false;
            }
            backgroundColor = color;
            final boolean isDark = AndroidUtilities.computePerceivedBrightness(color) < .721f;
            tabColor = Theme.blendOver(color, Theme.multAlpha(0xFFFFFFFF, isDark ? .08f : .75f));
            tabIsDark = AndroidUtilities.computePerceivedBrightness(tabColor) < .721f;
            if (!animated) {
                backgroundColorAnimated.set(backgroundColor, true);
                tabColorAnimated.set(tabColor, true);
                tabDarkAnimated.set(tabIsDark, true);
            }
            invalidate();
        }
    }

    public int currentAccount = UserConfig.selectedAccount;
    public static final HashMap<Integer, ArrayList<WebTabData>> tabs = new HashMap<>();
    public static final HashMap<Integer, ArrayList<TabDrawable>> tabDrawables = new HashMap<>();

    public void updateCurrentAccount() {
        setCurrentAccount(UserConfig.selectedAccount);
    }

    public void setCurrentAccount(int account) {
        if (currentAccount != account) {
            currentAccount = account;

            ensureRestoredTabs(currentAccount);
            updateMultipleTitle();
            updateVisibility(false);
            invalidate();
        }
    }

    public boolean isExpanded() {
        return !getTabs().isEmpty();
    }

    public int getExpandedHeight() {
        final int count = getTabs().size();
        if (count == 0) {
            return 0;
        } else if (count == 1) {
            return dp(60);
        } else {
            return dp(68);
        }
    }

    public ArrayList<WebTabData> getTabs() {
        return getTabs(this.currentAccount);
    }

    public ArrayList<TabDrawable> getTabDrawables() {
        return getTabDrawables(this.currentAccount);
    }

    public ArrayList<WebTabData> getTabs(int currentAccount) {
        ArrayList<WebTabData> tabs = BottomSheetTabs.tabs.get(currentAccount);
        if (tabs == null) BottomSheetTabs.tabs.put(currentAccount, tabs = new ArrayList<>());
        return tabs;
    }

    public ArrayList<TabDrawable> getTabDrawables(int currentAccount) {
        ArrayList<TabDrawable> tabDrawables = BottomSheetTabs.tabDrawables.get(currentAccount);
        if (tabDrawables == null) BottomSheetTabs.tabDrawables.put(currentAccount, tabDrawables = new ArrayList<>());
        return tabDrawables;
    }

    public TabDrawable findTabDrawable(WebTabData tab) {
        final ArrayList<TabDrawable> tabDrawables = getTabDrawables();

        for (int i = 0; i < tabDrawables.size(); ++i) {
            if (tabDrawables.get(i).tab == tab) {
                return tabDrawables.get(i);
            }
        }
        return null;
    }

    public TabDrawable pushTab(WebTabData tab) {
        if (isMiniAppTab(tab)) {
            // One minimized tab per mini app: re-minimizing the same
            // app replaces its old tab instead of stacking duplicates.
            final ArrayList<WebTabData> existing = new ArrayList<>(getTabs());
            for (int i = 0; i < existing.size(); ++i) {
                WebTabData old = existing.get(i);
                if (old != tab && isMiniAppTab(old) && tab.props.equals(old.props)) {
                    removeTab(currentAccount, old, true, false);
                }
            }
            // Paused while minimized (also done in saveState; kept here
            // so every entry into the bar is covered). Timers are NOT
            // pauseTimers(): that is process-global for all WebViews.
            if (tab.webView != null) {
                tab.webView.onPause();
            }
            if (tab.sensors != null) {
                tab.sensors.pause();
            }
        }
        TabDrawable tabDrawable = addTab(tab, true);
        if (isMiniAppTab(tab)) {
            enforceMiniAppTabsLimit(tab);
            persistTabs(currentAccount);
        }
        return tabDrawable;
    }

    private TabDrawable addTab(WebTabData tab, boolean animated) {
        final ArrayList<WebTabData> tabs = getTabs();
        final ArrayList<TabDrawable> tabDrawables = getTabDrawables();

        TabDrawable tabDrawable = new TabDrawable(this, tab);
        tabDrawable.animatedPosition.set(-1, true);
        tabDrawable.animatedAlpha.set(0, true);
        tabDrawables.add(tabDrawable);

        tabs.add(0, tab);
        for (int i = 0; i < tabDrawables.size(); ++i) {
            TabDrawable drawable = tabDrawables.get(i);
            final int index = tabs.indexOf(drawable.tab);
            drawable.index = index;
            if (index >= 0) {
                drawable.position = index;
            }
        }
        updateMultipleTitle();

        updateVisibility(animated);

        invalidate();
        if (accessibilityHelper != null) {
            accessibilityHelper.invalidateRoot();
        }
        return tabDrawable;
    }

    // ---------- Flash X mini apps: limit + restart persistence ----------
    // The bar, cards, shape and animation above are the original
    // Telegram ones. What upstream does not have: a cap on minimized
    // mini apps and any survival across a process restart (tabs are a
    // static in-memory map holding live WebViews). Below adds only
    // that, with the limit owned by the server/Admin.

    private static final HashSet<Integer> restoredAccounts = new HashSet<>();

    static boolean isMiniAppTab(WebTabData tab) {
        return tab != null && tab.articleViewer == null && tab.props != null;
    }

    private static boolean isPersistableTab(WebTabData tab) {
        // Guard (chat-join) web views are bound to a one-time query_id;
        // restoring one after a restart could only fail, so it is not
        // persisted. Everything else re-requests a fresh URL/init data
        // from the server on open, exactly like restoreState with a
        // null WebView already does upstream.
        return isMiniAppTab(tab)
                && tab.props.type != BotWebViewSheet.TYPE_WEB_VIEW_GUARD;
    }

    /** Admin limit: app_limits.miniapp_minimized_max -> mini_app_tabs_limit_*. */
    static int miniAppTabsLimit(int account) {
        try {
            boolean premium = UserConfig.getInstance(account).isPremium();
            int value = premium
                    ? MessagesController.getInstance(account).config.miniAppTabsLimitPremium.get()
                    : MessagesController.getInstance(account).config.miniAppTabsLimitDefault.get();
            return Math.max(1, Math.min(12, value));
        } catch (Exception e) {
            FileLog.e(e);
            return 5;
        }
    }

    private void enforceMiniAppTabsLimit(WebTabData keep) {
        final int limit = miniAppTabsLimit(currentAccount);
        while (true) {
            final ArrayList<WebTabData> tabs = getTabs();
            int miniCount = 0;
            WebTabData victim = null;
            // Index 0 is the newest; evict the oldest first. A tab whose
            // app asked for close confirmation is never evicted silently,
            // and the just-minimized tab is never the victim; if every
            // older tab needs confirmation the bar temporarily exceeds
            // the limit rather than destroying unsaved state.
            for (int i = tabs.size() - 1; i >= 0; --i) {
                WebTabData tab = tabs.get(i);
                if (!isMiniAppTab(tab)) {
                    continue;
                }
                miniCount++;
                if (victim == null && tab != keep && !tab.confirmDismiss) {
                    victim = tab;
                }
            }
            if (miniCount <= limit || victim == null) {
                return;
            }
            removeTab(currentAccount, victim, true, false);
        }
    }

    private static SharedPreferences miniAppTabsPrefs() {
        return ApplicationLoader.applicationContext
                .getSharedPreferences("flash_mini_app_tabs", Context.MODE_PRIVATE);
    }

    /**
     * Persist minimal session descriptors (never WebView internals,
     * never the loaded URL/init data, never query_id) so the bar can
     * be rebuilt after a process restart. Opening a restored tab
     * re-requests the mini app from the server; in-page JS state,
     * scroll and form input do not survive a restart, while the
     * WebView profile's own localStorage/cookies do (same app data).
     */
    private void persistTabs(int account) {
        try {
            long owner = UserConfig.getInstance(account).getClientUserId();
            if (owner == 0) {
                return;
            }
            JSONArray array = new JSONArray();
            final ArrayList<WebTabData> tabs = getTabs(account);
            for (int i = 0; i < tabs.size(); ++i) {
                WebTabData tab = tabs.get(i);
                if (isPersistableTab(tab)) {
                    array.put(tabDescriptor(tab));
                }
            }
            JSONObject root = new JSONObject();
            root.put("owner", owner);
            root.put("tabs", array);
            miniAppTabsPrefs().edit()
                    .putString("tabs_" + account, root.toString())
                    .apply();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static JSONObject tabDescriptor(WebTabData tab) throws Exception {
        WebViewRequestProps p = tab.props;
        JSONObject o = new JSONObject();
        o.put("peerId", p.peerId);
        o.put("botId", p.botId);
        if (p.buttonText != null) o.put("buttonText", p.buttonText);
        if (p.buttonUrl != null) o.put("buttonUrl", p.buttonUrl);
        o.put("type", p.type);
        o.put("replyToMsgId", p.replyToMsgId);
        o.put("monoforumTopicId", p.monoforumTopicId);
        o.put("silent", p.silent);
        o.put("appId", p.app != null ? p.app.id : p.appId);
        o.put("appAccessHash", p.app != null ? p.app.access_hash : p.appAccessHash);
        o.put("allowWrite", p.allowWrite);
        if (p.startParam != null) o.put("startParam", p.startParam);
        o.put("flags", p.flags);
        o.put("compact", p.compact);
        o.put("fullscreen", p.fullscreen);
        String title = tab.getTitle();
        if (!TextUtils.isEmpty(title)) o.put("title", title);
        o.put("expanded", tab.expanded);
        if (tab.expandedOffset != Float.MAX_VALUE) {
            o.put("expandedOffset", (double) tab.expandedOffset);
        }
        o.put("fullsize", tab.fullsize);
        o.put("needsContext", tab.needsContext);
        o.put("confirmDismiss", tab.confirmDismiss);
        o.put("allowSwipes", tab.allowSwipes);
        o.put("backButton", tab.backButton);
        o.put("settings", tab.settings);
        o.put("tabFullscreen", tab.fullscreen);
        o.put("fullscreenBlur", tab.fullscreenBlur);
        o.put("actionBarColor", tab.actionBarColor);
        o.put("actionBarColorKey", tab.actionBarColorKey);
        o.put("overrideActionBarColor", tab.overrideActionBarColor);
        o.put("overrideBackgroundColor", tab.overrideBackgroundColor);
        o.put("backgroundColor", tab.backgroundColor);
        o.put("navigationBarColor", tab.navigationBarColor);
        return o;
    }

    private static String optStringOrNull(JSONObject o, String key) {
        String value = o.optString(key, null);
        return TextUtils.isEmpty(value) || "null".equals(value) ? null : value;
    }

    private static WebTabData tabFromDescriptor(int account, JSONObject o) {
        if (o == null) {
            return null;
        }
        int type = o.optInt("type", -1);
        if (type < 0 || type > BotWebViewSheet.TYPE_FAKE_WEB_VIEW
                || type == BotWebViewSheet.TYPE_WEB_VIEW_GUARD) {
            return null;
        }
        WebViewRequestProps p = WebViewRequestProps.of(
                account,
                o.optLong("peerId"),
                o.optLong("botId"),
                optStringOrNull(o, "buttonText"),
                optStringOrNull(o, "buttonUrl"),
                type,
                o.optInt("replyToMsgId"),
                o.optLong("monoforumTopicId"),
                o.optBoolean("silent"),
                null,
                o.optBoolean("allowWrite"),
                optStringOrNull(o, "startParam"),
                null,
                o.optInt("flags"),
                o.optBoolean("compact"),
                o.optBoolean("fullscreen"));
        p.appId = o.optLong("appId");
        p.appAccessHash = o.optLong("appAccessHash");
        if (type == BotWebViewSheet.TYPE_WEB_VIEW_BOT_APP && p.appId == 0) {
            return null;
        }
        if (p.botId == 0 && type != BotWebViewSheet.TYPE_FAKE_WEB_VIEW) {
            return null;
        }
        WebTabData tab = new WebTabData();
        tab.props = p;
        tab.title = optStringOrNull(o, "title");
        tab.expanded = o.optBoolean("expanded");
        tab.expandedOffset = o.has("expandedOffset")
                ? (float) o.optDouble("expandedOffset") : Float.MAX_VALUE;
        tab.fullsize = o.optBoolean("fullsize");
        tab.needsContext = o.optBoolean("needsContext");
        tab.confirmDismiss = o.optBoolean("confirmDismiss");
        tab.allowSwipes = o.optBoolean("allowSwipes", true);
        tab.backButton = o.optBoolean("backButton");
        tab.settings = o.optBoolean("settings");
        tab.fullscreen = o.optBoolean("tabFullscreen");
        tab.fullscreenBlur = o.optBoolean("fullscreenBlur");
        tab.actionBarColor = o.optInt("actionBarColor");
        tab.actionBarColorKey = o.optInt("actionBarColorKey", -1);
        tab.overrideActionBarColor = o.optBoolean("overrideActionBarColor");
        tab.overrideBackgroundColor = o.optBoolean("overrideBackgroundColor");
        tab.backgroundColor = o.optInt("backgroundColor");
        tab.navigationBarColor = o.optInt("navigationBarColor");
        // tab.webView stays null: restoreState re-requests the app.
        return tab;
    }

    private void ensureRestoredTabs(int account) {
        if (restoredAccounts.contains(account)) {
            return;
        }
        final long owner;
        try {
            owner = UserConfig.getInstance(account).getClientUserId();
        } catch (Exception e) {
            FileLog.e(e);
            return;
        }
        if (owner == 0) {
            return; // account not loaded yet; retried on account switch
        }
        final ArrayList<WebTabData> tabs = getTabs(account);
        for (int i = 0; i < tabs.size(); ++i) {
            if (isMiniAppTab(tabs.get(i))) {
                // Live tabs in memory are authoritative for this process.
                restoredAccounts.add(account);
                return;
            }
        }
        restoredAccounts.add(account);
        try {
            String saved = miniAppTabsPrefs().getString("tabs_" + account, null);
            if (TextUtils.isEmpty(saved)) {
                return;
            }
            JSONObject root = new JSONObject(saved);
            if (root.optLong("owner") != owner) {
                // Different user in this account slot: never resurrect
                // another user's mini apps.
                miniAppTabsPrefs().edit().remove("tabs_" + account).apply();
                return;
            }
            JSONArray array = root.optJSONArray("tabs");
            if (array == null || array.length() == 0) {
                return;
            }
            final int count = Math.min(array.length(), miniAppTabsLimit(account));
            // Saved newest-first; addTab inserts at 0, so add reversed.
            for (int i = count - 1; i >= 0; --i) {
                WebTabData tab = tabFromDescriptor(account, array.optJSONObject(i));
                if (tab != null) {
                    addTab(tab, false);
                }
            }
            final ArrayList<TabDrawable> drawables = getTabDrawables(account);
            for (int i = 0; i < drawables.size(); ++i) {
                TabDrawable drawable = drawables.get(i);
                if (drawable.index >= 0) {
                    drawable.animatedPosition.set(drawable.index, true);
                    drawable.animatedAlpha.set(1f, true);
                }
            }
            updateMultipleTitle();
            updateVisibility(false);
            invalidate();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    @Override
    protected boolean verifyDrawable(@NonNull Drawable who) {
        return super.verifyDrawable(who) || true;
    }

    private static TextPaint textPaint;
    private static TextPaint getTextPaint() {
        if (textPaint == null) {
            textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            textPaint.setTypeface(AndroidUtilities.bold());
            textPaint.setTextSize(AndroidUtilities.dp(17));
        }
        return textPaint;
    }

    private void updateMultipleTitle() {
        final ArrayList<WebTabData> tabs = getTabs();
        final ArrayList<TabDrawable> tabDrawables = getTabDrawables();

        CharSequence title = null;
        for (int i = 0; i < tabDrawables.size(); ++i) {
            TabDrawable drawable = tabDrawables.get(i);

            if (tabs.size() > 1 && drawable.position == 0) {
                title = LocaleController.formatPluralString("BotMoreTabs", tabs.size() - 1, drawable.tab.getTitle());
                title = Emoji.replaceEmoji(title, getTextPaint().getFontMetricsInt(), false);
                drawable.setOverrideTitle(title);
            } else {
                title = drawable.tab.getTitle();
                title = Emoji.replaceEmoji(title, getTextPaint().getFontMetricsInt(), false);
                drawable.setOverrideTitle(null);
            }
        }

        if (tabs.isEmpty()) {
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            setContentDescription(LocaleController.formatString(R.string.AccDescrTabs, ""));
        } else {
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
            setContentDescription(LocaleController.formatString(R.string.AccDescrTabs, title == null ? "" : title));
        }
    }

    public boolean removeAll() {
        final ArrayList<WebTabData> tabs = getTabs();
        // Flash X: upstream close-all destroyed every tab silently,
        // including mini apps that asked for close confirmation
        // (web_app_setup_closing_behavior). Confirm with the original
        // dialog/strings first; cancelling keeps every tab.
        for (int i = 0; i < tabs.size(); ++i) {
            WebTabData tab = tabs.get(i);
            if (isMiniAppTab(tab) && tab.confirmDismiss) {
                String botName = null;
                TLRPC.User user = MessagesController.getInstance(tab.props.currentAccount).getUser(tab.props.botId);
                if (user != null) {
                    botName = ContactsController.formatName(user.first_name, user.last_name);
                } else if (tab.props.type == BotWebViewSheet.TYPE_FAKE_WEB_VIEW) {
                    botName = tab.props.buttonText;
                }
                AlertDialog dialog = new AlertDialog.Builder(getContext())
                        .setTitle(botName)
                        .setMessage(getString(R.string.BotWebViewChangesMayNotBeSaved))
                        .setPositiveButton(getString(R.string.BotWebViewCloseAnyway), (d, w) -> removeAllInternal())
                        .setNegativeButton(getString(R.string.Cancel), null)
                        .create();
                dialog.show();
                TextView textView = (TextView) dialog.getButton(AlertDialog.BUTTON_POSITIVE);
                ThemeBind.textColor(textView, Theme.key_text_RedBold);
                return false;
            }
        }
        return removeAllInternal();
    }

    private boolean removeAllInternal() {
        final ArrayList<WebTabData> tabs = getTabs();
        final ArrayList<TabDrawable> tabDrawables = getTabDrawables();

        for (int i = 0; i < tabs.size(); ++i) {
            tabs.get(i).destroy();
        }
        tabs.clear();
        for (int i = 0; i < tabDrawables.size(); ++i) {
            TabDrawable drawable = tabDrawables.get(i);
            drawable.index = -1;
        }
        updateMultipleTitle();
        updateVisibility(true);
        invalidate();
        persistTabs(currentAccount);
        return tabs.isEmpty();
    }

    public boolean tryRemoveTabWith(ArticleViewer articleViewer) {
        for (int account = 0; account < this.tabs.size(); ++account) {
            ArrayList<WebTabData> tabs = this.tabs.get(account);
            if (tabs != null) {
                for (WebTabData tab : tabs) {
                    if (tab.articleViewer == articleViewer) {
                        return removeTab(account, tab, true);
                    }
                }
            }
        }
        return false;
    }

    public void removeTab(WebTabData tab, Utilities.Callback<Boolean> callback) {
        if (tab == null) {
            callback.run(true);
            return;
        }
        if (!tab.confirmDismiss) {
            removeTab(tab, true);
            callback.run(true);
            return;
        }

        String botName = null;
        TLRPC.User user = MessagesController.getInstance(tab.props.currentAccount).getUser(tab.props.botId);
        if (user != null) {
            botName = ContactsController.formatName(user.first_name, user.last_name);
        } else if (tab.props.type == BotWebViewSheet.TYPE_FAKE_WEB_VIEW) {
            botName = tab.props.buttonText;
        }

        final boolean[] clicked = new boolean[] { false };
        final AlertDialog[] dialog = new AlertDialog[1];
        dialog[0] = new AlertDialog.Builder(getContext())
            .setTitle(botName)
            .setMessage(getString(R.string.BotWebViewChangesMayNotBeSaved))
            .setPositiveButton(getString(R.string.BotWebViewCloseAnyway), (d, w) -> {
                clicked[0] = true;
                removeTab(tab, true);
                callback.run(true);
                dialog[0].dismiss();
            })
            .setNegativeButton(getString(R.string.Cancel), (d, w) -> {
                clicked[0] = true;
                callback.run(false);
                dialog[0].dismiss();
            })
            .create();
        dialog[0].setOnDismissListener(v -> {
            if (!clicked[0]) {
                callback.run(false);
                clicked[0] = true;
            }
        });
        dialog[0].show();
        TextView textView = (TextView) dialog[0].getButton(AlertDialog.BUTTON_POSITIVE);
        ThemeBind.textColor(textView, Theme.key_text_RedBold);
    }

    public boolean removeTab(WebTabData tab, boolean destroy) {
        return removeTab(currentAccount, tab, destroy);
    }

    public boolean removeTab(int currentAccount, WebTabData tab, boolean destroy) {
        return removeTab(currentAccount, tab, destroy, true);
    }

    private boolean removeTab(int currentAccount, WebTabData tab, boolean destroy, boolean persist) {
        final ArrayList<WebTabData> tabs = getTabs(currentAccount);
        final ArrayList<TabDrawable> tabDrawables = getTabDrawables(currentAccount);

        tabs.remove(tab);
        if (destroy) {
            tab.destroy();
        }
        for (int i = 0; i < tabDrawables.size(); ++i) {
            TabDrawable drawable = tabDrawables.get(i);
            final int index = tabs.indexOf(drawable.tab);
            drawable.index = index;
            if (index >= 0) {
                drawable.position = index;
            }
        }
        updateMultipleTitle();
        final ArrayList<TabDrawable> finalTabDrawables = tabDrawables;
        AndroidUtilities.runOnUIThread(() -> {
            for (int i = 0; i < finalTabDrawables.size(); ++i) {
                TabDrawable drawable = finalTabDrawables.get(i);
                if (drawable.tab == tab) {
                    finalTabDrawables.remove(i);
                    i--;
                }
            }
            invalidate();
        }, 320);
        updateVisibility(true);
        invalidate();
        if (accessibilityHelper != null) {
            accessibilityHelper.invalidateRoot();
        }
        if (persist && isMiniAppTab(tab)) {
            persistTabs(currentAccount);
        }
        return tabs.isEmpty();
    }

    private boolean closeRippleHit;
    private boolean hit;

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        return touchEvent(event.getAction(), event.getX(), event.getY()) || super.onTouchEvent(event);
    }

    public boolean touchEvent(int action, float x, float y) {
        final ArrayList<WebTabData> tabs = getTabs();
        final ArrayList<TabDrawable> tabDrawables = getTabDrawables();

        if (drawTabs) {
            WebTabData lastTab = tabs.isEmpty() ? null : tabs.get(0);
            TabDrawable drawable = findTabDrawable(lastTab);

            if (drawable != null) {
                getTabBounds(rect, drawable.getPosition());
                if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) {
                    closeRippleHit = drawable.closeRipple.getBounds().contains((int) (x - rect.left), (int) (y - rect.centerY()));
                    hit = !closeRippleHit && rect.contains(x, y);
                    drawable.closeRipple.setState(closeRippleHit ? new int[]{android.R.attr.state_pressed, android.R.attr.state_enabled} : new int[] {});
                } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    if (hit && action == MotionEvent.ACTION_UP) {
                        click();
                    } else if (closeRippleHit && action == MotionEvent.ACTION_UP) {
                        removeTab(lastTab, success -> {});
                    }
                    closeRippleHit = false;
                    hit = false;
                    drawable.closeRipple.setState(new int[] {});
                }
                for (int i = 0; i < tabDrawables.size(); ++i) {
                    if (tabDrawables.get(i) != drawable) {
                        tabDrawables.get(i).closeRipple.setState(new int[] {});
                    }
                }
            } else {
                hit = false;
                closeRippleHit = false;
            }
        } else {
            hit = false;
            closeRippleHit = false;
        }
        return hit || closeRippleHit;
    }

    public void click() {
        final ArrayList<WebTabData> tabs = getTabs();

        final int count = tabs.size();
        if (count == 0) return;
        WebTabData lastTab = tabs.get(tabs.size() - 1);
        BottomSheetTabsOverlay overlay = LaunchActivity.instance == null ? null : LaunchActivity.instance.getBottomSheetTabsOverlay();
        if (overlay != null) {
            overlay.stopAnimations();
        }

        if (count == 1 || overlay == null) {
            openTab(lastTab);
        } else {
            overlay.openTabsView();
        }
    }

    private final RectF rect = new RectF();

    @Override
    protected void dispatchDraw(Canvas canvas) {
        final ArrayList<WebTabData> tabs = getTabs();
        final ArrayList<TabDrawable> tabDrawables = getTabDrawables();

        if (bottomTabsProgress <= 0) {
            return;
        }

        backgroundPaint.setColor(backgroundColorAnimated.set(backgroundColor));
        // canvas.drawRect(0, 0, getWidth(), getHeight(), backgroundPaint);
        super.dispatchDraw(canvas);

        final int tabColor = tabColorAnimated.set(this.tabColor);
        final float tabIsDark = tabDarkAnimated.set(this.tabIsDark);
        if (drawTabs) {
            for (int i = 0; i < tabDrawables.size(); ++i) {
                final TabDrawable drawable = tabDrawables.get(i);
                float position = drawable.getPosition();
                float alpha = drawable.getAlpha();

                if (alpha <= 0) continue;
                if (position > 1.99f) continue;

                getTabBounds(rect, position);
                drawable.setExpandProgress(0f);
                drawable.setBackgroundColor(tabColor, tabIsDark > .5f);
                drawable.draw(canvas, rect, dp(18), alpha, 1f);
            }
        }
    }

    public Paint getBackgroundPaint() {
        return backgroundPaint;
    }

    public void setupTab(TabDrawable drawable) {
        final int tabColor = tabColorAnimated.set(this.tabColor);
        final float tabIsDark = tabDarkAnimated.set(this.tabIsDark);
        drawable.setExpandProgress(0f);
        drawable.setBackgroundColor(tabColor, tabIsDark > .5f);
    }

    public void getTabBounds(RectF rect, float position) {
        rect.set(dp(4), getHeight() - dp(4) - dp(50), getWidth() - dp(4), getHeight() - dp(4));
        rect.offset(0, position * -dp(8));
        final float s = lerp(1f, .95f, Math.abs(position));
        final float cx = rect.centerX(), cy = rect.centerY(), w = rect.width(), h = rect.height();
        rect.left = cx - w / 2f * s;
        rect.right = cx + w / 2f * s;
        rect.top = cy - h / 2f * s;
        rect.bottom = cy + h / 2f * s;
    }

    private static final int VV_TAB = 1;
    private static final int VV_CLOSE = 2;

    private class TabsAccessibilityHelper extends ExploreByTouchHelper {

        private final RectF tmpRectF = new RectF();
        private final Rect tmpRect = new Rect();

        public TabsAccessibilityHelper(@NonNull View host) {
            super(host);
        }

        @Override
        protected int getVirtualViewAt(float x, float y) {
            if (!drawTabs) return HOST_ID;
            final ArrayList<WebTabData> tabs = getTabs();
            if (tabs.isEmpty()) return HOST_ID;
            final WebTabData lastTab = tabs.get(0);
            final TabDrawable drawable = findTabDrawable(lastTab);
            if (drawable == null) return HOST_ID;
            getTabBounds(tmpRectF, drawable.getPosition());
            final Rect closeBounds = drawable.closeRipple.getBounds();
            if (!closeBounds.isEmpty() && closeBounds.contains((int) (x - tmpRectF.left), (int) (y - tmpRectF.centerY()))) {
                return VV_CLOSE;
            }
            if (tmpRectF.contains(x, y)) {
                return VV_TAB;
            }
            return HOST_ID;
        }

        @Override
        protected void getVisibleVirtualViews(List<Integer> list) {
            if (!drawTabs) return;
            final ArrayList<WebTabData> tabs = getTabs();
            if (tabs.isEmpty()) return;
            final TabDrawable drawable = findTabDrawable(tabs.get(0));
            if (drawable == null) return;
            list.add(VV_TAB);
            list.add(VV_CLOSE);
        }

        @Override
        protected void onPopulateNodeForVirtualView(int id, @NonNull AccessibilityNodeInfoCompat info) {
            final ArrayList<WebTabData> tabs = getTabs();
            final WebTabData lastTab = tabs.isEmpty() ? null : tabs.get(0);
            final TabDrawable drawable = lastTab == null ? null : findTabDrawable(lastTab);
            info.setClassName("android.widget.Button");
            info.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK);
            if (drawable == null) {
                tmpRect.set(0, 0, 1, 1);
                info.setBoundsInParent(tmpRect);
                info.setContentDescription("");
                info.setVisibleToUser(false);
                return;
            }
            getTabBounds(tmpRectF, drawable.getPosition());
            final String tabTitle = lastTab.getTitle() == null ? "" : lastTab.getTitle();
            if (id == VV_CLOSE) {
                final Rect closeBounds = drawable.closeRipple.getBounds();
                final int left = (int) (tmpRectF.left + closeBounds.left);
                final int top = (int) (tmpRectF.centerY() + closeBounds.top);
                final int right = (int) (tmpRectF.left + closeBounds.right);
                final int bottom = (int) (tmpRectF.centerY() + closeBounds.bottom);
                tmpRect.set(left, top, right, bottom);
                info.setBoundsInParent(tmpRect);
                info.setContentDescription(TextUtils.isEmpty(tabTitle)
                        ? getString(R.string.Close)
                        : getString(R.string.Close) + ", " + tabTitle);
            } else {
                tmpRect.set((int) tmpRectF.left, (int) tmpRectF.top, (int) tmpRectF.right, (int) tmpRectF.bottom);
                info.setBoundsInParent(tmpRect);
                info.setContentDescription(TextUtils.isEmpty(tabTitle)
                        ? getString(R.string.Open)
                        : getString(R.string.Open) + ", " + tabTitle);
            }
        }

        @Override
        protected boolean onPerformActionForVirtualView(int id, int action, @Nullable Bundle args) {
            if (action != AccessibilityNodeInfoCompat.ACTION_CLICK) return false;
            final ArrayList<WebTabData> tabs = getTabs();
            if (tabs.isEmpty()) return false;
            final WebTabData lastTab = tabs.get(0);
            if (id == VV_TAB) {
                click();
                return true;
            } else if (id == VV_CLOSE) {
                removeTab(lastTab, success -> {});
                return true;
            }
            return false;
        }
    }


    public static class TabDrawable {

        public final WebTabData tab;
        public final View parentView;

        private int position;
        public int index;
        public final AnimatedFloat animatedPosition;
        public final AnimatedFloat animatedAlpha;

        private final Paint backgroundPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint progressPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint faviconPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);

        public int closeRippleColor;
        public final Drawable closeRipple = Theme.createSelectorDrawable(0x30ffffff, Theme.RIPPLE_MASK_CIRCLE_20DP);

        private boolean tabColorOverride;
        private int backgroundColor, tabColor;
        private boolean backgroundIsDark, tabIsDark;

        private float progress;

        private Bitmap favicon;
        private Drawable iconDrawable;
        private int iconDrawableColor = Color.WHITE;
        private final Text title;
        private Text overrideTitle;

        public TabDrawable(View view, WebTabData tab) {
            parentView = view;
            this.tab = tab;
            closeRipple.setCallback(view);

            iconPaint.setStyle(Paint.Style.STROKE);
            iconPaint.setStrokeJoin(Paint.Join.ROUND);
            iconPaint.setStrokeCap(Paint.Cap.ROUND);

            animatedPosition = new AnimatedFloat(view, 320, CubicBezierInterpolator.EASE_OUT_QUINT);
            animatedAlpha = new AnimatedFloat(view, 320, CubicBezierInterpolator.EASE_OUT_QUINT);

            this.favicon = tab.favicon;
            CharSequence title = Emoji.replaceEmoji(tab.getTitle(), getTextPaint().getFontMetricsInt(), false);
            this.title = new Text(title, 17, AndroidUtilities.bold());
            this.tabColor = tab.actionBarColor;
            this.tabIsDark = AndroidUtilities.computePerceivedBrightness(tabColor) < .721f;
            if (tab.isArticle()) {
                iconDrawable = view.getContext().getResources().getDrawable(R.drawable.msg_instant).mutate();
            }
            progress = tab.articleProgress;

            closePath.rewind();
            closePath.moveTo(0, 0);
            closePath.lineTo(dp(12), dp(12));
            closePath.moveTo(dp(12), 0);
            closePath.lineTo(0, dp(12));

            expandPath.rewind();
            expandPath.moveTo(0, dp(6.33f) / 2f);
            expandPath.lineTo(dp(12.66f) / 2f, -dp(6.33f) / 2f);
            expandPath.lineTo(dp(12.66f), dp(6.33f) / 2f);
        }

        public void setOverrideTitle(CharSequence title) {
            if (title == null) {
                overrideTitle = null;
            } else {
                overrideTitle = new Text(title, 17, AndroidUtilities.bold());
            }
        }

        public float getPosition() {
            return index < 0 ? position : animatedPosition.set(position);
        }

        public float getAlpha() {
            final float position = getPosition();
            float positionalpha;
            if (position < 0)
                positionalpha = 1f + position;
            else if (position >= 0 && position < 1)
                positionalpha = lerp(1f, .87f, position);
            else
                positionalpha = .87f * (1f - Math.min(1, position - 1));
            return positionalpha * animatedAlpha.set(index >= 0);
        }

        public void setBackgroundColor(int color, boolean isDark) {
            backgroundColor = color;
            backgroundIsDark = isDark;
        }

        public void setOnCloseClick(Runnable listener) {

        }

        public void setOnExpandClick(Runnable listener) {

        }

        private float expandProgress;
        public void setExpandProgress(float expandProgress) {
            this.expandProgress = expandProgress;
        }

        private final float[] radii = new float[8];
        private final Path rectPath = new Path();
        private final Path closePath = new Path();
        private final Path expandPath = new Path();

        public void draw(Canvas canvas, RectF bounds, float r, float alpha, float contentAlpha) {
            final int backgroundColor = ColorUtils.blendARGB(this.backgroundColor, this.tabColor, expandProgress);
            backgroundPaint.setColor(backgroundColor);
            backgroundPaint.setAlpha((int) (0xFF * alpha));
            backgroundPaint.setShadowLayer(dp(2.33f), 0, dp(1), Theme.multAlpha(0x10000000, alpha));

            radii[0] = radii[1] = radii[2] = radii[3] = r;
            radii[4] = radii[5] = radii[6] = radii[7] = lerp(r, 0, expandProgress);
            rectPath.rewind();
            rectPath.addRoundRect(bounds, radii, Path.Direction.CW);
            canvas.drawPath(rectPath, backgroundPaint);

            if (progress > 0 && expandProgress > 0 && alpha > 0) {
                canvas.save();
                canvas.clipPath(rectPath);
                progressPaint.setColor(Theme.multAlpha(AndroidUtilities.computePerceivedBrightness(backgroundColor) > .721f ? Color.BLACK : Color.WHITE, .07f * alpha * expandProgress));
                canvas.drawRect(bounds.left, bounds.top, bounds.left + bounds.width() * progress, bounds.bottom, progressPaint);
                canvas.restore();
            }

            final float isDark = lerp(backgroundIsDark ? 1f : 0f, tabIsDark ? 1f : 0f, expandProgress);
            final int iconColor = ColorUtils.blendARGB(0xFF000000, 0xFFFFFFFF, isDark);

            iconPaint.setColor(iconColor);
            iconPaint.setStrokeWidth(dp(2));

            canvas.save();
            canvas.translate(bounds.left, bounds.centerY());
            int rippleColor = ColorUtils.blendARGB(0x20FFFFFF, 0x20FFFFFF, isDark);
            closeRipple.setBounds(
                (int) (dp(25) + -dp(25)),
                (int) ( + -dp(25)),
                (int) (dp(25) + dp(25)),
                (int) ( + dp(25))
            );
            if (closeRippleColor != rippleColor) {
                Theme.setSelectorDrawableColor(closeRipple, closeRippleColor = rippleColor, false);
            }
            closeRipple.draw(canvas);
            canvas.restore();

            canvas.save();
            canvas.translate(bounds.left + dp(22 - 4), bounds.centerY() - dp(6));
            iconPaint.setAlpha((int) (0xFF * alpha * contentAlpha));
            canvas.drawPath(closePath, iconPaint);
            canvas.restore();

            canvas.save();
            canvas.translate(bounds.right - dp(22 - 4 + 12.66f), bounds.centerY());
            iconPaint.setAlpha((int) (0xFF * alpha * contentAlpha * (1f - expandProgress)));
            canvas.drawPath(expandPath, iconPaint);
            canvas.restore();

            int leftPadding = 0;
            if (favicon != null) {
                final int sz = dp(24);

                canvas.save();
                AndroidUtilities.rectTmp2.set(
                    (int) (bounds.left + dp(56)),
                    (int) (bounds.centerY() - sz / 2f),
                    (int) (bounds.left + dp(56) + sz),
                    (int) (bounds.centerY() + sz / 2f)
                );
                faviconPaint.setAlpha((int) (0xFF * alpha * contentAlpha));
                canvas.drawBitmap(favicon, null, AndroidUtilities.rectTmp2, faviconPaint);
                canvas.restore();

                leftPadding = sz + dp(4);
            } else if (iconDrawable != null) {
                final int sz = dp(24);

                final int h = sz;
                final int w = (int) (sz / (float) iconDrawable.getIntrinsicHeight() * iconDrawable.getIntrinsicWidth());
                final float s = .7f;

                AndroidUtilities.rectTmp2.set(
                    (int) (bounds.left + dp(56)),
                    (int) (bounds.centerY() - h / 2f * s),
                    (int) (bounds.left + dp(56) + w * s),
                    (int) (bounds.centerY() + h / 2f * s)
                );
                if (iconColor != iconDrawableColor) {
                    iconDrawable.setColorFilter(new PorterDuffColorFilter(iconDrawableColor = iconColor, PorterDuff.Mode.SRC_IN));
                }
                iconDrawable.setAlpha((int) (0xFF * alpha * contentAlpha));
                iconDrawable.setBounds(AndroidUtilities.rectTmp2);
                iconDrawable.draw(canvas);

                leftPadding = w - dp(2);
            }

            if (overrideTitle != null) {
                overrideTitle
                    .ellipsize((int) (bounds.width() - dp(100) - leftPadding))
                    .draw(canvas, bounds.left + dp(60) + leftPadding, bounds.centerY(), iconColor, (1f - expandProgress) * alpha * contentAlpha);
            }
            title
                .ellipsize((int) (bounds.width() - dp(100) - leftPadding))
                .draw(canvas, bounds.left + dp(60) + leftPadding, bounds.centerY(), iconColor, (overrideTitle == null ? 1f : expandProgress) * alpha * contentAlpha);
        }

    }

    public static class WebTabData {

        public WebViewRequestProps props;
        public Bundle webViewState;
        public BotWebViewContainer.MyWebView webView;
        public View view2;
        public Object proxy;
        public boolean sameOrigin;
        public String trustedOrigin;
        public int viewWidth, viewHeight;
        public int viewScroll;
        public boolean expanded;
        public float expandedOffset = Float.MAX_VALUE;
        public boolean allowSwipes = true;

        public Bitmap previewBitmap;
        public Object previewNode;

        public boolean overrideActionBarColor;
        public boolean overrideBackgroundColor;
        public int actionBarColorKey;
        public int actionBarColor;
        public int backgroundColor;

        public int navigationBarColor;

        public boolean ready;
        public boolean backButton;
        public boolean settings;
        public BotWebViewAttachedSheet.MainButtonSettings main;
        public BotButtons.ButtonsState buttons;
        public String lastUrl;
        public boolean confirmDismiss;

        public boolean fullscreen;
        public boolean fullscreenBlur;
        public boolean fullsize;
        public boolean needsContext;

        public boolean themeIsDark;

        public boolean isWeb;
        public String title;
        public Bitmap favicon;
        public String startUrl;
        public String currentUrl;

        public boolean error;
        public int errorCode;
        public String errorDescription;

        public float articleProgress;
        public ArticleViewer articleViewer;

        public BotSensors sensors;

        public boolean orientationLocked;

        public long getBotId() {
            if (props == null) return 0;
            return props.botId;
        }

        public void destroy() {
            try {
                if (sensors != null) {
                    sensors.stopAll();
                    sensors = null;
                }
                // Not recycled: the overlay may still be drawing it
                // during the close animation; dropping the reference
                // lets GC reclaim the (downscaled) bitmap safely.
                previewBitmap = null;
                if (webView != null) {
                    webView.destroy();
                    webView = null;
                }
                if (articleViewer != null) {
                    articleViewer.destroy();
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
        }

        public boolean isArticle() {
            return articleViewer != null && articleViewer.isLastArticle();
        }

        public String getTitle() {
            if (isWeb || articleViewer != null) {
                if (TextUtils.isEmpty(title))
                    return getString(R.string.WebEmpty);
                return title;
            }
            if (props == null) return "";
            if (props.type == BotWebViewSheet.TYPE_FAKE_WEB_VIEW) {
                return props.buttonText;
            }
            TLRPC.User user = MessagesController.getInstance(props.currentAccount).getUser(props.botId);
            if (user == null && !TextUtils.isEmpty(title)) {
                // Restored after a restart, bot not loaded yet.
                return title;
            }
            return UserObject.getUserName(user);
        }

    }

    private ValueAnimator bottomTabsAnimator;
    public float bottomTabsProgress;
    public int bottomTabsHeight;

    public void updateVisibility(boolean animated) {
        if (bottomTabsHeight == getExpandedHeight())
            return;
        if (bottomTabsAnimator != null) {
            ValueAnimator prev = bottomTabsAnimator;
            bottomTabsAnimator = null;
            prev.cancel();
        }
        bottomTabsHeight = getExpandedHeight();
        for (Runnable l : relayoutListeners)
            l.run();
        if (animated) {
            bottomTabsAnimator = ValueAnimator.ofFloat(bottomTabsProgress, bottomTabsHeight);
            bottomTabsAnimator.addUpdateListener(anm -> {
                bottomTabsProgress = (float) anm.getAnimatedValue();
                for (Runnable l : invalidateListeners)
                    l.run();
                invalidate();
            });
            bottomTabsAnimator.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(Animator animation) {
                    if (bottomTabsAnimator == animation) {
                        bottomTabsProgress = bottomTabsHeight;
                        for (Runnable l : invalidateListeners)
                            l.run();
                    }
                }
            });
            bottomTabsAnimator.setDuration(AdjustPanLayoutHelper.keyboardDuration);
            bottomTabsAnimator.setInterpolator(AdjustPanLayoutHelper.keyboardInterpolator);
            bottomTabsAnimator.start();
        } else {
            bottomTabsProgress = bottomTabsHeight;
            invalidate();
        }

        final ViewParent parent = getParent();
        if (parent instanceof View) {
            ViewCompat.requestApplyInsets((View) parent);
        }
    }

    public static class ClipTools {

        private final BottomSheetTabs tabs;
        private final RectF clipRect = new RectF();
        private final float[] clipRadius = new float[8];
        private final Path clipPath = new Path();
        private final Paint clipShadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        public ClipTools(BottomSheetTabs tabs) {
            this.tabs = tabs;
        }

        public void clip(Canvas canvas, boolean withShadow, boolean isKeyboardVisible, int width, int height, float visible) {
            final int bottomSheetHeight = (int) ((isKeyboardVisible ? 0 : tabs.getHeight(true)) * visible);
            final int bottomRadius = Math.min(1, bottomSheetHeight / dp(60)) * dp(10);
            if (bottomSheetHeight <= 0)
                return;

            clipRadius[0] = clipRadius[1] = clipRadius[2] = clipRadius[3] = 0; // top
            clipRadius[4] = clipRadius[5] = clipRadius[6] = clipRadius[7] = bottomRadius; // bottom

            clipPath.rewind();
            clipRect.set(0, 0, width, tabs.getY() + tabs.getHeight() - bottomSheetHeight);
            clipPath.addRoundRect(clipRect, clipRadius, Path.Direction.CW);

            clipShadowPaint.setAlpha(0);
            if (withShadow) {
                clipShadowPaint.setShadowLayer(dp(2), 0, dp(1), 0x10000000);
                canvas.drawPath(clipPath, clipShadowPaint);
            }
            canvas.clipPath(clipPath);
        }

    }

    public int getHeight(boolean animated) {
        if (animated) {
            return (int) bottomTabsProgress;
        } else {
            return bottomTabsHeight;
        }
    }

    private final HashSet<Runnable> invalidateListeners = new HashSet<>();
    private final HashSet<Runnable> relayoutListeners = new HashSet<>();
    public void listen(Runnable invalidate, Runnable relayout) {
        invalidateListeners.add(invalidate);
        relayoutListeners.add(relayout);
    }
    public void stopListening(Runnable invalidate, Runnable relayout) {
        invalidateListeners.remove(invalidate);
        relayoutListeners.remove(relayout);
    }

}
