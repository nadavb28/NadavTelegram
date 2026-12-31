package org.telegram.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.InputType;
import org.telegram.messenger.support.LongSparseIntArray;
import android.widget.EditText;
import android.widget.Toast;

import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NadavWatch;
import org.telegram.ui.ActionBar.BaseFragment;

import java.util.ArrayList;

/**
 * NadavTelegram Watch opt-in + locked folder.
 * Joining is never automatic: the user is asked once and can decline.
 * Series channels are private, so membership still requires an invite from
 * the community admin; this setup creates the locked folder containing the
 * community and the sync bot for users who are already members.
 */
public final class NadavWatchSetup {

    private NadavWatchSetup() {
    }

    public static void maybeAskOptIn(BaseFragment fragment, int account) {
        try {
            Activity activity = fragment.getParentActivity();
            if (activity == null || NadavWatch.optInAsked(account)) {
                return;
            }
            NadavWatch.setOptInAsked(account);
            new AlertDialog.Builder(activity)
                    .setTitle("מסך צפייה")
                    .setMessage("להצטרף לקהילת \"מסך צפייה\" ולערוצי הסדרות שבה, וליצור תיקייה נעולה עם הקהילה ובוט הסנכרון?\n\nהערוצים פרטיים, אז ההצטרפות עצמה דורשת הזמנה מהמנהל. אפשר לסרב — שום דבר לא יקרה.")
                    .setPositiveButton("כן, להצטרף", (dialog, which) -> createFolder(fragment, account))
                    .setNegativeButton("לא תודה", null)
                    .show();
        } catch (Throwable ignored) {
        }
    }

    public static void createFolder(BaseFragment fragment, int account) {
        try {
            MessagesController controller = MessagesController.getInstance(account);
            for (MessagesController.DialogFilter existing : controller.getDialogFilters()) {
                if (NadavWatch.FOLDER_NAME.equals(existing.name)) {
                    return;
                }
            }
            MessagesController.DialogFilter filter = new MessagesController.DialogFilter();
            filter.name = NadavWatch.FOLDER_NAME;
            filter.id = 2;
            while (controller.dialogFiltersById.get(filter.id) != null) {
                filter.id++;
            }
            filter.order = controller.getDialogFilters().size();
            filter.pendingUnreadCount = filter.unreadCount = -1;

            ArrayList<Long> alwaysShow = new ArrayList<>();
            alwaysShow.add(-NadavWatch.COMMUNITY_ID);
            long botId = MessagesController.getMainSettings(account).getLong("nadav_sync_bot_id", 0);
            if (botId != 0) {
                alwaysShow.add(botId);
            }
            filter.alwaysShow.addAll(alwaysShow);

            FilterCreateActivity.saveFilterToServer(filter, 0, filter.name, filter.entities,
                    filter.title_noanimate, filter.color, alwaysShow, new ArrayList<>(),
                    new LongSparseIntArray(), true, true, true, true, false, fragment, () -> {
                        controller.sortDialogs(null);
                        if (fragment.getParentActivity() != null) {
                            Toast.makeText(fragment.getParentActivity(),
                                    "התיקייה נוצרה. ערוצי הסדרות יופיעו במסך צפייה אחרי הצטרפות לקהילה",
                                    Toast.LENGTH_LONG).show();
                        }
                    });
        } catch (Throwable ignored) {
        }
    }

    /** Password gate for the Watch folder. Calls onUnlock only on success. */
    public static void showPasswordDialog(Activity activity, Runnable onUnlock) {
        if (activity == null) {
            return;
        }
        EditText input = new EditText(activity);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setHint("סיסמה");
        new AlertDialog.Builder(activity)
                .setTitle("🔒")
                .setMessage("היי, זה מסך השליטה על מסך צפייה והסרטים וסדרות. רק למנהלים יש גישה.")
                .setView(input)
                .setPositiveButton("כניסה", (dialog, which) -> {
                    if (NadavWatch.checkPassword(input.getText().toString())) {
                        NadavWatch.setFolderUnlocked(true);
                        onUnlock.run();
                    } else {
                        Toast.makeText(activity, "סיסמה שגויה", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("ביטול", null)
                .show();
    }
}
