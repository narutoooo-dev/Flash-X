package org.telegram.ui;

import android.content.Context;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.flash.FlashAds;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.OutlineTextContainerView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;
import org.telegram.ui.Stories.recorder.ButtonWithCounterView;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;

/**
 * Flash Ads advertiser flow. There is no original Android create-ad
 * screen (the original Buy Ads button opened an external site), so
 * this unavoidable surface is built ONLY from original components,
 * exactly like ChannelMonetizationLayout / UniversalFragment
 * screens: animated TopView header (original R.raw.channel_create
 * lottie, as in ActionIntroActivity), sectioned UniversalRecyclerView
 * rows, OutlineTextContainerView + EditTextBoldCursor fields (as in
 * the Monetization stars-balance field), round-checkbox channel
 * rows, and the original ButtonWithCounterView submit button.
 * Theme colors/fonts/ripple/RTL/dark mode all come from the app.
 * Entry point is the original Monetization tab "Buy Ads" button.
 */
public class FlashAdsActivity extends UniversalFragment {

    private static final int ROW_SEARCH = 1;
    private static final int ROW_START = 3;
    private static final int ROW_SUBMIT = 2;
    private static final int ROW_CHANNEL_BASE = 1000;
    private static final int ROW_CAMPAIGN_BASE = 5000;

    private JSONObject config;
    private JSONArray channels = new JSONArray();
    private JSONArray campaigns = new JSONArray();
    private final HashSet<String> selectedChannels = new HashSet<>();
    private boolean loading = true;
    private boolean submitting;

    private EditTextBoldCursor textField;
    private EditTextBoldCursor usernameField;
    private EditTextBoldCursor budgetField;
    private EditTextBoldCursor viewsField;
    private EditTextBoldCursor daysField;
    private EditTextBoldCursor searchField;
    private ButtonWithCounterView submitButton;

    private static String t(String ar, String en) {
        return LocaleController.isRTL ? ar : en;
    }

    @Override
    protected CharSequence getTitle() {
        return t("إعلانات Flash", "Flash Ads");
    }

    @Override
    public boolean onFragmentCreate() {
        super.onFragmentCreate();
        loadAll();
        searchChannels("");
        return true;
    }

    private void loadAll() {
        FlashAds.config(currentAccount, (result, error) ->
                AndroidUtilities.runOnUIThread(() -> {
                    if (result != null) config = result;
                    loading = false;
                    updateList();
                }));
        FlashAds.myCampaigns(currentAccount, (result, error) ->
                AndroidUtilities.runOnUIThread(() -> {
                    if (result != null) campaigns = result;
                    updateList();
                }));
    }

    private void searchChannels(String query) {
        FlashAds.searchChannels(currentAccount, query, (result, error) ->
                AndroidUtilities.runOnUIThread(() -> {
                    if (result != null) channels = result;
                    updateList();
                }));
    }

