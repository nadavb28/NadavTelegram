package org.telegram.messenger;

import android.app.Activity;
import android.content.SharedPreferences;
import android.util.SparseArray;

import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.Vector;
import org.telegram.tlgen.TLGen_Dialog;
import org.telegram.tlgen.TLGen_InputPeer;
import org.telegram.tlgen.TLGen_InputPeer_inputPeerUser;
import org.telegram.tlgen.TLGen_User;
import org.telegram.tlgen.TLGen_contacts_ResolvedPeer;
import org.telegram.tlgen.TLGen_messages_Messages;
import org.telegram.tlgen.TLMethod_bots_getAdminedBots;
import org.telegram.tlgen.TLMethod_contacts_resolveUsername;
import org.telegram.tlgen.TLMethod_messages_getHistory;
import org.telegram.ui.ActionBar.AlertDialog;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * NadavTelegram pin + ghost-settings sync through a personal bot owned by the
 * user. The bot chat is used purely as storage: the app sends itself a
 * "NTGSYNC1" message listing pinned chats and ghost toggles, archives the
 * chat, and reads the latest such message back on another device/install.
 *
 * Everything here is defensive: every entry point is wrapped in try/catch,
 * there are no retry loops, and FLOOD_WAIT stops the current operation.
 * The bot token BotFather sends after creation is never parsed, stored,
 * logged or used; only the t.me/<username> part of that reply is read.
 */
public final class NadavSync {

    private static final String BOT_NAME = "NadavTelegram Sync";
    private static final String HEADER = "NTGSYNC1";
    private static final int MAX_PART_CHARS = 3400;
    private static final long DEBOUNCE_MS = 20_000;
    private static final long FAILED_COOLDOWN_MS = 24 * 60 * 60 * 1000L;
    private static final int MAX_POLLS = 10;
    private static final long POLL_DELAY_MS = 2000;

    private static final String KEY_BOT_ID = "nadav_sync_bot_id";
    private static final String KEY_BOT_USERNAME = "nadav_sync_bot_username";
    private static final String KEY_BOT_ACCESS_HASH = "nadav_sync_bot_access_hash";
    private static final String KEY_DECLINED = "nadav_sync_declined";
    private static final String KEY_FAILED_AT = "nadav_sync_failed_at";
    private static final String KEY_LAST_HASH = "nadav_sync_last_hash";
    private static final String KEY_LAST_SENT_TS = "nadav_sync_last_sent_ts";
    private static final String KEY_LAST_APPLIED_TS = "nadav_sync_last_applied_ts";

    private static final Set<Integer> startedAccounts = new HashSet<>();
    private static final SparseArray<Runnable> pendingSync = new SparseArray<>();
    private static final Set<Integer> applyingAccounts = new HashSet<>();
    private static final Set<Integer> busyAccounts = new HashSet<>();

    private NadavSync() {
    }

    private static SharedPreferences prefs(int account) {
        return MessagesController.getMainSettings(account);
    }

    // ------------------------------------------------------------------ entry

