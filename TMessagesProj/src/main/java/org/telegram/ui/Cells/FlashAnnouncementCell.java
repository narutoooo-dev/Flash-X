package org.telegram.ui.Cells;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.StyleSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.LayoutHelper;

/** Small official announcement banner under Search Chats, built
 *  from original components (BackupImageView avatar, theme text,
 *  msg_close). Content is Admin-controlled on our server; tap
 *  opens the exact target, X dismisses for this user. */
public class FlashAnnouncementCell extends FrameLayout {

    public interface Delegate {
        void onAnnouncementClick(JSONObject banner);
        void onAnnouncementDismiss(JSONObject banner);
    }

    private final BackupImageView avatarView;
    private final TextView titleView;
    private final TextView bodyView;
    private final ImageView closeView;
    private JSONObject banner;
    private Delegate delegate;

    public FlashAnnouncementCell(Context context) {
        super(context);
        setPadding(dp(10), dp(6), dp(10), dp(8));

        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(12), dp(10), dp(6), dp(10));
        card.setBackground(Theme.createRoundRectDrawable(dp(16), dp(16),
                Theme.getColor(Theme.key_windowBackgroundGray)));
        card.setClickable(true);
        card.setFocusable(true);
        addView(card, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        avatarView = new BackupImageView(context);
        avatarView.setRoundRadius(dp(20));
        card.addView(avatarView, LayoutHelper.createLinear(40, 40));

        LinearLayout texts = new LinearLayout(context);
        texts.setOrientation(LinearLayout.VERTICAL);
        titleView = new TextView(context);
        titleView.setTypeface(AndroidUtilities.bold());
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        titleView.setSingleLine(false);
        ThemeBind.textColor(titleView, Theme.key_windowBackgroundWhiteBlackText);
        texts.addView(titleView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        bodyView = new TextView(context);
        bodyView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        bodyView.setSingleLine(false);
        ThemeBind.textColor(bodyView, Theme.key_windowBackgroundWhiteGrayText);
        texts.addView(bodyView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        card.addView(texts, LayoutHelper.createLinear(
                0, LayoutHelper.WRAP_CONTENT, 1f, 10, 0, 4, 0));

        closeView = new ImageView(context);
        closeView.setImageResource(R.drawable.msg_close);
        closeView.setColorFilter(new PorterDuffColorFilter(
                Theme.getColor(Theme.key_windowBackgroundWhiteGrayText),
                PorterDuff.Mode.SRC_IN));
        closeView.setPadding(dp(8), dp(8), dp(8), dp(8));
        closeView.setClickable(true);
        card.addView(closeView, LayoutHelper.createLinear(36, 36));

        card.setOnClickListener(v -> {
            if (delegate != null && banner != null) {
                delegate.onAnnouncementClick(banner);
            }
        });
        closeView.setOnClickListener(v -> {
            if (delegate != null && banner != null) {
                delegate.onAnnouncementDismiss(banner);
            }
        });
    }

    /** Admin text may carry **bold** / *italic* / [label](url):
     *  render formatted, never raw markdown in the banner. */
    static CharSequence markdown(String raw) {
        if (raw == null) return "";
        String text = raw.replaceAll("\\[([^\\]]+)\\]\\([^)]+\\)", "$1");
        SpannableStringBuilder out = new SpannableStringBuilder();
        int i = 0;
        while (i < text.length()) {
            boolean bold = text.startsWith("**", i);
            boolean italic = !bold && text.charAt(i) == '*';
            if (bold || italic) {
                String mark = bold ? "**" : "*";
                int end = text.indexOf(mark, i + mark.length());
                if (end > i + mark.length()) {
                    int start = out.length();
                    out.append(text.substring(i + mark.length(), end));
                    out.setSpan(new StyleSpan(bold ? Typeface.BOLD : Typeface.ITALIC),
                            start, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    i = end + mark.length();
                    continue;
                }
            }
            out.append(text.charAt(i));
            i++;
        }
        return out;
    }

    public void setDelegate(Delegate delegate) {
        this.delegate = delegate;
    }

    public void setBanner(JSONObject banner) {
        this.banner = banner;
        if (banner == null) return;
        titleView.setText(markdown(banner.optString("title", "")));
        bodyView.setText(markdown(banner.optString("body", "")));
        closeView.setVisibility(banner.optBoolean("dismissible", true)
                ? VISIBLE : GONE);
        AvatarDrawable drawable = new AvatarDrawable();
        String targetTitle = banner.optString("target_title", "");
        drawable.setColor(Theme.getColor(Theme.key_avatar_backgroundBlue));
        drawable.setText(targetTitle.isEmpty()
                ? banner.optString("title", "F") : targetTitle);
        String avatarUrl = banner.optString("avatar_url", "");
        if (avatarUrl.startsWith("http")) {
            avatarView.setImage(avatarUrl, "80_80", drawable);
        } else if (!avatarUrl.isEmpty() && !"null".equals(avatarUrl)) {
            String path = avatarUrl.replaceFirst("^/+", "")
                    .replaceFirst("^avatars/", "");
            avatarView.setImage(
                    org.telegram.messenger.flash.FlashServerConfig.STORAGE_URL
                            + "/object/public/avatars/" + path,
                    "80_80", drawable);
        } else {
            avatarView.setImageDrawable(drawable);
        }
    }
}