    private void updateList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    private EditTextBoldCursor field(Context context, String hint,
                                     int inputType) {
        OutlineTextContainerView container =
                new OutlineTextContainerView(context);
        container.setText(hint);
        EditTextBoldCursor edit = new EditTextBoldCursor(context);
        ThemeBind.textColor(edit, Theme.key_windowBackgroundWhiteBlackText,
                resourceProvider);
        edit.setHintTextColor(Theme.getColor(
                Theme.key_windowBackgroundWhiteHintText, resourceProvider));
        edit.setTextSize(16);
        edit.setBackground(null);
        edit.setInputType(inputType);
        edit.setGravity(LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT);
        edit.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(12),
                AndroidUtilities.dp(16), AndroidUtilities.dp(12));
        container.attachEditText(edit);
        // The edit must actually live inside the outline container
        // (attachEditText only wires focus/label animation): without
        // this the container collapsed to a clipped hint line and
        // every field overlapped the next (2026-12-27 video).
        container.addView(edit, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, 58, Gravity.TOP));
        LinearLayout wrap = new LinearLayout(context);
        wrap.setOrientation(LinearLayout.VERTICAL);
        ThemeBind.backgroundColor(wrap, Theme.key_windowBackgroundWhite,
                resourceProvider);
        wrap.setPadding(AndroidUtilities.dp(18), AndroidUtilities.dp(8),
                AndroidUtilities.dp(18), AndroidUtilities.dp(8));
        wrap.addView(container, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        edit.setTag(wrap);
        return edit;
    }

    private View fieldView(EditTextBoldCursor edit) {
        return (View) edit.getTag();
    }

    private static String gram(long nano) {
        return new BigDecimal(nano).movePointLeft(9)
                .stripTrailingZeros().toPlainString();
    }

    @Override
    protected void fillItems(ArrayList<UItem> items,
                             UniversalAdapter adapter) {
        Context context = getContext();
        if (context == null) return;
        if (textField == null) {
            textField = field(context,
                    t("نص الإعلان (160 حرفًا كحد أقصى)",
                            "Ad text (160 characters max)"),
                    InputType.TYPE_CLASS_TEXT
                            | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
            usernameField = field(context,
                    t("اسم المستخدم المروَّج له (@username)",
                            "Promoted username (@username)"),
                    InputType.TYPE_CLASS_TEXT);
            budgetField = field(context,
                    t("الميزانية (GRAM)", "Budget (GRAM)"),
                    InputType.TYPE_CLASS_NUMBER
                            | InputType.TYPE_NUMBER_FLAG_DECIMAL);
            viewsField = field(context,
                    t("الحد الأقصى للمشاهدات", "Maximum views"),
                    InputType.TYPE_CLASS_NUMBER);
            daysField = field(context,
                    t("المدة (أيام)", "Duration (days)"),
                    InputType.TYPE_CLASS_NUMBER);
            searchField = field(context,
                    t("ابحث عن قناة عامة", "Search public channels"),
                    InputType.TYPE_CLASS_TEXT);
            submitButton = new ButtonWithCounterView(context,
                    resourceProvider).setRound();
            submitButton.setText(t("إرسال للمراجعة", "Submit for review"),
                    false);
            submitButton.setOnClickListener(v -> submit());
        }

        // Original animated TopView header (lottie channel_create,
        // the same asset ActionIntroActivity uses for channels).
        items.add(UItem.asTopView(
                t("روّج داخل القنوات العامة", "Promote in public channels"),
                t("إعلان قصير يظهر أسفل القنوات العامة فقط، ويُدفع من محفظة GRAM الداخلية. لا تُستهدف أي محادثة خاصة، ويحصل صاحب القناة على حصته من كل مشاهدة.",
                        "A short ad shown at the bottom of public channels only, paid from your internal GRAM wallet. Private chats are never targeted, and channel owners earn their share of every view."),
                R.raw.channel_create));
        items.add(UItem.asShadow(null));
        // Internal Flash Ads platform landing (original components
        // only, real internal numbers -- no invented reach figures).
        long myViews = 0, myClicks = 0;
        for (int i = 0; i < campaigns.length(); i++) {
            JSONObject c = campaigns.optJSONObject(i);
            if (c != null) {
                myViews += c.optLong("impressions_count", 0);
                myClicks += c.optLong("clicks_count", 0);
            }
        }
        items.add(UItem.asButton(ROW_START, R.drawable.ads_info_rocket,
                t("ابدأ الإعلان", "Start Advertising")).accent());
        items.add(UItem.asButton(0, R.drawable.ads_info_target,
                t("دقيق وفعّال", "Precise and Efficient"),
                t("اختر القنوات العامة بنفسك، وادفع مقابل المشاهدات الحقيقية فقط.",
                        "Choose the public channels yourself and pay only for real views.")));
        items.add(UItem.asButton(0, R.drawable.ads_info_lock,
                t("يحترم الخصوصية", "Privacy-Conscious"),
                t("لا استهداف للمحادثات الخاصة أو جهات الاتصال أبدًا.",
                        "Private chats and contacts are never targeted.")));
        items.add(UItem.asButton(0, R.drawable.msg_channel,
                t("مفيد لصنّاع المحتوى", "Beneficial for Creators"),
                t("يحصل صاحب القناة على 50% من قيمة كل مشاهدة.",
                        "Channel owners earn 50% of every view.")));
        items.add(UItem.asButton(0,
                t("إعلاناتك حتى الآن", "Your ads so far"),
                campaigns.length() + " · " + myViews + " "
                        + t("مشاهدة", "views") + " · " + myClicks + " "
                        + t("نقرة", "clicks")));
        items.add(UItem.asShadow(t(
                "منصة إعلانات Flash X الداخلية على خادمنا، لا موقع خارجي.",
                "The internal Flash X Ads platform on our server, no external site.")));

        items.add(UItem.asHeader(t("الأسعار والمحفظة", "Pricing and wallet")));
        if (loading || config == null) {
            items.add(UItem.asButton(0, t("جارٍ التحميل…", "Loading…")));
        } else {
            items.add(UItem.asButton(0,
                    t("رصيد المحفظة", "Wallet balance"),
                    gram(config.optLong("wallet_balance_nano", 0)) + " GRAM"));
            items.add(UItem.asButton(0,
                    t("سعر ألف مشاهدة", "Price per 1,000 views"),
                    gram(config.optLong("cpm_nano", 0)) + " GRAM"));
            items.add(UItem.asButton(0,
                    t("حصة صاحب القناة", "Channel owner share"),
                    config.optInt("revenue_share_percent", 50) + "%"));
            items.add(UItem.asButton(0,
                    t("الحد الأدنى لمشتركي القناة",
                            "Minimum channel subscribers"),
                    String.valueOf(config.optLong("min_subscribers", 0))));
        }
        items.add(UItem.asShadow(t(
                "تُحجز الميزانية من محفظتك عند اعتماد الإعلان، ويُعاد ما لم يُصرف منها عند انتهائه أو إيقافه.",
                "Your budget is held from your wallet when the ad is approved; anything unspent is refunded when it ends or stops.")));

        items.add(UItem.asHeader(t("إنشاء إعلان", "Create an ad")));
        items.add(UItem.asCustom(fieldView(textField)));
        items.add(UItem.asCustom(fieldView(usernameField)));
        items.add(UItem.asShadow(t(
                "الرابط المروَّج له يجب أن يكون اسم مستخدم داخل Flash X: مستخدم أو قناة عامة أو بوت. لا روابط خارجية.",
                "The promoted link must be a Flash X username: a user, public channel or bot. No external links.")));
        items.add(UItem.asCustom(fieldView(budgetField)));
        items.add(UItem.asCustom(fieldView(viewsField)));
        items.add(UItem.asCustom(fieldView(daysField)));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader(t("القنوات المستهدفة", "Target channels")));
        items.add(UItem.asCustom(fieldView(searchField)));
        items.add(UItem.asButton(ROW_SEARCH, R.drawable.msg_search,
                t("بحث", "Search")).accent());
        if (channels.length() == 0) {
            items.add(UItem.asShadow(t(
                    "لا توجد قنوات عامة مؤهلة بعد. تظهر هنا القنوات العامة التي بلغت الحد الأدنى للمشتركين وفعّلت الإعلانات.",
                    "No eligible public channels yet. Public channels that reach the subscriber minimum and enable ads appear here.")));
        }
        for (int i = 0; i < channels.length(); i++) {
            JSONObject ch = channels.optJSONObject(i);
            if (ch == null) continue;
            String title = ch.optString("title", "");
            String username = ch.optString("username", "");
            String sub = (username.isEmpty() ? "" : "@" + username + " · ")
                    + ch.optLong("subscribers", 0) + " "
                    + t("مشترك", "subscribers")
                    + (ch.optBoolean("eligible", false) ? ""
                        : " · " + t("غير مؤهلة حاليًا", "not eligible yet"));
            items.add(UItem.asRoundGroupCheckbox(ROW_CHANNEL_BASE + i,
                    title, sub)
                    .setChecked(selectedChannels.contains(
                            ch.optString("chat_id", ""))));
        }
        items.add(UItem.asShadow(t(
                "اختر قناة واحدة على الأقل. الاستهداف بالقناة فقط.",
                "Choose at least one channel. Targeting is by channel only.")));

        LinearLayout submitWrap = new LinearLayout(context);
        submitWrap.setOrientation(LinearLayout.VERTICAL);
        ThemeBind.backgroundColor(submitWrap, Theme.key_windowBackgroundWhite,
                resourceProvider);
        submitWrap.setPadding(AndroidUtilities.dp(18), AndroidUtilities.dp(12),
                AndroidUtilities.dp(18), AndroidUtilities.dp(16));
        if (submitButton.getParent() != null) {
            ((android.view.ViewGroup) submitButton.getParent())
                    .removeView(submitButton);
        }
        submitWrap.addView(submitButton, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, 48));
        items.add(UItem.asCustom(submitWrap));
        items.add(UItem.asShadow(t(
                "يُراجَع الإعلان قبل ظهوره. لن يُخصم شيء قبل الاعتماد.",
                "Your ad is reviewed before it appears. Nothing is charged before approval.")));

        items.add(UItem.asHeader(t("إعلاناتي", "My ads")));
        if (campaigns.length() == 0) {
            items.add(UItem.asShadow(t(
                    "لا توجد إعلانات بعد. أنشئ أول إعلان من الأعلى.",
                    "No ads yet. Create your first ad above.")));
        }
        for (int i = 0; i < campaigns.length(); i++) {
            JSONObject c = campaigns.optJSONObject(i);
            if (c == null) continue;
            String status = statusText(c.optString("status", ""));
            String sub = status + " · "
                    + c.optLong("impressions_count", 0) + " "
                    + t("مشاهدة", "views") + " · "
                    + c.optLong("clicks_count", 0) + " "
                    + t("نقرة", "clicks") + " · "
                    + t("أُنفق", "spent") + " "
                    + gram(c.optLong("spent_nano", 0)) + " GRAM"
                    + (c.optString("review_reason", "").isEmpty() ? ""
                        : " · " + c.optString("review_reason", ""));
            items.add(UItem.asButton(ROW_CAMPAIGN_BASE + i,
                    c.optString("ad_text", ""), sub));
        }
        items.add(UItem.asShadow(t(
                "اضغط إعلانًا معتمدًا لإيقافه مؤقتًا أو استئنافه. اضغط مطولًا لإيقافه نهائيًا واسترداد ما لم يُصرف.",
                "Tap an approved ad to pause or resume it. Long-press to stop it and refund the unspent budget.")));
    }

    private String statusText(String status) {
        switch (status) {
            case "pending": return t("قيد المراجعة", "Pending review");
            case "approved": return t("يعمل الآن", "Running");
            case "paused": return t("متوقف مؤقتًا", "Paused");
            case "rejected": return t("مرفوض", "Rejected");
            case "completed": return t("اكتمل", "Completed");
            case "stopped": return t("أُوقف", "Stopped");
            default: return status;
        }
    }

    @Override
    protected void onClick(UItem item, View view, int position,
                           float x, float y) {
        if (item.id == ROW_START) {
            if (textField != null) {
                textField.requestFocus();
                AndroidUtilities.showKeyboard(textField);
            }
        } else if (item.id == ROW_SEARCH) {
            searchChannels(searchField.getText() == null ? ""
                    : searchField.getText().toString().trim());
        } else if (item.id >= ROW_CHANNEL_BASE
                && item.id < ROW_CAMPAIGN_BASE) {
            JSONObject ch = channels.optJSONObject(
                    item.id - ROW_CHANNEL_BASE);
            if (ch == null) return;
            if (!ch.optBoolean("eligible", false)) {
                BulletinFactory.showError("ADS_TARGET_INELIGIBLE");
                return;
            }
            String id = ch.optString("chat_id", "");
            if (!selectedChannels.remove(id)) selectedChannels.add(id);
            updateList();
        } else if (item.id >= ROW_CAMPAIGN_BASE) {
            JSONObject c = campaigns.optJSONObject(
                    item.id - ROW_CAMPAIGN_BASE);
            if (c == null) return;
            String status = c.optString("status", "");
            if (!"approved".equals(status) && !"paused".equals(status)) {
                return;
            }
            FlashAds.pause(currentAccount, c.optString("id", ""),
                    "approved".equals(status), (result, error) ->
                    AndroidUtilities.runOnUIThread(() -> {
                        if (error != null) {
                            BulletinFactory.showError(error);
                        } else {
                            loadAll();
                        }
                    }));
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position,
                                  float x, float y) {
        if (item.id < ROW_CAMPAIGN_BASE) return false;
        JSONObject c = campaigns.optJSONObject(
                item.id - ROW_CAMPAIGN_BASE);
        if (c == null) return false;
        String status = c.optString("status", "");
        if (!"approved".equals(status) && !"paused".equals(status)
                && !"pending".equals(status)) {
            return false;
        }
        FlashAds.stop(currentAccount, c.optString("id", ""),
                (result, error) -> AndroidUtilities.runOnUIThread(() -> {
                    if (error != null) {
                        BulletinFactory.showError(error);
                    } else {
                        loadAll();
                    }
                }));
        return true;
    }

    private void submit() {
        if (submitting) return;
        String text = textField.getText() == null ? ""
                : textField.getText().toString().trim();
        String username = usernameField.getText() == null ? ""
                : usernameField.getText().toString().trim();
        if (text.isEmpty() || text.length() > 160) {
            BulletinFactory.showError("ADS_TEXT_INVALID");
            return;
        }
        if (username.isEmpty()) {
            BulletinFactory.showError("ADS_USERNAME_NOT_FOUND");
            return;
        }
        if (selectedChannels.isEmpty()) {
            BulletinFactory.showError("ADS_TARGETS_INVALID");
            return;
        }
        long budgetNano;
        long viewsCap;
        int days;
        try {
            budgetNano = new BigDecimal(
                    budgetField.getText().toString().trim())
                    .movePointRight(9).longValueExact();
            viewsCap = Long.parseLong(viewsField.getText().toString().trim());
            days = Integer.parseInt(daysField.getText().toString().trim());
        } catch (Exception e) {
            BulletinFactory.showError("ADS_BUDGET_TOO_SMALL");
            return;
        }
        JSONArray targets = new JSONArray();
        for (String id : selectedChannels) targets.put(id);
        submitting = true;
        submitButton.setLoading(true);
        FlashAds.create(currentAccount, text, username, targets,
                budgetNano, viewsCap, days, (result, error) ->
                AndroidUtilities.runOnUIThread(() -> {
                    submitting = false;
                    submitButton.setLoading(false);
                    if (error != null) {
                        BulletinFactory.showError(error);
                    } else {
                        BulletinFactory.of(this)
                                .createSimpleBulletin(R.raw.contact_check,
                                        t("أُرسل إعلانك للمراجعة. سيظهر بعد الاعتماد، ولن يُخصم شيء قبل ذلك.",
                                                "Your ad was submitted for review. It will appear after approval; nothing is charged before that."))
                                .show();
                        textField.setText("");
                        selectedChannels.clear();
                        loadAll();
                    }
                }));
    }
}

