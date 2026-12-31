package org.telegram.messenger;

import android.content.SharedPreferences;

import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tlgen.TLGen_InputPrivacyKey;
import org.telegram.tlgen.TLGen_InputPrivacyRule_inputPrivacyValueAllowAll;
import org.telegram.tlgen.TLGen_InputPrivacyRule_inputPrivacyValueDisallowAll;
import org.telegram.tlgen.TLMethod_account_setPrivacy;

import java.util.HashSet;
import java.util.Set;

/**
 * NadavTelegram ghost-mode settings. All access is defensive: any failure
 * falls back to normal Telegram behaviour instead of crashing the app.
 */
public final class NadavGhost {

    public static final String KEY_LAST_SEEN = "nadav_ghost_last_seen";
    public static final String KEY_ONLINE = "nadav_ghost_online";
    public static final String KEY_PHONE = "nadav_ghost_phone";
    public static final String KEY_TYPING = "nadav_ghost_typing";
    private static final String KEY_DELETED = "nadav_deleted_messages";

    private NadavGhost() {
    }

    private static SharedPreferences prefs(int account) {
        return MessagesController.getMainSettings(account);
    }

    public static boolean get(int account, String key) {
        try {
            return prefs(account).getBoolean(key, false);
        } catch (Throwable e) {
            return false;
        }
    }

    public static void set(int account, String key, boolean value) {
        try {
            prefs(account).edit().putBoolean(key, value).apply();
        } catch (Throwable ignored) {
        }
    }

    public static boolean hideOnline(int account) {
        return get(account, KEY_ONLINE);
    }

    public static boolean hideTyping(int account) {
        return get(account, KEY_TYPING);
    }

    /** Read receipts are suppressed while any presence-hiding toggle is on. */
    public static boolean hideReadReceipts(int account) {
        return get(account, KEY_ONLINE) || get(account, KEY_LAST_SEEN);
    }

    /**
     * Applies server-side privacy for last-seen and phone number.
     * Note: this replaces the rule with allow-all / disallow-all, matching the
     * simple toggle the user asked for.
     */
    public static void applyPrivacy(int account) {
        try {
            setPrivacy(account, TLGen_InputPrivacyKey.inputPrivacyKeyStatusTimestamp, get(account, KEY_LAST_SEEN));
            setPrivacy(account, TLGen_InputPrivacyKey.inputPrivacyKeyPhoneNumber, get(account, KEY_PHONE));
        } catch (Throwable ignored) {
        }
    }

    private static void setPrivacy(int account, TLGen_InputPrivacyKey key, boolean disallowAll) {
        TLMethod_account_setPrivacy req = new TLMethod_account_setPrivacy();
        req.key = key;
        if (disallowAll) {
            req.rules.add(new TLGen_InputPrivacyRule_inputPrivacyValueDisallowAll());
        } else {
            req.rules.add(new TLGen_InputPrivacyRule_inputPrivacyValueAllowAll());
        }
        ConnectionsManager.getInstance(account).sendRequest(req, null);
    }

    // --- deleted messages kept locally ---

    private static String deletedKey(long dialogId, int messageId) {
        return dialogId + "_" + messageId;
    }

    public static void markDeleted(int account, long dialogId, int messageId) {
        try {
            SharedPreferences p = prefs(account);
            Set<String> set = new HashSet<>(p.getStringSet(KEY_DELETED, new HashSet<>()));
            if (set.size() > 20000) {
                set.clear();
            }
            set.add(deletedKey(dialogId, messageId));
            p.edit().putStringSet(KEY_DELETED, set).apply();
        } catch (Throwable ignored) {
        }
    }

    public static boolean isDeletedKept(int account, long dialogId, int messageId) {
        try {
            Set<String> set = prefs(account).getStringSet(KEY_DELETED, null);
            return set != null && set.contains(deletedKey(dialogId, messageId));
        } catch (Throwable e) {
            return false;
        }
    }
}
