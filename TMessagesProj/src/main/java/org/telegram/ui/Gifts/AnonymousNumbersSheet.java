package org.telegram.ui.Gifts;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.flash.FlashNumbers;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.TextCell;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.FragmentUsernameBottomSheet;

/**
 * Anonymous (+888) collectible numbers inside the original Gift
 * Market: the market list from our server, each row opening the
 * original collectible phone sheet (buy / sell / assign there).
 */
public class AnonymousNumbersSheet extends BottomSheet {

    public AnonymousNumbersSheet(Context context,
            Theme.ResourcesProvider resourcesProvider) {
        super(context, false, resourcesProvider);
        fixNavigationBarKey(Theme.key_dialogBackground);

        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);

        HeaderCell header = new HeaderCell(context, resourcesProvider);
        header.setText(getString(R.string.CollectibleNumbersTitle));
        layout.addView(header, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextCell loading = new TextCell(context, resourcesProvider);
        loading.setText(getString(R.string.Loading), false);
        layout.addView(loading, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(context);
        scroll.addView(layout);
        setCustomView(scroll);

        FlashNumbers.browse(null, list ->
                AndroidUtilities.runOnUIThread(() -> {
                    layout.removeView(loading);
                    if (list.length() == 0) {
                        TextCell empty = new TextCell(context,
                                resourcesProvider);
                        empty.setText(getString(
                                R.string.CollectibleNumbersEmpty), false);
                        layout.addView(empty, LayoutHelper.createLinear(
                                LayoutHelper.MATCH_PARENT,
                                LayoutHelper.WRAP_CONTENT));
                        return;
                    }
                    for (int i = 0; i < list.length(); i++) {
                        JSONObject info = list.optJSONObject(i);
                        if (info == null) continue;
                        String number = info.optString("number", "");
                        boolean mine = info.optBoolean("is_mine", false);
                        long resale = info.isNull("resale_stars") ? 0
                                : info.optLong("resale_stars", 0);
                        long price = resale > 0 ? resale
                                : info.optLong("price_stars", 0);
                        String value = mine && resale == 0
                                ? getString(R.string.CollectibleNumberYours)
                                : price > 0
                                        ? LocaleController.formatNumber(
                                                price, ',') + " ⭐"
                                        : "";
                        TextCell row = new TextCell(context,
                                resourcesProvider);
                        row.setTextAndValue(
                                FlashNumbers.format(number), value,
                                i < list.length() - 1);
                        row.setOnClickListener(v -> {
                            dismiss();
                            FragmentUsernameBottomSheet.open(context,
                                    FragmentUsernameBottomSheet.TYPE_PHONE,
                                    number, null,
                                    FlashNumbers.collectibleObject(
                                            info, number),
                                    resourcesProvider);
                        });
                        layout.addView(row, LayoutHelper.createLinear(
                                LayoutHelper.MATCH_PARENT,
                                LayoutHelper.WRAP_CONTENT));
                    }
                }));
    }
}
