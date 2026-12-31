package org.telegram.messenger;

import android.content.SharedPreferences;
import android.text.TextUtils;

import org.telegram.tgnet.TLRPC;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * NadavTelegram: checks Google Drive links in messages (unauthenticated) so the
 * chat bubble can label dead links "מחוק" and no-access links "גישה".
 *
 * Algorithm (verified externally with curl, no auth):
 *  - HEAD https://drive.google.com/open?id=&lt;id&gt; without following redirects:
 *      404 -&gt; DELETED; redirect to accounts.google.com -&gt; ACCESS;
 *      redirect to /file/ or /drive/folders/ -&gt; exists.
 *  - For existing files, GET https://drive.google.com/uc?export=download&amp;id=&lt;id&gt;
 *    following redirects, read the first ~3KB:
 *      "Can't download file" -&gt; ACCESS; "Virus scan warning" or binary -&gt; OK;
 *      404 -&gt; DELETED.
 *  - 429 / 5xx / timeout / anything unexpected -&gt; UNKNOWN (no label shown,
 *    never reported as deleted).
 *
 * Results are cached in memory and in prefs for 24h. At most 4 checks run
 * concurrently; identical ids are de-duplicated while in flight. UNKNOWN
 * results are retried at most once per 10 minutes per id. Every entry point
 * is defensive: failures degrade to UNKNOWN instead of crashing.
 */
public final class NadavDriveCheck {

    public static final int UNKNOWN = 0;
    public static final int OK = 1;
    public static final int DELETED = 2;
    public static final int ACCESS = 3;

    private static final long CACHE_TTL_MS = 24L * 60 * 60 * 1000;
    private static final long UNKNOWN_RETRY_MS = 10L * 60 * 1000;
    private static final String PREF_PREFIX = "nadav_drive_";
    private static final String USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36";

