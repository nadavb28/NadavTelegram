package org.telegram.messenger;

import android.content.SharedPreferences;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Set;

/**
 * NadavTelegram Watch ("צפייה") configuration and local state.
 * Channels are private: a user can only watch channels they already joined.
 * New series channels require an app update (or a future config message).
 */
public final class NadavWatch {

    public static final long COMMUNITY_ID = 1098576920126L;
    public static final String FOLDER_NAME = "צפייה 🔒";
    private static final String PASSWORD_SHA256 = "a2d5e0d58b8f7c7f89060a3f7d8c937cbf399cd49cc856248f42a4ee52d2f2a2";

    /** {series name, dialog id} — every channel is one series. */
    public static final String[][] SERIES_CHANNELS = {
        {"מקום טוב באמצע", "-1005826799695"},
        {"איך פגשתי את אמא", "-1005684572927"},
        {"מגרש ביתי", "-1005840826971"},
        {"קאסל", "-1005906886414"},
        {"רמת אביב גימל", "-1006057886197"},
        {"משפחת רעם", "-1005877699425"},
        {"קראנץ'לאבּס עם מארק רובר", "-1006036921709"},
        {"גרייס ופרנקי", "-1005797217248"},
        {"הצילו", "-1005604481805"},
        {"ההרפתקה המוזרה של ג’וג’ו", "-1005753500783"},
        {"בית קטן בערבה", "-1005886943623"},
        {"שולחן לחמישה", "-1005867339756"},
        {"אבא אמריקאי", "-1005699633282"},
        {"אחת שיודעת", "-1005609798053"},
        {"משפחת קונר", "-1005613175129"},
        {"אלי מקביל", "-1005929315649"},
        {"אוורווד", "-1005920259860"},
        {"המופע של קליבלנד", "-1005875685903"},
        {"צווארון לבן", "-1005835475472"},
        {"אדון השמיים", "-1006035642390"},
        {"גיבורים", "-1005670541422"},
        {"גדולה מהחיים", "-1005992494290"},
        {"העולם של ריילי", "-1006017891410"},
        {"שאמן קינג / המלך שאמאן", "-1005669050734"},
        {"הנסיך הדרקון", "-1005683003601"},
        {"התפכחות", "-1005696235809"},
        {"כפר האהבה", "-1006007512865"},
        {"תרדמת", "-1006050076434"},
        {"ספר הכוח 3: סיפורו של קיינן", "-1005645858536"},
        {"החבובות", "-1005992520762"},
        {"הנבחרים", "-1006061076588"},
        {"אלכסה קרואו בלשית פרטית", "-1005631408411"},
        {"הבורר", "-1005744321987"},
        {"מנסים", "-1005821745723"},
        {"רייק", "-1005624202004"},
        {"ספר הכוח 2: גוסט", "-1005971803425"},
        {"ספרי רפאים", "-1005832094785"},
        {"עירוני בלו מאונטיין", "-1006063685220"},
        {"חניבעל", "-1006018189463"},
        {"רוחות אפלות", "-1005910785193"},
        {"האולם הכחול", "-1005986119285"},
        {"האהבה היא עיוורת: בריטניה", "-1005976608928"},
        {"הארי ווילד", "-1005731501637"},
        {"דואו / דוגו", "-1005924673771"},
        {"שורדים מדרמה לדרמה", "-1006070147946"},
        {"פרסי ג׳קסון והאולימפיים", "-1006065174202"}
    };

    /**
     * Embedded ids are Bot-API style (-100<channelId>). Telegram Android
     * internal dialog id for a channel is -<channelId>, and getChat() takes
     * the positive channelId. Convert once, here, so every caller agrees.
     */
    public static long internalDialogId(long botApiId) {
        long abs = Math.abs(botApiId);
        if (abs > 1000000000000L) {
            return -(abs - 1000000000000L);
        }
        return botApiId;
    }

    /** Movie channels (Bot-API dialog ids). None yet. */
    public static final long[] MOVIE_CHANNELS = new long[0];

    private static final String KEY_OPT_IN_ASKED = "nadav_watch_optin_asked";
    private static final String KEY_FAVORITES = "nadav_watch_favorites";
    private static final String KEY_WATCHED = "nadav_watch_watched";
    private static volatile boolean folderUnlocked;

    private NadavWatch() {
    }

    private static SharedPreferences prefs(int account) {
        return MessagesController.getMainSettings(account);
    }

    public static boolean isWatchDialog(long dialogId) {
        if (dialogId == -COMMUNITY_ID) {
            return true;
        }
        for (String[] row : SERIES_CHANNELS) {
            if (internalDialogId(Long.parseLong(row[1])) == dialogId) {
                return true;
            }
        }
        for (long id : MOVIE_CHANNELS) {
            if (internalDialogId(id) == dialogId) {
                return true;
            }
        }
        return false;
    }

    /** Hidden from in-app chat search (NadavTelegram only). */
    public static boolean isHiddenFromSearch(int account, long dialogId) {
        if (isWatchDialog(dialogId)) {
            return true;
        }
        try {
            long botId = prefs(account).getLong("nadav_sync_bot_id", 0);
            return botId != 0 && dialogId == botId;
        } catch (Throwable e) {
            return false;
        }
    }

    public static boolean optInAsked(int account) {
        try {
            return prefs(account).getBoolean(KEY_OPT_IN_ASKED, false);
        } catch (Throwable e) {
            return true;
        }
    }

    public static void setOptInAsked(int account) {
        try {
            prefs(account).edit().putBoolean(KEY_OPT_IN_ASKED, true).apply();
        } catch (Throwable ignored) {
        }
    }

    public static Set<String> favorites(int account) {
        try {
            return new HashSet<>(prefs(account).getStringSet(KEY_FAVORITES, new HashSet<>()));
        } catch (Throwable e) {
            return new HashSet<>();
        }
    }

    public static boolean toggleFavorite(int account, long dialogId) {
        Set<String> set = favorites(account);
        String key = String.valueOf(dialogId);
        boolean now = !set.contains(key);
        if (now) {
            set.add(key);
        } else {
            set.remove(key);
        }
        try {
            prefs(account).edit().putStringSet(KEY_FAVORITES, set).apply();
        } catch (Throwable ignored) {
        }
        return now;
    }

    /** watched entries: "dialogId|season|episode|timestamp" */
    public static void markWatched(int account, long dialogId, int season, int episode) {
        try {
            Set<String> set = new HashSet<>(prefs(account).getStringSet(KEY_WATCHED, new HashSet<>()));
            set.removeIf(s -> s.startsWith(dialogId + "|"));
            set.add(dialogId + "|" + season + "|" + episode + "|" + System.currentTimeMillis());
            prefs(account).edit().putStringSet(KEY_WATCHED, set).apply();
        } catch (Throwable ignored) {
        }
    }

    public static Set<Long> watchedDialogIds(int account) {
        Set<Long> out = new HashSet<>();
        try {
            for (String s : prefs(account).getStringSet(KEY_WATCHED, new HashSet<>())) {
                out.add(Long.parseLong(s.split("\\|")[0]));
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    public static boolean checkPassword(String input) {
        if (input == null) {
            return false;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return PASSWORD_SHA256.equals(sb.toString());
        } catch (Throwable e) {
            return false;
        }
    }

    public static boolean isFolderUnlocked() {
        return folderUnlocked;
    }

    public static void setFolderUnlocked(boolean value) {
        folderUnlocked = value;
    }
}
