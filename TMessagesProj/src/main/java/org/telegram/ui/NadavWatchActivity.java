package org.telegram.ui;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NadavWatch;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.tlgen.TLGen_Chat;
import org.telegram.tlgen.TLMethod_messages_getHistory;
import org.telegram.tlgen.TLGen_messages_Messages;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.LayoutHelper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * NadavTelegram Watch screen ("צפייה"): Netflix-style dark home over the
 * series channels of the "מסך צפייה" community. Each channel is one series;
 * episodes are parsed from captions "עונה N פרק M", sorted and deduped.
 * Playback uses the existing PhotoViewer player (fullscreen, speeds to x4,
 * background playback already implemented).
 */
public class NadavWatchActivity extends BaseFragment {

    private static final int BG = 0xFF0B0B0F;
    private static final int CARD = 0xFF1A1A22;
    private static final int RED = 0xFFE50914;
    private static final Pattern EPISODE_PATTERN = Pattern.compile("עונה\\s*(\\d+)\\s*פרק\\s*(\\d+)");
    private static final Pattern YEAR_PATTERN = Pattern.compile("\\((\\d{4})");

    private enum Section { SERIES, MOVIES, RECENT, FAVORITES }

    private static class SeriesItem {
        String name;
        long dialogId;
        boolean movie;
    }

    private static class Episode {
        int season;
        int episode;
        TLRPC.Message message;
        double durationSec;
    }

    private FrameLayout root;
    private LinearLayout homeContainer;
    private LinearLayout detailContainer;
    private Section section = Section.SERIES;
    private String query = "";

    public NadavWatchActivity(Bundle args) {
        super(args);
    }

    private int dp(float v) {
        return AndroidUtilities.dp(v);
    }