    /**
     * Called from the main dialogs screen. Runs at most once per account per
     * process: adopts an existing sync bot if there is one, otherwise asks
     * for consent before creating one through BotFather.
     */
    public static void maybeStart(final int account, final Activity activity) {
        try {
            synchronized (startedAccounts) {
                if (startedAccounts.contains(account)) {
                    return;
                }
                startedAccounts.add(account);
            }
            // Let dialogs/pins finish loading before reading or applying state.
            AndroidUtilities.runOnUIThread(() -> {
                try {
                    start(account, activity);
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            }, 2500);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static void start(int account, Activity activity) {
        if (!UserConfig.getInstance(account).isClientActivated()) {
            return;
        }
        SharedPreferences p = prefs(account);
        if (p.getBoolean(KEY_DECLINED, false)) {
            return;
        }
        long botId = p.getLong(KEY_BOT_ID, 0);
        if (botId != 0) {
            fetchAndApply(account, () -> sendIfChanged(account, false));
            return;
        }
        long failedAt = p.getLong(KEY_FAILED_AT, 0);
        if (failedAt != 0 && System.currentTimeMillis() - failedAt < FAILED_COOLDOWN_MS) {
            return;
        }
        discoverBot(account, found -> {
            if (found) {
                fetchAndApply(account, () -> sendIfChanged(account, false));
            } else {
                AndroidUtilities.runOnUIThread(() -> showConsent(account, activity));
            }
        });
    }

    private static void showConsent(final int account, final Activity activity) {
        try {
            if (activity == null || activity.isFinishing()) {
                return;
            }
            AlertDialog.Builder builder = new AlertDialog.Builder(activity);
            builder.setTitle("סנכרון NadavTelegram");
            builder.setMessage("כדי לסנכרן את הצ'אטים המוצמדים ואת הגדרות הרוח בין מכשירים, "
                    + "האפליקציה תיצור עבורך בוט אישי דרך BotFather, תשלח אליו את רשימת "
                    + "ההצמדות והגדרות הרוח, ותארכב את הצ'אט איתו. במכשיר אחר עם "
                    + "NadavTelegram הרשימה תיטען מהבוט ותוחל אוטומטית.");
            builder.setPositiveButton("אישור", (dialog, which) -> {
                try {
                    createBotViaBotFather(account);
                } catch (Throwable e) {
                    FileLog.e(e);
                    markFailed(account);
                }
            });
            builder.setNegativeButton("לא תודה", (dialog, which) -> {
                try {
                    prefs(account).edit().putBoolean(KEY_DECLINED, true).apply();
                } catch (Throwable ignored) {
                }
            });
            builder.create().show();
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    // -------------------------------------------------------------- discovery

    private interface BoolCallback {
        void run(boolean value);
    }

    private static void discoverBot(final int account, final BoolCallback callback) {
        try {
            TLMethod_bots_getAdminedBots req = new TLMethod_bots_getAdminedBots();
            ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
                boolean found = false;
                try {
                    if (error == null && response instanceof Vector) {
                        Vector vector = (Vector) response;
                        TLGen_User best = null;
                        ArrayList<TLGen_User> users = new ArrayList<>();
                        for (int i = 0; i < vector.objects.size(); i++) {
                            Object o = vector.objects.get(i);
                            if (o instanceof TLGen_User) {
                                TLGen_User user = (TLGen_User) o;
                                users.add(user);
                                if (user.bot && user.bot_can_edit && BOT_NAME.equals(displayName(user))) {
                                    if (best == null
                                            || (user.username != null && user.username.startsWith("ntg")
                                            && (best.username == null || !best.username.startsWith("ntg")))) {
                                        best = user;
                                    }
                                }
                            }
                        }
                        if (!users.isEmpty()) {
                            MessagesController.getInstance(account).putUsers(users, false);
                        }
                        if (best != null) {
                            storeBot(account, best);
                            found = true;
                        }
                    }
                } catch (Throwable e) {
                    FileLog.e(e);
                }
                callback.run(found);
            });
        } catch (Throwable e) {
            FileLog.e(e);
            callback.run(false);
        }
    }

    private static String displayName(TLGen_User user) {
        String first = user.first_name == null ? "" : user.first_name.trim();
        String last = user.last_name == null ? "" : user.last_name.trim();
        return (first + " " + last).trim();
    }

    private static void storeBot(int account, TLGen_User bot) {
        prefs(account).edit()
                .putLong(KEY_BOT_ID, bot.id)
                .putString(KEY_BOT_USERNAME, bot.username == null ? "" : bot.username)
                .putLong(KEY_BOT_ACCESS_HASH, bot.access_hash)
                .remove(KEY_FAILED_AT)
                .apply();
    }

    private static void markFailed(int account) {
        try {
            prefs(account).edit().putLong(KEY_FAILED_AT, System.currentTimeMillis()).apply();
        } catch (Throwable ignored) {
        }
    }

    // --------------------------------------------------------------- creation

    private static void createBotViaBotFather(final int account) {
        synchronized (busyAccounts) {
            if (busyAccounts.contains(account)) {
                return;
            }
            busyAccounts.add(account);
        }
        resolveUsername(account, "BotFather", botFather -> {
            try {
                if (botFather == null || !botFather.bot || !botFather.verified
                        || botFather.username == null
                        || !"BotFather".equalsIgnoreCase(botFather.username)) {
                    failCreation(account);
                    return;
                }
                final TLGen_InputPeer peer = inputPeerUser(botFather.id, botFather.access_hash);
                fetchHistory(account, peer, 1, (messages, error) -> {
                    if (error != null) {
                        failCreation(account);
                        return;
                    }
                    long baseline = maxMessageId(messages);
                    sendText(account, peer, "/newbot", (ok, err) -> {
                        if (!ok) {
                            failCreation(account);
                            return;
                        }
                        pollReply(account, peer, baseline, 0, (reply, newBaseline) -> {
                            if (reply == null || !contains(reply, "choose a name")) {
                                failCreation(account);
                                return;
                            }
                            sendText(account, peer, BOT_NAME, (ok2, err2) -> {
                                if (!ok2) {
                                    failCreation(account);
                                    return;
                                }
                                pollReply(account, peer, newBaseline, 0, (reply2, baseline2) -> {
                                    if (reply2 == null || !contains(reply2, "choose a username")) {
                                        failCreation(account);
                                        return;
                                    }
                                    sendUsernameAttempt(account, peer, baseline2, botFather.id, 0);
                                });
                            });
                        });
                    });
                });
            } catch (Throwable e) {
                FileLog.e(e);
                failCreation(account);
            }
        });
    }

    private static void sendUsernameAttempt(final int account, final TLGen_InputPeer botFatherPeer,
                                            final long baseline, final long botFatherId, final int attempt) {
        try {
            long userId = UserConfig.getInstance(account).getClientUserId();
            String username;
            if (attempt == 0) {
                username = "ntg" + userId + "syncbot";
            } else {
                int random = 100 + Utilities.fastRandom.nextInt(900);
                username = "ntg" + userId + "s" + random + "bot";
            }
            if (username.length() > 32) {
                username = "ntg" + userId + "bot";
            }
            sendText(account, botFatherPeer, username, (ok, err) -> {
                if (!ok) {
                    failCreation(account);
                    return;
                }
                pollReply(account, botFatherPeer, baseline, 0, (reply, newBaseline) -> {
                    try {
                        if (reply == null) {
                            failCreation(account);
                            return;
                        }
                        String created = extractCreatedUsername(reply);
                        if (created != null) {
                            finishCreation(account, created, botFatherId);
                            return;
                        }
                        if (contains(reply, "already taken") && attempt < 2) {
                            sendUsernameAttempt(account, botFatherPeer, newBaseline, botFatherId, attempt + 1);
                            return;
                        }
                        failCreation(account);
                    } catch (Throwable e) {
                        FileLog.e(e);
                        failCreation(account);
                    }
                });
            });
        } catch (Throwable e) {
            FileLog.e(e);
            failCreation(account);
        }
    }

    /**
     * Reads only the t.me/<username> part of BotFather's success reply.
     * The rest of that message (including the bot token) is never parsed,
     * stored, logged or used.
     */
    private static String extractCreatedUsername(String reply) {
        if (reply == null || !contains(reply, "congratulations")) {
            return null;
        }
        Matcher m = Pattern.compile("t\\.me/([A-Za-z0-9_]{5,32})").matcher(reply);
        return m.find() ? m.group(1) : null;
    }

    private static void finishCreation(final int account, String username, final long botFatherId) {
        resolveUsername(account, username, bot -> {
            try {
                synchronized (busyAccounts) {
                    busyAccounts.remove(account);
                }
                if (bot == null || !bot.bot) {
                    markFailed(account);
                    return;
                }
                storeBot(account, bot);
                sendIfChanged(account, true);
                archiveDialog(account, bot.id);
                archiveDialog(account, botFatherId);
            } catch (Throwable e) {
                FileLog.e(e);
                markFailed(account);
            }
        });
    }

    private static void failCreation(int account) {
        synchronized (busyAccounts) {
            busyAccounts.remove(account);
        }
        markFailed(account);
    }

    private interface ReplyCallback {
        void run(String reply, long newBaseline);
    }

    /** Bounded polling for BotFather's next incoming message. No retry loop beyond MAX_POLLS. */
    private static void pollReply(final int account, final TLGen_InputPeer peer, final long baseline,
                                  final int poll, final ReplyCallback callback) {
        Utilities.stageQueue.postRunnable(() -> {
            try {
                fetchHistory(account, peer, 5, (messages, error) -> {
                    try {
                        if (error != null) {
                            // Includes FLOOD_WAIT: stop, do not retry.
                            callback.run(null, baseline);
                            return;
                        }
                        TLRPC.Message newestIncoming = null;
                        long newBaseline = baseline;
                        if (messages != null) {
                            for (TLRPC.Message message : messages) {
                                newBaseline = Math.max(newBaseline, message.id);
                                if (!message.out && message.id > baseline
                                        && (newestIncoming == null || message.id > newestIncoming.id)) {
                                    newestIncoming = message;
                                }
                            }
                        }
                        if (newestIncoming != null) {
                            callback.run(newestIncoming.message, newBaseline);
                        } else if (poll + 1 >= MAX_POLLS) {
                            callback.run(null, newBaseline);
                        } else {
                            Utilities.stageQueue.postRunnable(
                                    () -> pollReply(account, peer, baseline, poll + 1, callback),
                                    POLL_DELAY_MS);
                        }
                    } catch (Throwable e) {
                        FileLog.e(e);
                        callback.run(null, baseline);
                    }
                });
            } catch (Throwable e) {
                FileLog.e(e);
                callback.run(null, baseline);
            }
        }, poll == 0 ? POLL_DELAY_MS : 0);
    }

    private static boolean contains(String text, String needle) {
        return text != null && text.toLowerCase(Locale.US).contains(needle);
    }

    private static long maxMessageId(ArrayList<TLRPC.Message> messages) {
        long max = 0;
        if (messages != null) {
            for (TLRPC.Message message : messages) {
                max = Math.max(max, message.id);
            }
        }
        return max;
    }

    // ------------------------------------------------------------- primitives

    private interface UserCallback {
        void run(TLGen_User user);
    }

    private static void resolveUsername(final int account, String username, final UserCallback callback) {
        try {
            TLMethod_contacts_resolveUsername req = new TLMethod_contacts_resolveUsername();
            req.username = username;
            ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
                TLGen_User found = null;
                try {
                    if (error == null && response instanceof TLGen_contacts_ResolvedPeer) {
                        TLGen_contacts_ResolvedPeer res = (TLGen_contacts_ResolvedPeer) response;
                        MessagesController.getInstance(account).putUsers(res.users, false);
                        MessagesController.getInstance(account).putChats(res.chats, false);
                        long peerId = MessageObject.getPeerId(res.peer);
                        for (TLGen_User user : res.users) {
                            if (user.id == peerId) {
                                found = user;
                                break;
                            }
                        }
                    }
                } catch (Throwable e) {
                    FileLog.e(e);
                }
                callback.run(found);
            });
        } catch (Throwable e) {
            FileLog.e(e);
            callback.run(null);
        }
    }

    private interface HistoryCallback {
        void run(ArrayList<TLRPC.Message> messages, TLRPC.TL_error error);
    }

    private static void fetchHistory(final int account, TLGen_InputPeer peer, int limit,
                                     final HistoryCallback callback) {
        try {
            TLMethod_messages_getHistory req = new TLMethod_messages_getHistory();
            req.peer = peer;
            req.limit = limit;
            ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
                try {
                    if (error != null || !(response instanceof TLGen_messages_Messages)) {
                        callback.run(null, error != null ? error : new TLRPC.TL_error());
                        return;
                    }
                    TLGen_messages_Messages res = (TLGen_messages_Messages) response;
                    MessagesController.getInstance(account).putUsers(res.users, false);
                    MessagesController.getInstance(account).putChats(res.chats, false);
                    callback.run(new ArrayList<>(res.messages), null);
                } catch (Throwable e) {
                    FileLog.e(e);
                    callback.run(null, new TLRPC.TL_error());
                }
            });
        } catch (Throwable e) {
            FileLog.e(e);
            callback.run(null, new TLRPC.TL_error());
        }
    }

    private interface SendCallback {
        void run(boolean ok, TLRPC.TL_error error);
    }

    private static void sendText(final int account, TLGen_InputPeer peer, String text,
                                 final SendCallback callback) {
        try {
            TLRPC.TL_messages_sendMessage req = new TLRPC.TL_messages_sendMessage();
            req.peer = peer;
            req.message = text;
            req.random_id = Utilities.random.nextLong();
            req.no_webpage = true;
            req.silent = true;
            ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
                try {
                    if (error == null && response instanceof org.telegram.tlgen.TLGen_Updates) {
                        MessagesController.getInstance(account)
                                .processUpdates((org.telegram.tlgen.TLGen_Updates) response, false);
                    }
                } catch (Throwable e) {
                    FileLog.e(e);
                }
                if (callback != null) {
                    callback.run(error == null, error);
                }
            });
        } catch (Throwable e) {
            FileLog.e(e);
            if (callback != null) {
                callback.run(false, new TLRPC.TL_error());
            }
        }
    }

    private static TLGen_InputPeer_inputPeerUser inputPeerUser(long userId, long accessHash) {
        TLGen_InputPeer_inputPeerUser peer = new TLGen_InputPeer_inputPeerUser();
        peer.user_id = userId;
        peer.access_hash = accessHash;
        return peer;
    }

    private static TLGen_InputPeer botPeer(int account) {
        SharedPreferences p = prefs(account);
        long botId = p.getLong(KEY_BOT_ID, 0);
        if (botId == 0) {
            return null;
        }
        long accessHash = p.getLong(KEY_BOT_ACCESS_HASH, 0);
        if (accessHash == 0) {
            TLGen_User user = MessagesController.getInstance(account).getUser(botId);
            if (user != null) {
                accessHash = user.access_hash;
            }
        }
        return inputPeerUser(botId, accessHash);
    }

    private static void archiveDialog(final int account, final long dialogId) {
        if (dialogId == 0) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            try {
                MessagesController mc = MessagesController.getInstance(account);
                TLGen_Dialog dialog = mc.dialogs_dict.get(dialogId);
                if (dialog != null && dialog.folder_id != 1) {
                    mc.addDialogToFolder(dialogId, 1, 0, 0);
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }, 1000);
    }

    // ---------------------------------------------------------------- payload

    /** Body lines: ghost toggles, then one line per pinned chat, top first. */
    private static String buildBody(int account) {
        StringBuilder sb = new StringBuilder();
        sb.append("ghost=")
                .append(NadavGhost.get(account, NadavGhost.KEY_LAST_SEEN) ? '1' : '0')
                .append(NadavGhost.get(account, NadavGhost.KEY_ONLINE) ? '1' : '0')
                .append(NadavGhost.get(account, NadavGhost.KEY_PHONE) ? '1' : '0')
                .append(NadavGhost.get(account, NadavGhost.KEY_TYPING) ? '1' : '0')
                .append('\n');
        long botId = prefs(account).getLong(KEY_BOT_ID, 0);
        MessagesController mc = MessagesController.getInstance(account);
        ArrayList<TLGen_Dialog> pinned = new ArrayList<>();
        for (int i = 0; i < mc.dialogs_dict.size(); i++) {
            TLGen_Dialog dialog = mc.dialogs_dict.valueAt(i);
            if (dialog == null || !dialog.pinned || dialog.folder_id != 0) {
                continue;
            }
            if (dialog.id == botId || DialogObject.isEncryptedDialog(dialog.id)
                    || DialogObject.isFolderDialogId(dialog.id)) {
                continue;
            }
            pinned.add(dialog);
        }
        Collections.sort(pinned, (a, b) -> Integer.compare(b.pinnedNum, a.pinnedNum));
        for (TLGen_Dialog dialog : pinned) {
            int type;
            long accessHash = 0;
            if (dialog.id > 0) {
                type = 0;
                TLGen_User user = mc.getUser(dialog.id);
                if (user != null) {
                    accessHash = user.access_hash;
                }
            } else {
                org.telegram.tlgen.TLGen_Chat chat = mc.getChat(-dialog.id);
                if (chat != null && ChatObject.isChannel(chat)) {
                    type = 2;
                    accessHash = chat.access_hash;
                } else {
                    type = 1;
                }
            }
            sb.append(dialog.id).append(',').append(accessHash).append(',')
                    .append(type).append(',').append(dialog.pinnedNum).append('\n');
        }
        return sb.toString();
    }

    /**
     * Hash input without pinnedNum: applying a payload renumbers pins
     * locally, and that alone must not count as a change worth sending back
     * (otherwise two devices would bounce the same list forever).
     */
    private static String normalize(String body) {
        StringBuilder sb = new StringBuilder();
        for (String line : body.split("\n")) {
            line = line.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("ghost=")) {
                sb.append(line).append('\n');
            } else {
                String[] fields = line.split(",");
                for (int i = 0; i < Math.min(3, fields.length); i++) {
                    if (i > 0) {
                        sb.append(',');
                    }
                    sb.append(fields[i].trim());
                }
                sb.append('\n');
            }
        }
        return sb.toString();
    }

    private static String hash(String body) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(body.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format(Locale.US, "%02x", b));
            }
            return sb.toString();
        } catch (Throwable e) {
            return String.valueOf(body.hashCode());
        }
    }

    private static ArrayList<String> buildParts(String body, long timestamp) {
        ArrayList<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String line : body.split("\n")) {
            if (line.isEmpty()) {
                continue;
            }
            if (current.length() > 0 && current.length() + line.length() + 1 > MAX_PART_CHARS) {
                chunks.add(current.toString());
                current.setLength(0);
            }
            current.append(line).append('\n');
        }
        if (current.length() > 0 || chunks.isEmpty()) {
            chunks.add(current.toString());
        }
        ArrayList<String> parts = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            parts.add(HEADER + " " + timestamp + " " + (i + 1) + "/" + chunks.size()
                    + "\n" + chunks.get(i));
        }
        return parts;
    }

    // ------------------------------------------------------------------- send

    /**
     * Debounced sync after a pin change or ghost confirm. Sends both lists
     * together; a no-op while applying a payload or when no bot is known.
     */
    public static void scheduleSync(final int account) {
        try {
            synchronized (applyingAccounts) {
                if (applyingAccounts.contains(account)) {
                    return;
                }
            }
            if (prefs(account).getLong(KEY_BOT_ID, 0) == 0
                    || prefs(account).getBoolean(KEY_DECLINED, false)) {
                return;
            }
            synchronized (pendingSync) {
                Runnable previous = pendingSync.get(account);
                if (previous != null) {
                    Utilities.stageQueue.cancelRunnable(previous);
                }
                Runnable runnable = () -> {
                    synchronized (pendingSync) {
                        pendingSync.remove(account);
                    }
                    try {
                        sendIfChanged(account, false);
                    } catch (Throwable e) {
                        FileLog.e(e);
                    }
                };
                pendingSync.put(account, runnable);
                Utilities.stageQueue.postRunnable(runnable, DEBOUNCE_MS);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static void sendIfChanged(final int account, final boolean force) {
        // Collect state on the UI thread, where dialogs are mutated.
        AndroidUtilities.runOnUIThread(() -> {
            try {
                final TLGen_InputPeer peer = botPeer(account);
                if (peer == null) {
                    return;
                }
                final String body = buildBody(account);
                final String bodyHash = hash(normalize(body));
                if (!force && bodyHash.equals(prefs(account).getString(KEY_LAST_HASH, ""))) {
                    return;
                }
                final long timestamp = System.currentTimeMillis();
                final ArrayList<String> parts = buildParts(body, timestamp);
                sendParts(account, peer, parts, 0, ok -> {
                    try {
                        if (ok) {
                            prefs(account).edit()
                                    .putString(KEY_LAST_HASH, bodyHash)
                                    .putLong(KEY_LAST_SENT_TS, timestamp)
                                    .apply();
                            archiveDialog(account, prefs(account).getLong(KEY_BOT_ID, 0));
                        }
                        // On failure (including FLOOD_WAIT) stop; the next
                        // change or app start retries because the hash differs.
                    } catch (Throwable e) {
                        FileLog.e(e);
                    }
                });
            } catch (Throwable e) {
                FileLog.e(e);
            }
        });
    }

    private static void sendParts(final int account, final TLGen_InputPeer peer,
                                  final ArrayList<String> parts, final int index,
                                  final BoolCallback done) {
        if (index >= parts.size()) {
            done.run(true);
            return;
        }
        sendText(account, peer, parts.get(index), (ok, error) -> {
            if (!ok) {
                done.run(false);
                return;
            }
            sendParts(account, peer, parts, index + 1, done);
        });
    }

    // ------------------------------------------------------------------ apply

    private static void fetchAndApply(final int account, final Runnable after) {
        try {
            TLGen_InputPeer peer = botPeer(account);
            if (peer == null) {
                after.run();
                return;
            }
            fetchHistory(account, peer, 50, (messages, error) -> {
                try {
                    if (error == null && messages != null) {
                        ParsedPayload payload = parseLatest(messages);
                        if (payload != null) {
                            long lastSent = prefs(account).getLong(KEY_LAST_SENT_TS, 0);
                            long lastApplied = prefs(account).getLong(KEY_LAST_APPLIED_TS, 0);
                            if (payload.timestamp > lastSent && payload.timestamp > lastApplied) {
                                applyPayload(account, payload);
                                prefs(account).edit()
                                        .putLong(KEY_LAST_APPLIED_TS, payload.timestamp)
                                        .putString(KEY_LAST_HASH, hash(normalize(payload.body)))
                                        .apply();
                            }
                        }
                    }
                    archiveDialog(account, prefs(account).getLong(KEY_BOT_ID, 0));
                } catch (Throwable e) {
                    FileLog.e(e);
                }
                after.run();
            });
        } catch (Throwable e) {
            FileLog.e(e);
            after.run();
        }
    }

    private static class ParsedPayload {
        long timestamp;
        String body;
    }

    /** Latest complete outgoing NTGSYNC1 payload in the history, if any. */
    private static ParsedPayload parseLatest(ArrayList<TLRPC.Message> messages) {
        Map<Long, Map<Integer, String>> byTimestamp = new HashMap<>();
        Map<Long, Integer> totals = new HashMap<>();
        for (TLRPC.Message message : messages) {
            if (!message.out || message.message == null
                    || !message.message.startsWith(HEADER + " ")) {
                continue;
            }
            try {
                int newline = message.message.indexOf('\n');
                if (newline < 0) {
                    continue;
                }
                String[] head = message.message.substring(0, newline).trim().split("\\s+");
                if (head.length != 3) {
                    continue;
                }
                long timestamp = Long.parseLong(head[1]);
                String[] partInfo = head[2].split("/");
                int part = Integer.parseInt(partInfo[0]);
                int total = Integer.parseInt(partInfo[1]);
                if (part < 1 || total < 1 || part > total || total > 100) {
                    continue;
                }
                Map<Integer, String> parts = byTimestamp.get(timestamp);
                if (parts == null) {
                    parts = new HashMap<>();
                    byTimestamp.put(timestamp, parts);
                    totals.put(timestamp, total);
                }
                parts.put(part, message.message.substring(newline + 1));
            } catch (Throwable ignored) {
            }
        }
        long bestTimestamp = 0;
        String bestBody = null;
        for (Map.Entry<Long, Map<Integer, String>> entry : byTimestamp.entrySet()) {
            int total = totals.get(entry.getKey());
            if (entry.getValue().size() < total) {
                continue;
            }
            StringBuilder body = new StringBuilder();
            boolean complete = true;
            for (int i = 1; i <= total; i++) {
                String part = entry.getValue().get(i);
                if (part == null) {
                    complete = false;
                    break;
                }
                body.append(part);
            }
            if (complete && entry.getKey() > bestTimestamp) {
                bestTimestamp = entry.getKey();
                bestBody = body.toString();
            }
        }
        if (bestBody == null) {
            return null;
        }
        ParsedPayload payload = new ParsedPayload();
        payload.timestamp = bestTimestamp;
        payload.body = bestBody;
        return payload;
    }

    private static void applyPayload(final int account, final ParsedPayload payload) {
        AndroidUtilities.runOnUIThread(() -> {
            synchronized (applyingAccounts) {
                applyingAccounts.add(account);
            }
            try {
                ArrayList<Long> pinIds = new ArrayList<>();
                for (String line : payload.body.split("\n")) {
                    line = line.trim();
                    if (line.startsWith("ghost=") && line.length() >= 10) {
                        String flags = line.substring(6, 10);
                        NadavGhost.set(account, NadavGhost.KEY_LAST_SEEN, flags.charAt(0) == '1');
                        NadavGhost.set(account, NadavGhost.KEY_ONLINE, flags.charAt(1) == '1');
                        NadavGhost.set(account, NadavGhost.KEY_PHONE, flags.charAt(2) == '1');
                        NadavGhost.set(account, NadavGhost.KEY_TYPING, flags.charAt(3) == '1');
                    } else if (!line.isEmpty()) {
                        String[] fields = line.split(",");
                        if (fields.length >= 1) {
                            try {
                                pinIds.add(Long.parseLong(fields[0].trim()));
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                }
                NadavGhost.applyPrivacy(account);

                MessagesController mc = MessagesController.getInstance(account);
                long botId = prefs(account).getLong(KEY_BOT_ID, 0);
                // Bottom first, so the payload's top pin ends up on top.
                // Loaded dialogs are unpinned/repinned locally (taskId -1,
                // no server request) to reproduce the exact order. Dialogs
                // not loaded yet only get their pinned flag persisted in the
                // local DB, so they appear pinned once they load; their exact
                // position relative to loaded pins is then approximate.
                // Other pins are never removed.
                for (int i = pinIds.size() - 1; i >= 0; i--) {
                    long dialogId = pinIds.get(i);
                    if (dialogId == botId || DialogObject.isEncryptedDialog(dialogId)) {
                        continue;
                    }
                    TLGen_Dialog dialog = mc.dialogs_dict.get(dialogId);
                    if (dialog != null && dialog.folder_id == 0) {
                        if (dialog.pinned) {
                            mc.pinDialog(dialogId, false, null, -1);
                        }
                        mc.pinDialog(dialogId, true, null, -1);
                    } else if (dialog == null) {
                        MessagesStorage.getInstance(account)
                                .setDialogPinned(dialogId, pinIds.size() - i);
                    }
                }
            } catch (Throwable e) {
                FileLog.e(e);
            } finally {
                synchronized (applyingAccounts) {
                    applyingAccounts.remove(account);
                }
            }
        });
    }
}
