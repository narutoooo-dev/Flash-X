package org.telegram.ui.Wallet;

import org.telegram.tlgen.*;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.flash.FlashBridge;
import org.telegram.messenger.flash.FlashWallet;
import org.telegram.tgnet.tl.TL_stars;
import org.telegram.tlgen.TLGen_SavedStarGift;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.TextHelper;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.PeerColorActivity;
import org.telegram.ui.Stars.StarsController;
import org.telegram.ui.Stories.recorder.ButtonWithCounterView;

import java.util.ArrayList;

/**
 * Edit the gifts on the profile wallet card: pick up to 3 of your own
 * unique gifts (original gift cells, like the profile unpin sheet).
 * The first pick becomes the card backdrop. Saved on the server
 * (wallet_card_set); the Balance chip/card then show exactly these.
 */
public class WalletCardEditSheet extends BottomSheet
        implements NotificationCenter.NotificationCenterDelegate {

    private final BaseFragment fragment;
    private final int currentAccount;
    private final long dialogId;
    private final StarsController.GiftsList giftsList;
    private final ArrayList<String> selected;
    private final Runnable onSaved;
    private final UniversalRecyclerView listView;
    private final TextView emptyView;
    private final ButtonWithCounterView button;
    private boolean saving;

    public WalletCardEditSheet(BaseFragment fragment, Runnable onSaved) {
        super(fragment.getParentActivity(), false,
                fragment.getResourceProvider());
        this.fragment = fragment;
        this.onSaved = onSaved;
        currentAccount = fragment.getCurrentAccount();
        dialogId = UserConfig.getInstance(currentAccount).getClientUserId();
        giftsList = StarsController.getInstance(currentAccount)
                .getProfileGiftsList(dialogId);
        selected = FlashWallet.cardGiftIds(currentAccount);
        fixNavigationBar();

        final Context context = getContext();
        final Theme.ResourcesProvider resourcesProvider =
                fragment.getResourceProvider();
        final LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);

        final TextView titleView = TextHelper.makeTextView(context, 20,
                Theme.key_windowBackgroundWhiteBlackText, true,
                resourcesProvider);
        titleView.setText(getString(R.string.WalletCardGifts));
        layout.addView(titleView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                22, 12, 22, 0));

        final TextView subtitleView = TextHelper.makeTextView(context, 14,
                Theme.key_windowBackgroundWhiteGrayText, false,
                resourcesProvider);
        subtitleView.setText(getString(R.string.WalletCardGiftsInfo));
        layout.addView(subtitleView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                22, 4.33f, 22, 10));

        emptyView = TextHelper.makeTextView(context, 14,
                Theme.key_windowBackgroundWhiteGrayText, false,
                resourcesProvider);
        emptyView.setText(getString(R.string.WalletCardNoGifts));
        emptyView.setVisibility(View.GONE);
        layout.addView(emptyView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                22, 6, 22, 10));

        listView = new UniversalRecyclerView(context, currentAccount, 0,
                (items, adapter) -> {
                    int count = 0;
                    for (TLGen_SavedStarGift g : giftsList.gifts) {
                        if (g.gift instanceof TL_stars.TL_starGiftUnique) {
                            items.add(PeerColorActivity.GiftCell.Factory
                                    .asGiftCell(g)
                                    .setChecked(selected.contains(
                                            FlashBridge.uuidForLong(g.gift.id)))
                                    .setSpanCount(1));
                            count++;
                        }
                    }
                    emptyView.setVisibility(count == 0
                            ? View.VISIBLE : View.GONE);
                },
                (item, view, position, x, y) -> {
                    if (saving) return;
                    final TLGen_SavedStarGift gift =
                            (TLGen_SavedStarGift) item.object;
                    final String uuid =
                            FlashBridge.uuidForLong(gift.gift.id);
                    if (uuid == null) return;
                    if (selected.contains(uuid)) {
                        selected.remove(uuid);
                    } else {
                        if (selected.size() >= 3) return;
                        selected.add(uuid);
                    }
                    if (view.getParent() instanceof ViewGroup) {
                        final ViewGroup parent = (ViewGroup) view.getParent();
                        for (int i = 0; i < parent.getChildCount(); i++) {
                            final View child = parent.getChildAt(i);
                            if (child instanceof PeerColorActivity.GiftCell) {
                                final PeerColorActivity.GiftCell cell =
                                        (PeerColorActivity.GiftCell) child;
                                cell.setSelected(selected.contains(
                                        FlashBridge.uuidForLong(
                                                cell.getGiftId())), true);
                            }
                        }
                    }
                }, null, resourcesProvider) {
            @Override
            public Integer getSelectorColor(int position) {
                return 0;
            }
        };
        listView.setSpanCount(3);
        listView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        layout.addView(listView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                11, 0, 11, 0));

        button = new ButtonWithCounterView(context, resourcesProvider);
        button.setText(getString(R.string.Save), false);
        layout.addView(button, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, 48, 22, 9, 22, 9));
        button.setOnClickListener(v -> save());

        setCustomView(layout);
        NotificationCenter.getInstance(currentAccount).addObserver(this,
                NotificationCenter.starUserGiftsLoaded);
    }

    private void save() {
        if (saving) return;
        saving = true;
        button.setLoading(true);
        FlashWallet.saveProfileCard(currentAccount,
                new ArrayList<>(selected), null, ok -> {
            saving = false;
            button.setLoading(false);
            if (ok) {
                dismiss();
                if (onSaved != null) onSaved.run();
                BulletinFactory.of(fragment)
                        .createSimpleBulletin(R.raw.contact_check,
                                getString(R.string.WalletCardSaved))
                        .show();
            } else {
                BulletinFactory.of(fragment)
                        .createSimpleBulletin(R.raw.error,
                                getString(R.string.WalletCardSaveFailed))
                        .show();
            }
        });
    }

    @Override
    public void didReceivedNotification(int id, int account,
            Object... args) {
        if (id == NotificationCenter.starUserGiftsLoaded
                && args.length > 0 && args[0] instanceof Long
                && (Long) args[0] == dialogId) {
            listView.adapter.update(true);
        }
    }

    @Override
    public void dismiss() {
        NotificationCenter.getInstance(currentAccount).removeObserver(this,
                NotificationCenter.starUserGiftsLoaded);
        super.dismiss();
    }
}