    @Override
    public View createView(Context context) {
        actionBar.setBackgroundColor(BG);
        actionBar.setTitle("צפייה");
        actionBar.setTitleColor(Color.WHITE);

        root = new FrameLayout(context);
        root.setBackgroundColor(BG);

        homeContainer = new LinearLayout(context);
        homeContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(homeContainer, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        detailContainer = new LinearLayout(context);
        detailContainer.setOrientation(LinearLayout.VERTICAL);
        detailContainer.setVisibility(View.GONE);
        root.addView(detailContainer, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        buildHome(context);
        fragmentView = root;
        return fragmentView;
    }

    private List<SeriesItem> allItems() {
        List<SeriesItem> out = new ArrayList<>();
        for (String[] row : NadavWatch.SERIES_CHANNELS) {
            SeriesItem item = new SeriesItem();
            item.name = row[0];
            item.dialogId = NadavWatch.internalDialogId(Long.parseLong(row[1]));
            item.movie = false;
            out.add(item);
        }
        for (long id : NadavWatch.MOVIE_CHANNELS) {
            SeriesItem item = new SeriesItem();
            item.dialogId = NadavWatch.internalDialogId(id);
            TLGen_Chat chat = getMessagesController().getChat(-item.dialogId);
            item.name = chat != null && chat.title != null ? chat.title : "סרט";
            item.movie = true;
            out.add(item);
        }
        return out;
    }

    private boolean isJoined(long dialogId) {
        try {
            if (getMessagesController().dialogs_dict.get(dialogId) != null) {
                return true;
            }
            TLGen_Chat chat = getMessagesController().getChat(-dialogId);
            return chat != null && !ChatObject.isNotInChat(chat);
        } catch (Throwable e) {
            return false;
        }
    }

    // Poster thumbnails from episode videos (channels have no photo).
    private static final Map<Long, TLRPC.Document> posterCache = new HashMap<>();
    private static final Set<Long> posterLoading = new HashSet<>();

    private void loadPoster(SeriesItem item, BackupImageView poster) {
        TLRPC.Document cached = posterCache.get(item.dialogId);
        if (cached != null) {
            setPosterImage(poster, cached);
            return;
        }
        if (!posterLoading.add(item.dialogId)) {
            return;
        }
        TLMethod_messages_getHistory req = new TLMethod_messages_getHistory();
        req.peer = getMessagesController().getInputPeer(item.dialogId);
        req.limit = 30;
        ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> {
            posterLoading.remove(item.dialogId);
            if (error != null || response == null) {
                return;
            }
            TLGen_messages_Messages res = (TLGen_messages_Messages) response;
            if (res.chats != null && !res.chats.isEmpty()) {
                getMessagesController().putChats(res.chats, false);
            }
            TLRPC.Document best = null;
            int bestKey = Integer.MAX_VALUE;
            for (TLRPC.Message message : res.messages) {
                if (message == null || message.media == null || message.media.document == null
                        || message.media.document.thumbs == null || message.media.document.thumbs.isEmpty()) {
                    continue;
                }
                int key = Integer.MAX_VALUE - 1;
                if (message.message != null) {
                    Matcher m = EPISODE_PATTERN.matcher(message.message);
                    if (m.find()) {
                        key = Integer.parseInt(m.group(1)) * 10000 + Integer.parseInt(m.group(2));
                    }
                }
                if (key < bestKey) {
                    bestKey = key;
                    best = message.media.document;
                }
            }
            if (best != null) {
                posterCache.put(item.dialogId, best);
                final TLRPC.Document doc = best;
                AndroidUtilities.runOnUIThread(() -> setPosterImage(poster, doc));
            }
        });
    }

    private void setPosterImage(BackupImageView poster, TLRPC.Document document) {
        try {
            TLRPC.PhotoSize thumb = null;
            for (TLRPC.PhotoSize size : document.thumbs) {
                if (thumb == null || size.w * size.h > thumb.w * thumb.h) {
                    thumb = size;
                }
            }
            if (thumb != null) {
                poster.setImage(ImageLocation.getForDocument(thumb, document), "200_300", (android.graphics.drawable.Drawable) null, document);
            }
        } catch (Throwable ignored) {
        }
    }

    private void buildHome(Context context) {
        homeContainer.removeAllViews();

        TextView logo = new TextView(context);
        logo.setText("צפייה");
        logo.setTextColor(RED);
        logo.setTextSize(30);
        logo.setTypeface(Typeface.DEFAULT_BOLD);
        logo.setPadding(dp(16), dp(10), dp(16), dp(2));
        homeContainer.addView(logo);

        EditText search = new EditText(context);
        search.setHint("חיפוש סדרה או סרט…");
        search.setHintTextColor(0xFF888899);
        search.setTextColor(Color.WHITE);
        search.setSingleLine(true);
        GradientDrawable searchBg = new GradientDrawable();
        searchBg.setColor(CARD);
        searchBg.setCornerRadius(dp(10));
        search.setBackground(searchBg);
        search.setPadding(dp(14), dp(10), dp(14), dp(10));
        LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        searchLp.setMargins(dp(16), dp(8), dp(16), dp(8));
        homeContainer.addView(search, searchLp);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                query = s.toString().trim();
                buildGrid(context);
            }
        });

        LinearLayout chips = new LinearLayout(context);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setPadding(dp(12), dp(4), dp(12), dp(8));
        String[] labels = {"סדרות", "סרטים", "נצפו לאחרונה", "מועדפים"};
        Section[] sections = {Section.SERIES, Section.MOVIES, Section.RECENT, Section.FAVORITES};
        for (int i = 0; i < labels.length; i++) {
            final Section target = sections[i];
            TextView chip = new TextView(context);
            chip.setText(labels[i]);
            chip.setTextSize(15);
            chip.setPadding(dp(14), dp(7), dp(14), dp(7));
            chip.setTextColor(section == target ? Color.WHITE : 0xFFBBBBCC);
            GradientDrawable chipBg = new GradientDrawable();
            chipBg.setColor(section == target ? RED : CARD);
            chipBg.setCornerRadius(dp(18));
            chip.setBackground(chipBg);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins(dp(4), 0, dp(4), 0);
            chip.setOnClickListener(v -> {
                section = target;
                buildHome(context);
            });
            chips.addView(chip, lp);
        }
        homeContainer.addView(chips);

        ScrollView scroll = new ScrollView(context);
        scroll.setTag("gridScroll");
        homeContainer.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        buildGrid(context);
    }

    private void buildGrid(Context context) {
        ScrollView scroll = homeContainer.findViewWithTag("gridScroll");
        if (scroll == null) {
            return;
        }
        scroll.removeAllViews();

        List<SeriesItem> items = new ArrayList<>();
        Set<String> favorites = NadavWatch.favorites(currentAccount);
        Set<Long> watched = NadavWatch.watchedDialogIds(currentAccount);
        for (SeriesItem item : allItems()) {
            if (section == Section.SERIES && item.movie) continue;
            if (section == Section.MOVIES && !item.movie) continue;
            if (section == Section.FAVORITES && !favorites.contains(String.valueOf(item.dialogId))) continue;
            if (section == Section.RECENT && !watched.contains(item.dialogId)) continue;
            if (!query.isEmpty() && !item.name.contains(query)) continue;
            items.add(item);
        }

        if (items.isEmpty()) {
            TextView empty = new TextView(context);
            empty.setText(section == Section.MOVIES ? "עדיין אין סרטים כאן"
                    : section == Section.FAVORITES ? "עדיין אין מועדפים — לחצו על ★ בתוך סדרה"
                    : section == Section.RECENT ? "עדיין לא צפיתם בכלום"
                    : "לא נמצאו סדרות");
            empty.setTextColor(0xFFAAAAbb);
            empty.setTextSize(17);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(24), dp(60), dp(24), dp(24));
            scroll.addView(empty);
            return;
        }

        GridLayout grid = new GridLayout(context);
        grid.setColumnCount(3);
        grid.setPadding(dp(10), dp(6), dp(10), dp(90));
        int screenWidth = context.getResources().getDisplayMetrics().widthPixels;
        int cardWidth = (screenWidth - dp(20)) / 3;

        for (SeriesItem item : items) {
            LinearLayout card = new LinearLayout(context);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(5), dp(5), dp(5), dp(10));

            FrameLayout posterFrame = new FrameLayout(context);
            GradientDrawable posterBg = new GradientDrawable();
            posterBg.setColor(CARD);
            posterBg.setCornerRadius(dp(10));
            posterFrame.setBackground(posterBg);
            BackupImageView poster = new BackupImageView(context);
            poster.setRoundRadius(dp(10));
            TLGen_Chat chat = getMessagesController().getChat(-item.dialogId);
            if (chat != null) {
                poster.setForUserOrChat(chat, new AvatarDrawable(chat));
            }
            loadPoster(item, poster);
            posterFrame.addView(poster, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
            card.addView(posterFrame, new LinearLayout.LayoutParams(cardWidth - dp(10), (int) ((cardWidth - dp(10)) * 1.45f)));

            TextView name = new TextView(context);
            name.setText(item.name);
            name.setTextColor(Color.WHITE);
            name.setTextSize(14);
            name.setMaxLines(2);
            name.setPadding(dp(2), dp(6), dp(2), 0);
            card.addView(name);

            card.setOnClickListener(v -> openSeries(context, item));
            grid.addView(card, new GridLayout.LayoutParams(
                    GridLayout.spec(GridLayout.UNDEFINED), GridLayout.spec(GridLayout.UNDEFINED)));
        }
        scroll.addView(grid);
    }

    private void openSeries(Context context, SeriesItem item) {
        homeContainer.setVisibility(View.GONE);
        detailContainer.setVisibility(View.VISIBLE);
        detailContainer.removeAllViews();

        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(8), dp(8), dp(8), dp(4));

        TextView back = new TextView(context);
        back.setText("‹ חזרה");
        back.setTextColor(Color.WHITE);
        back.setTextSize(17);
        back.setPadding(dp(8), dp(8), dp(8), dp(8));
        back.setOnClickListener(v -> {
            detailContainer.setVisibility(View.GONE);
            homeContainer.setVisibility(View.VISIBLE);
            buildGrid(context);
        });
        header.addView(back);

        TextView title = new TextView(context);
        title.setText(item.name);
        title.setTextColor(Color.WHITE);
        title.setTextSize(22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView fav = new TextView(context);
        boolean isFav = NadavWatch.favorites(currentAccount).contains(String.valueOf(item.dialogId));
        fav.setText(isFav ? "★" : "☆");
        fav.setTextColor(0xFFFFC107);
        fav.setTextSize(26);
        fav.setPadding(dp(10), dp(4), dp(10), dp(4));
        fav.setOnClickListener(v -> {
            boolean now = NadavWatch.toggleFavorite(currentAccount, item.dialogId);
            fav.setText(now ? "★" : "☆");
        });
        header.addView(fav);
        detailContainer.addView(header);

        TextView status = new TextView(context);
        status.setText("טוען פרקים…");
        status.setTextColor(0xFFAAAAbb);
        status.setTextSize(16);
        status.setPadding(dp(16), dp(12), dp(16), dp(12));
        detailContainer.addView(status);

        // Membership may simply be unloaded locally; let the server decide
        // and only show the join message if loading actually fails.
        loadEpisodes(context, item, status);
    }

    private void loadEpisodes(Context context, SeriesItem item, TextView status) {
        List<TLRPC.Message> collected = new ArrayList<>();
        boolean[] failed = {false};
        loadHistoryPage(item, 0, collected, failed, () -> {
            Map<String, Episode> byKey = new LinkedHashMap<>();
            String synopsis = null;
            String year = null;
            for (TLRPC.Message message : collected) {
                if (message == null || message.message == null) {
                    continue;
                }
                Matcher matcher = EPISODE_PATTERN.matcher(message.message);
                if (!matcher.find()) {
                    continue;
                }
                Episode ep = new Episode();
                ep.season = Integer.parseInt(matcher.group(1));
                ep.episode = Integer.parseInt(matcher.group(2));
                ep.message = message;
                if (message.media != null && message.media.document != null) {
                    ep.durationSec = MessageObject.getDocumentDuration(message.media.document);
                }
                byKey.putIfAbsent(ep.season + "-" + ep.episode, ep);
                if (synopsis == null) {
                    synopsis = extractSynopsis(message.message);
                }
                if (year == null) {
                    Matcher yearMatcher = YEAR_PATTERN.matcher(message.message);
                    if (yearMatcher.find()) {
                        year = yearMatcher.group(1);
                    }
                }
            }
            List<Episode> episodes = new ArrayList<>(byKey.values());
            Collections.sort(episodes, (a, b) -> a.season != b.season
                    ? Integer.compare(a.season, b.season)
                    : Integer.compare(a.episode, b.episode));
            final String finalSynopsis = synopsis;
            final String finalYear = year;
            AndroidUtilities.runOnUIThread(() -> {
                if (episodes.isEmpty() && failed[0] && !isJoined(item.dialogId)) {
                    status.setText("עדיין לא הצטרפתם לערוץ הזה — הפרקים יופיעו אחרי הצטרפות לקהילה");
                } else {
                    buildDetail(context, item, episodes, finalSynopsis, finalYear, status);
                }
            });
        });
    }

    private void loadHistoryPage(SeriesItem item, int offsetId, List<TLRPC.Message> collected, boolean[] failed, Runnable done) {
        TLMethod_messages_getHistory req = new TLMethod_messages_getHistory();
        req.peer = getMessagesController().getInputPeer(item.dialogId);
        req.offset_id = offsetId;
        req.limit = 100;
        ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> {
            if (error != null || response == null) {
                failed[0] = true;
                done.run();
                return;
            }
            TLGen_messages_Messages res = (TLGen_messages_Messages) response;
            if (res.chats != null && !res.chats.isEmpty()) {
                getMessagesController().putChats(res.chats, false);
            }
            if (res.messages.isEmpty()) {
                done.run();
                return;
            }
            collected.addAll(res.messages);
            int lastId = res.messages.get(res.messages.size() - 1).id;
            if (res.messages.size() < 100 || collected.size() >= 3000) {
                done.run();
            } else {
                loadHistoryPage(item, lastId, collected, failed, done);
            }
        });
    }

    private String extractSynopsis(String caption) {
        String[] lines = caption.split("\n");
        StringBuilder sb = new StringBuilder();
        boolean inSynopsis = false;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.contains("תקציר")) {
                inSynopsis = true;
                int idx = trimmed.indexOf(':');
                if (idx >= 0 && idx + 1 < trimmed.length()) {
                    sb.append(trimmed.substring(idx + 1).trim()).append(' ');
                }
                continue;
            }
            if (inSynopsis && !trimmed.isEmpty()
                    && !trimmed.contains("איכות") && !trimmed.contains("תרגום")
                    && !trimmed.contains("הועלה") && !trimmed.contains("ז'אנר")) {
                sb.append(trimmed).append(' ');
                if (sb.length() > 400) {
                    break;
                }
            }
        }
        String result = sb.toString().trim();
        return result.isEmpty() ? null : result;
    }

    private void buildDetail(Context context, SeriesItem item, List<Episode> episodes,
                             String synopsis, String year, TextView status) {
        if (episodes.isEmpty()) {
            status.setText("לא נמצאו פרקים בערוץ הזה");
            return;
        }
        status.setVisibility(View.GONE);

        ScrollView scroll = new ScrollView(context);
        LinearLayout content = new LinearLayout(context);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), dp(4), dp(16), dp(90));
        scroll.addView(content);
        detailContainer.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        Map<Integer, List<Episode>> bySeason = new TreeMap<>();
        double totalDuration = 0;
        int durationCount = 0;
        for (Episode ep : episodes) {
            bySeason.computeIfAbsent(ep.season, k -> new ArrayList<>()).add(ep);
            if (ep.durationSec > 0) {
                totalDuration += ep.durationSec;
                durationCount++;
            }
        }

        StringBuilder info = new StringBuilder();
        if (year != null) {
            info.append("שנת יציאה: ").append(year).append("  •  ");
        }
        info.append(bySeason.size()).append(" עונות  •  ").append(episodes.size()).append(" פרקים");
        if (durationCount > 0) {
            info.append("  •  פרק ממוצע: ").append(formatDuration(totalDuration / durationCount));
        }
        TextView infoView = new TextView(context);
        infoView.setText(info.toString());
        infoView.setTextColor(0xFFCCCCDD);
        infoView.setTextSize(15);
        content.addView(infoView);

        if (synopsis != null) {
            TextView synopsisView = new TextView(context);
            synopsisView.setText(synopsis);
            synopsisView.setTextColor(0xFFAAAAbb);
            synopsisView.setTextSize(15);
            synopsisView.setPadding(0, dp(8), 0, dp(8));
            content.addView(synopsisView);
        }

        List<Integer> seasons = new ArrayList<>(bySeason.keySet());
        List<String> seasonLabels = new ArrayList<>();
        for (int season : seasons) {
            seasonLabels.add("עונה " + season + " (" + bySeason.get(season).size() + " פרקים)");
        }
        Spinner spinner = new Spinner(context);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(context,
                android.R.layout.simple_spinner_dropdown_item, seasonLabels);
        spinner.setAdapter(adapter);
        spinner.setBackgroundColor(CARD);
        LinearLayout.LayoutParams spinnerLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        spinnerLp.setMargins(0, dp(10), 0, dp(10));
        content.addView(spinner, spinnerLp);

        LinearLayout episodeList = new LinearLayout(context);
        episodeList.setOrientation(LinearLayout.VERTICAL);
        content.addView(episodeList);

        Runnable[] renderSeason = new Runnable[1];
        renderSeason[0] = () -> {
            int season = seasons.get(Math.max(0, spinner.getSelectedItemPosition()));
            episodeList.removeAllViews();
            for (Episode ep : bySeason.get(season)) {
                LinearLayout row = new LinearLayout(context);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                GradientDrawable rowBg = new GradientDrawable();
                rowBg.setColor(CARD);
                rowBg.setCornerRadius(dp(10));
                row.setBackground(rowBg);
                row.setPadding(dp(14), dp(12), dp(14), dp(12));
                LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                rowLp.setMargins(0, dp(4), 0, dp(4));

                TextView play = new TextView(context);
                play.setText("▶");
                play.setTextColor(RED);
                play.setTextSize(20);
                row.addView(play);

                TextView label = new TextView(context);
                label.setText("  פרק " + ep.episode
                        + (ep.durationSec > 0 ? "   •   " + formatDuration(ep.durationSec) : ""));
                label.setTextColor(Color.WHITE);
                label.setTextSize(16);
                row.addView(label, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

                row.setOnClickListener(v -> playEpisode(item, ep));
                episodeList.addView(row, rowLp);
            }
        };
        spinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) {
                renderSeason[0].run();
            }

            @Override
            public void onNothingSelected(android.widget.AdapterView<?> parent) {
            }
        });
        renderSeason[0].run();
    }

    private String formatDuration(double seconds) {
        int total = (int) Math.round(seconds);
        int hours = total / 3600;
        int minutes = (total % 3600) / 60;
        int secs = total % 60;
        if (hours > 0) {
            return hours + ":" + String.format("%02d:%02d", minutes, secs);
        }
        return minutes + ":" + String.format("%02d", secs);
    }

    private void playEpisode(SeriesItem item, Episode ep) {
        try {
            NadavWatch.markWatched(currentAccount, item.dialogId, ep.season, ep.episode);
            MessageObject messageObject = new MessageObject(currentAccount, ep.message, false, true);
            PhotoViewer.getInstance().openPhoto(messageObject, item.dialogId, 0, 0,
                    new PhotoViewer.EmptyPhotoViewerProvider(), true);
        } catch (Throwable e) {
            if (getParentActivity() != null) {
                Toast.makeText(getParentActivity(), "לא ניתן לנגן את הפרק", Toast.LENGTH_SHORT).show();
            }
        }
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        if (detailContainer != null && detailContainer.getVisibility() == View.VISIBLE) {
            if (invoked) {
                detailContainer.setVisibility(View.GONE);
                homeContainer.setVisibility(View.VISIBLE);
            }
            return false;
        }
        return super.onBackPressed(invoked);
    }
}