    // drive.google.com/file/d/<id>, /drive/folders/<id>, /drive/u/0/folders/<id>,
    // /open?id=<id>, /uc?...&id=<id>, /thumbnail?id=<id>
    private static final Pattern PATTERN_FILE =
            Pattern.compile("drive\\.google\\.com/file/d/([A-Za-z0-9_\\-]{10,})");
    private static final Pattern PATTERN_FOLDER =
            Pattern.compile("drive\\.google\\.com/drive/(?:u/\\d+/)?folders/([A-Za-z0-9_\\-]{10,})");
    private static final Pattern PATTERN_ID_PARAM =
            Pattern.compile("drive\\.google\\.com/(?:open|uc|thumbnail)\\?[^\\s\"'<>]*?\\bid=([A-Za-z0-9_\\-]{10,})");

    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "NadavDriveCheck");
        t.setDaemon(true);
        return t;
    });

    /** id -> {result, timestampMs} */
    private static final ConcurrentHashMap<String, long[]> CACHE = new ConcurrentHashMap<>();
    /** id -> timestamp of last UNKNOWN attempt (in-memory only) */
    private static final ConcurrentHashMap<String, Long> UNKNOWN_AT = new ConcurrentHashMap<>();
    private static final Set<String> IN_FLIGHT = Collections.synchronizedSet(new HashSet<>());
    /** id -> UI callbacks waiting for that id */
    private static final ConcurrentHashMap<String, List<Runnable>> WAITERS = new ConcurrentHashMap<>();

    private NadavDriveCheck() {
    }

    private static final class DriveLink {
        final String id;
        final boolean folderHint;

        DriveLink(String id, boolean folderHint) {
            this.id = id;
            this.folderHint = folderHint;
        }
    }

    /**
     * Returns the label to show for this message right now (UNKNOWN = show
     * nothing) and schedules background checks for any not-yet-known Drive ids.
     * If a check was scheduled (or is already running) and {@code onResult} is
     * non-null, it is invoked on the UI thread when a result lands.
     * Priority across multiple links: DELETED &gt; ACCESS &gt; OK; a known bad
     * result is shown even while other links are still unknown.
     */
    public static int labelFor(MessageObject messageObject, Runnable onResult) {
        try {
            List<DriveLink> links = extract(messageObject);
            if (links.isEmpty()) {
                return UNKNOWN;
            }
            int worst = UNKNOWN;
            boolean anyUnknown = false;
            for (DriveLink link : links) {
                int result = cachedResult(link.id);
                if (result == UNKNOWN) {
                    anyUnknown = true;
                    requestCheck(link, onResult);
                } else if (result == DELETED) {
                    return DELETED;
                } else if (result == ACCESS) {
                    worst = ACCESS;
                } else if (worst == UNKNOWN) {
                    worst = OK;
                }
            }
            if (anyUnknown && worst == OK) {
                // Don't claim OK while another link is still unchecked.
                return UNKNOWN;
            }
            return worst;
        } catch (Throwable e) {
            return UNKNOWN;
        }
    }

    private static List<DriveLink> extract(MessageObject messageObject) {
        List<DriveLink> links = new ArrayList<>();
        if (messageObject == null || messageObject.messageOwner == null) {
            return links;
        }
        Set<String> seen = new HashSet<>();
        StringBuilder text = new StringBuilder();
        try {
            TLRPC.Message owner = messageObject.messageOwner;
            if (!TextUtils.isEmpty(owner.message)) {
                text.append(owner.message).append('\n');
            }
            if (owner.entities != null) {
                for (TLRPC.MessageEntity entity : owner.entities) {
                    if (entity != null && !TextUtils.isEmpty(entity.url)) {
                        text.append(entity.url).append('\n');
                    }
                }
            }
            if (!TextUtils.isEmpty(messageObject.caption)) {
                text.append(messageObject.caption).append('\n');
            }
        } catch (Throwable ignored) {
        }
        if (text.indexOf("drive.google.com") < 0) {
            return links;
        }
        collect(PATTERN_FOLDER, text, true, seen, links);
        collect(PATTERN_FILE, text, false, seen, links);
        collect(PATTERN_ID_PARAM, text, false, seen, links);
        return links;
    }

    private static void collect(Pattern pattern, CharSequence text, boolean folderHint,
                                Set<String> seen, List<DriveLink> out) {
        try {
            Matcher m = pattern.matcher(text);
            while (m.find()) {
                String id = m.group(1);
                if (id != null && seen.add(id)) {
                    out.add(new DriveLink(id, folderHint));
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static int cachedResult(String id) {
        try {
            long[] entry = CACHE.get(id);
            if (entry == null) {
                entry = readPrefs(id);
                if (entry != null) {
                    CACHE.put(id, entry);
                }
            }
            if (entry != null && System.currentTimeMillis() - entry[1] < CACHE_TTL_MS) {
                return (int) entry[0];
            }
        } catch (Throwable ignored) {
        }
        return UNKNOWN;
    }

    private static void requestCheck(DriveLink link, Runnable onResult) {
        try {
            if (onResult != null) {
                List<Runnable> waiters = WAITERS.get(link.id);
                if (waiters == null) {
                    waiters = Collections.synchronizedList(new ArrayList<>());
                    List<Runnable> prev = WAITERS.putIfAbsent(link.id, waiters);
                    if (prev != null) {
                        waiters = prev;
                    }
                }
                synchronized (waiters) {
                    if (!waiters.contains(onResult)) {
                        waiters.add(onResult);
                    }
                }
            }
            Long unknownAt = UNKNOWN_AT.get(link.id);
            if (unknownAt != null && System.currentTimeMillis() - unknownAt < UNKNOWN_RETRY_MS) {
                return; // waiter stays registered for the eventual retry
            }
            if (!IN_FLIGHT.add(link.id)) {
                return; // already checking; waiter above will be notified
            }
            EXECUTOR.execute(() -> {
                int result = UNKNOWN;
                try {
                    result = check(link);
                } catch (Throwable ignored) {
                }
                finish(link.id, result);
            });
        } catch (Throwable ignored) {
            IN_FLIGHT.remove(link.id);
        }
    }

    private static void finish(String id, int result) {
        try {
            IN_FLIGHT.remove(id);
            if (result == UNKNOWN) {
                UNKNOWN_AT.put(id, System.currentTimeMillis());
            } else {
                UNKNOWN_AT.remove(id);
                long now = System.currentTimeMillis();
                CACHE.put(id, new long[]{result, now});
                writePrefs(id, result, now);
            }
            List<Runnable> waiters = WAITERS.remove(id);
            if (waiters != null) {
                // Also notify on UNKNOWN so cells re-register for the retry.
                final List<Runnable> copy;
                synchronized (waiters) {
                    copy = new ArrayList<>(waiters);
                }
                AndroidUtilities.runOnUIThread(() -> {
                    for (Runnable r : copy) {
                        try {
                            r.run();
                        } catch (Throwable ignored) {
                        }
                    }
                });
            }
        } catch (Throwable ignored) {
        }
    }

    /** The verified unauthenticated check. Runs on a background thread. */
    private static int check(DriveLink link) {
        HttpURLConnection conn = null;
        try {
            conn = open("https://drive.google.com/open?id=" + link.id, "HEAD", false);
            int code = conn.getResponseCode();
            String location = conn.getHeaderField("Location");
            if (code == 404) {
                return DELETED;
            }
            if (code == 429 || code >= 500) {
                return UNKNOWN;
            }
            boolean exists = false;
            boolean folder = link.folderHint;
            if (code >= 300 && code < 400 && location != null) {
                if (location.contains("accounts.google.com")) {
                    return ACCESS;
                }
                if (location.contains("/drive/folders/") || location.contains("/folders/")) {
                    exists = true;
                    folder = true;
                } else if (location.contains("/file/") || location.contains("docs.google.com")) {
                    exists = true;
                } else {
                    return UNKNOWN;
                }
            } else if (code == 200) {
                exists = true;
            } else {
                return UNKNOWN;
            }
            if (!exists) {
                return UNKNOWN;
            }
            if (folder) {
                // Folder exists and is not behind a sign-in redirect.
                return OK;
            }
            return checkFileDownload(link.id);
        } catch (Throwable e) {
            return UNKNOWN;
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static int checkFileDownload(String id) {
        HttpURLConnection conn = null;
        try {
            conn = open("https://drive.google.com/uc?export=download&id=" + id, "GET", true);
            int code = conn.getResponseCode();
            if (code == 404) {
                return DELETED;
            }
            if (code == 429 || code >= 500) {
                return UNKNOWN;
            }
            if (code != 200) {
                return UNKNOWN;
            }
            String contentType = conn.getContentType();
            byte[] buf = new byte[3072];
            int total = 0;
            try (InputStream in = conn.getInputStream()) {
                int n;
                while (total < buf.length && (n = in.read(buf, total, buf.length - total)) > 0) {
                    total += n;
                }
            }
            if (total == 0) {
                return UNKNOWN;
            }
            String body = new String(buf, 0, total, "UTF-8");
            if (body.contains("Can't download file") || body.contains("Can’t download file")) {
                return ACCESS;
            }
            if (body.contains("Virus scan warning")) {
                return OK;
            }
            if (body.contains("accounts.google.com") || body.contains("Sign in")) {
                return ACCESS;
            }
            boolean html = (contentType != null && contentType.contains("text/html"))
                    || body.trim().startsWith("<");
            if (!html) {
                return OK; // binary download started
            }
            return UNKNOWN;
        } catch (Throwable e) {
            return UNKNOWN;
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static HttpURLConnection open(String url, String method, boolean follow) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod(method);
        conn.setInstanceFollowRedirects(follow);
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(5000);
        conn.setRequestProperty("User-Agent", USER_AGENT);
        conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
        return conn;
    }

    private static long[] readPrefs(String id) {
        try {
            SharedPreferences prefs = MessagesController.getGlobalMainSettings();
            String value = prefs.getString(PREF_PREFIX + id, null);
            if (value == null) {
                return null;
            }
            int sep = value.indexOf('|');
            if (sep <= 0) {
                return null;
            }
            int result = Integer.parseInt(value.substring(0, sep));
            long time = Long.parseLong(value.substring(sep + 1));
            if (result == UNKNOWN) {
                return null;
            }
            return new long[]{result, time};
        } catch (Throwable e) {
            return null;
        }
    }

    private static void writePrefs(String id, int result, long time) {
        try {
            MessagesController.getGlobalMainSettings().edit()
                    .putString(PREF_PREFIX + id, result + "|" + time)
                    .apply();
        } catch (Throwable ignored) {
        }
    }
}
