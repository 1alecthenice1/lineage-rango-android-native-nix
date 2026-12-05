package lineage.rango.artfeed;

import android.app.WallpaperManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.PopupMenu;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * The feed: a header (Saved / Shuffle), one card per artwork (image, title, artist ·
 * date; a tap shows origin, medium, credit, save, set as wallpaper and a link; a
 * long-press saves), a status row at the end. Endless: the next batch loads a few
 * cards before the end. "Saved" swaps the list for the favourites. Everforest dark
 * colours, like the system palette of this build.
 */
final class FeedView extends FrameLayout implements FeedStore.Listener {
    interface Host { void openUrl(String url); }

    static final int BG = 0xFF2D353B, BG_CARD = 0xFF343F44, BG_IMAGE = 0xFF3D484D,
            FG = 0xFFD3C6AA, GREY = 0xFF859289, GREEN = 0xFFA7C080;
    private static final int MAX_COLUMN_DP = 620;

    private final FeedStore store = FeedStore.get();
    private final Host host;
    private final ListView list;
    private final Adapter adapter = new Adapter();
    private final Set<String> expanded = new HashSet<>();
    private final TextView status;
    private TextView savedButton, subtitle, searchButton;
    private LinearLayout searchRow;
    private EditText searchBox;
    private int columnWidth;
    private ZoomView zoom;

    // ---- Claude (build 26): "Tell me more" / "Read the text", answers from art-ask ----------
    /** a question in flight: the text so far, or the error */
    private static final class Job { final StringBuilder text = new StringBuilder(); String error; }
    private final Map<String, Job> jobs = new HashMap<>();          // "<key>|<mode>"
    private final Map<String, String> shownMode = new HashMap<>();  // art key → mode on the card
    private final Set<String> answerOpen = new HashSet<>();         // "<key>|<mode>" shown in full
    private static final int ANSWER_PREVIEW = 900;                  // chars before "Show all"
    private long lastAnswerRefresh;

    FeedView(Context context, Host host) {
        super(context);
        Answers.init(context);
        this.host = host;
        setBackgroundColor(BG);

        list = new ListView(context);
        // the follow-up fields live in the rows: ListView keeps focus from row children otherwise
        // (the keyboard never came up, 2026-12-04)
        list.setItemsCanFocus(true);
        list.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        list.setDivider(null);
        list.setSelector(new ColorDrawable(Color.TRANSPARENT));
        list.setClipToPadding(false);
        list.setVerticalScrollBarEnabled(false);
        list.addHeaderView(header(), null, false);
        status = text(15, GREY, Typeface.NORMAL);
        status.setGravity(Gravity.CENTER);
        status.setPadding(0, dp(24), 0, dp(32));
        status.setOnClickListener(v -> { if (store.error != null) store.loadMore(); });
        list.addFooterView(status, null, false);
        list.setAdapter(adapter);
        list.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(AbsListView v, int state) { }
            @Override
            public void onScroll(AbsListView v, int first, int visible, int total) {
                if (!store.showingSaved && !store.searching && !store.items.isEmpty() && store.error == null
                        && first + visible >= total - 4) {
                    store.loadMore();
                }
            }
        });
        addView(list, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        updateStatus();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        store.addListener(this);
        adapter.notifyDataSetChanged();
        updateStatus();
    }

    @Override
    protected void onDetachedFromWindow() {
        closeZoom();
        store.removeListener(this);
        super.onDetachedFromWindow();
    }

    @Override
    public void onFeedChanged() {
        adapter.notifyDataSetChanged();
        updateStatus();
    }

    private void updateHeader() {
        if (savedButton == null) return;
        savedButton.setText(store.showingSaved ? "Feed" : "Saved");
        savedButton.setVisibility(store.searching ? GONE : VISIBLE);
        if (searchButton != null) searchButton.setVisibility(store.searching ? GONE : VISIBLE);
        if (searchRow != null) searchRow.setVisibility(store.searching ? VISIBLE : GONE);
        subtitle.setText(store.searching ? "Search by meaning (NPU) and the museums' catalogues"
                : store.showingSaved
                ? store.saved.size() + " saved · long-press a card to remove it"
                : "Museum collections, ancient to contemporary");
    }

    void scrollToTop() { list.setSelection(0); }

    /** ⋯: daily art wallpaper (source + target) and "set one now". */
    private void showMenu(View anchor) {
        Context c = getContext();
        PopupMenu m = new PopupMenu(c, anchor);
        String mode = DailyWallpaper.mode(c), target = DailyWallpaper.target(c);
        String[] modeLabels = {"Daily wallpaper: off", "Daily wallpaper: from favourites", "Daily wallpaper: new works"};
        String[] targetLabels = {"…on the home screen", "…on the lock screen", "…on both"};
        for (int i = 0; i < 3; i++) {
            m.getMenu().add(1, i, i, modeLabels[i]).setCheckable(true)
                    .setChecked(DailyWallpaper.MODES[i].equals(mode));
        }
        m.getMenu().setGroupCheckable(1, true, true);
        for (int i = 0; i < 3; i++) {
            m.getMenu().add(2, 10 + i, 10 + i, targetLabels[i]).setCheckable(true)
                    .setChecked(DailyWallpaper.TARGETS[i].equals(target));
        }
        m.getMenu().setGroupCheckable(2, true, true);
        m.getMenu().add(3, 20, 20, "Set a new wallpaper now");
        m.getMenu().add(4, 30, 30, "For you: now and then a work like a favourite").setCheckable(true)
                .setChecked(FeedStore.forYouOn(c));
        m.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id < 3) DailyWallpaper.set(c, DailyWallpaper.MODES[id], DailyWallpaper.target(c));
            else if (id < 13) DailyWallpaper.set(c, DailyWallpaper.mode(c), DailyWallpaper.TARGETS[id - 10]);
            else if (id == 30) {
                boolean on = !FeedStore.forYouOn(c);
                FeedStore.setForYou(c, on);
                Toast.makeText(c, on ? "For you on: about one card in 24, marked ✦" : "For you off",
                        Toast.LENGTH_SHORT).show();
            }
            else DailyWallpaper.now(c, err -> Toast.makeText(c, err != null ? err : "Wallpaper set ✓",
                    Toast.LENGTH_SHORT).show());
            return true;
        });
        m.show();
    }

    /** Full-screen, zoomable view of a work; starts with the card's bitmap. */
    private void openZoom(Artwork a, Bitmap first) {
        closeZoom();
        zoom = new ZoomView(getContext(), a, first, this::closeZoom);
        addView(zoom, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        zoom.requestApplyInsets();
    }

    /** Closes the zoom view, else the search; false if neither was open (Back then closes the feed). */
    boolean closeZoom() {
        if (zoom == null && store.searching) {
            if (searchBox != null) searchBox.setText("");
            store.closeSearch();
            return true;
        }
        if (zoom == null) return false;
        zoom.dispose();
        removeView(zoom);
        zoom = null;
        return true;
    }

    @Override
    public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        android.graphics.Insets bars = insets.getInsets(
                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        list.setPadding(list.getPaddingLeft(), bars.top, list.getPaddingRight(), bars.bottom);
        return insets;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        int side = Math.max(dp(12), (w - dp(MAX_COLUMN_DP)) / 2);
        columnWidth = w - 2 * side;
        list.setPadding(side, list.getPaddingTop(), side, list.getPaddingBottom());
    }

    private void updateStatus() {
        updateHeader();
        if (store.searching) {
            status.setText(store.searchStatus == null
                    ? "Type what you're looking for: a subject, a mood, a colour, an artist…"
                    : store.searchStatus);
            return;
        }
        if (store.showingSaved) {
            status.setText(store.saved.isEmpty() ? "Nothing saved yet — long-press a card to keep it" : "");
            return;
        }
        if (store.loading) status.setText("Loading…");
        else if (store.error != null) status.setText(store.error + " — tap to retry");
        else status.setText(store.items.isEmpty() ? "" : "Loading more as you scroll");
    }

    private View header() {
        LinearLayout h = new LinearLayout(getContext());
        h.setOrientation(LinearLayout.HORIZONTAL);
        h.setGravity(Gravity.CENTER_VERTICAL);
        h.setPadding(dp(4), dp(20), dp(4), dp(16));
        LinearLayout titles = new LinearLayout(getContext());
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView title = text(30, FG, Typeface.BOLD);
        title.setText("Art");
        subtitle = text(13, GREY, Typeface.NORMAL);
        titles.addView(title);
        titles.addView(subtitle);
        h.addView(titles, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
        searchButton = text(15, GREEN, Typeface.BOLD);
        searchButton.setText("Search");
        searchButton.setPadding(dp(14), dp(8), dp(6), dp(8));
        searchButton.setOnClickListener(v -> {
            expanded.clear();
            store.openSearch();
            scrollToTop();
            searchBox.requestFocus();
            InputMethodManager im = getContext().getSystemService(InputMethodManager.class);
            if (im != null) im.showSoftInput(searchBox, InputMethodManager.SHOW_IMPLICIT);
        });
        h.addView(searchButton);
        savedButton = text(15, GREEN, Typeface.BOLD);
        savedButton.setPadding(dp(14), dp(8), dp(14), dp(8));
        savedButton.setOnClickListener(v -> {
            expanded.clear();
            store.showSaved(!store.showingSaved);
            scrollToTop();
        });
        h.addView(savedButton);
        TextView shuffle = text(15, BG, Typeface.BOLD);
        shuffle.setText("Shuffle");
        shuffle.setPadding(dp(16), dp(8), dp(16), dp(8));
        shuffle.setBackground(round(GREEN, dp(18)));
        shuffle.setOnClickListener(v -> { expanded.clear(); store.shuffle(); scrollToTop(); });
        h.addView(shuffle);
        TextView more = text(20, GREEN, Typeface.BOLD);
        more.setText("⋯");
        more.setPadding(dp(12), dp(4), dp(4), dp(8));
        more.setOnClickListener(this::showMenu);
        h.addView(more);

        // search row (shown while searching): box + close
        searchRow = new LinearLayout(getContext());
        searchRow.setOrientation(LinearLayout.HORIZONTAL);
        searchRow.setGravity(Gravity.CENTER_VERTICAL);
        searchRow.setPadding(dp(4), 0, dp(4), dp(12));
        searchBox = new EditText(getContext());
        searchBox.setSingleLine(true);
        searchBox.setHint("stormy sea, red boat, cranes in snow…");
        searchBox.setTextColor(FG);
        searchBox.setHintTextColor(GREY);
        searchBox.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        searchBox.setBackground(round(BG_CARD, dp(18)));
        searchBox.setPadding(dp(16), dp(10), dp(16), dp(10));
        searchBox.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        searchBox.setOnEditorActionListener((v, action, ev) -> {
            if (action != EditorInfo.IME_ACTION_SEARCH && ev == null) return false;
            store.search(searchBox.getText().toString());
            InputMethodManager im = getContext().getSystemService(InputMethodManager.class);
            if (im != null) im.hideSoftInputFromWindow(searchBox.getWindowToken(), 0);
            searchBox.clearFocus();
            return true;
        });
        searchRow.addView(searchBox, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
        TextView close = text(18, GREEN, Typeface.BOLD);
        close.setText("✕");
        close.setPadding(dp(14), dp(8), dp(10), dp(8));
        close.setOnClickListener(v -> {
            InputMethodManager im = getContext().getSystemService(InputMethodManager.class);
            if (im != null) im.hideSoftInputFromWindow(searchBox.getWindowToken(), 0);
            searchBox.setText("");
            store.closeSearch();
            scrollToTop();
        });
        searchRow.addView(close);

        LinearLayout whole = new LinearLayout(getContext());
        whole.setOrientation(LinearLayout.VERTICAL);
        whole.addView(h);
        whole.addView(searchRow);
        updateHeader();
        return whole;
    }

    /** Ask Claude about a card: answers come from the cache when there is one. "read" uses the
     *  full-size image (not on mobile data), "about" the card image. */
    private void askClaude(Artwork a, String mode, Bitmap card, boolean again) {
        askClaude(a, mode, card, again, null);
    }

    /** question != null: a follow-up in the card's thread for that mode (the saved answer + the
     *  follow-ups so far go along as context; art-ask keeps no state) */
    private void askClaude(Artwork a, String mode, Bitmap card, boolean again, String question) {
        String k = a.key + "|" + mode;
        shownMode.put(a.key, mode);
        if (again) Answers.remove(k);
        String thread = question != null ? Answers.get(k) : null;
        if (question != null && (thread == null || jobs.containsKey(k))) return;
        if (question == null && (jobs.containsKey(k) || Answers.get(k) != null)) { refreshAnswers(); return; }
        Job j = new Job();
        if (question != null) j.text.append(thread).append("\n\n**You:** ").append(question).append("\n\n");
        int base = j.text.length();
        jobs.put(k, j);
        refreshAnswers();
        boolean large = mode.equals("read") && !a.largeUrl.equals(a.imageUrl) && !ImageLoader.onMeteredNetwork();
        new Thread(() -> {
            Bitmap img = card;
            if (large) {
                try {
                    byte[] data = Sources.get(a.largeUrl);
                    android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
                    o.inJustDecodeBounds = true;
                    android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length, o);
                    int sample = ClaudeAsk.sampleFor(o.outWidth, o.outHeight);
                    o = new android.graphics.BitmapFactory.Options();
                    o.inSampleSize = sample;
                    Bitmap b = android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length, o);
                    if (b != null) img = b;
                } catch (Exception | OutOfMemoryError e) {
                    android.util.Log.w(ClaudeAsk.TAG, "large image: " + e);
                }
            }
            Bitmap send = img;
            post(() -> ClaudeAsk.ask(getContext(), question != null ? "ask" : mode, a, send, false,
                    question, thread, mode, new ClaudeAsk.Listener() {
                @Override public void delta(String t) {
                    j.text.append(t);
                    long now = android.os.SystemClock.uptimeMillis();
                    if (now - lastAnswerRefresh > 150) { lastAnswerRefresh = now; refreshAnswers(); }
                }
                @Override public void done() {
                    jobs.remove(k);
                    if (j.text.length() > base) Answers.put(k, j.text.toString());
                    refreshAnswers();
                }
                @Override public void error(String m) {
                    if (question != null) {        // the saved thread stays; the question stays typed
                        jobs.remove(k);
                        Toast.makeText(getContext(), "Claude: " + m, Toast.LENGTH_LONG).show();
                    } else {
                        j.error = m;
                    }
                    refreshAnswers();
                }
            }));
        }, "artfeed-claude-image").start();
    }

    /** the start of a long answer, cut at a paragraph (else a line, else a word) near the limit */
    private static String preview(String body) {
        int cut = body.lastIndexOf("\n\n", ANSWER_PREVIEW);
        if (cut < ANSWER_PREVIEW / 2) cut = body.lastIndexOf('\n', ANSWER_PREVIEW);
        if (cut < ANSWER_PREVIEW / 2) cut = body.lastIndexOf(' ', ANSWER_PREVIEW);
        if (cut < 0) cut = ANSWER_PREVIEW;
        return body.substring(0, cut).trim() + " …";
    }

    /** rebind the answer part of the visible cards (streaming updates) */
    private void refreshAnswers() {
        for (int i = 0; i < list.getChildCount(); i++) {
            View v = list.getChildAt(i);
            if (v instanceof Card) ((Card) v).bindAnswer();
        }
    }

    private final class Adapter extends BaseAdapter {
        @Override public int getCount() { return store.current().size(); }
        @Override public Artwork getItem(int i) { return store.current().get(i); }
        @Override public long getItemId(int i) { return i; }
        @Override public boolean hasStableIds() { return false; }

        @Override
        public View getView(int i, View convert, ViewGroup parent) {
            Card c = convert instanceof Card ? (Card) convert : new Card(getContext());
            c.bind(getItem(i));
            return c;
        }
    }

    /** One artwork. */
    private final class Card extends LinearLayout {
        private final ArtImage image;
        private final TextView title, byline, details, link, badge, save, wallStatus, similar;
        private final TextView tellMore, readText, answer, answerNote, followSend, showAll;
        private final LinearLayout askRow, followRow;
        private final EditText follow;
        private final LinearLayout wall;
        private Artwork art;

        Card(Context ctx) {
            super(ctx);
            setOrientation(VERTICAL);
            setPadding(0, 0, 0, dp(12));
            LinearLayout box = new LinearLayout(ctx);
            box.setOrientation(VERTICAL);
            box.setBackground(round(BG_CARD, dp(16)));
            box.setClipToOutline(true);
            image = new ArtImage(ctx);
            FrameLayout frame = new FrameLayout(ctx);
            frame.addView(image, new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT,
                    LayoutParams.WRAP_CONTENT));
            badge = text(13, BG, Typeface.BOLD);
            badge.setText("♥ Saved");
            badge.setPadding(dp(10), dp(4), dp(10), dp(4));
            badge.setBackground(round(GREEN, dp(12)));
            FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(
                    LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
            bp.setMargins(0, dp(10), dp(10), 0);
            frame.addView(badge, bp);
            box.addView(frame, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
            // tap the image: full screen with zoom (a tap on the text still expands the card)
            image.setOnClickListener(v -> {
                if (art == null) return;
                Drawable d = image.getDrawable();
                if (d instanceof BitmapDrawable) openZoom(art, ((BitmapDrawable) d).getBitmap());
            });
            LinearLayout texts = new LinearLayout(ctx);
            texts.setOrientation(VERTICAL);
            texts.setPadding(dp(16), dp(12), dp(16), dp(14));
            title = text(17, FG, Typeface.BOLD);
            title.setMaxLines(3);
            title.setEllipsize(TextUtils.TruncateAt.END);
            byline = text(14, GREY, Typeface.NORMAL);
            details = text(14, FG, Typeface.NORMAL);
            details.setPadding(0, dp(8), 0, 0);
            link = text(14, GREEN, Typeface.BOLD);
            link.setPadding(0, dp(10), 0, 0);
            link.setOnClickListener(v -> { if (art != null) host.openUrl(art.pageUrl); });
            save = text(14, GREEN, Typeface.BOLD);
            save.setPadding(0, dp(12), 0, 0);
            save.setOnClickListener(v -> { if (art != null) toggleSave(); });
            similar = text(14, GREEN, Typeface.BOLD);
            similar.setPadding(0, dp(12), 0, 0);
            similar.setText("More like this");
            similar.setOnClickListener(v -> {
                if (art == null) return;
                expanded.clear();
                store.similar(art);
                scrollToTop();
            });
            // Claude (build 26): the answer streams in below; long press copies it
            askRow = new LinearLayout(ctx);
            askRow.setOrientation(HORIZONTAL);
            askRow.setPadding(0, dp(12), 0, 0);
            tellMore = text(14, GREEN, Typeface.BOLD);
            tellMore.setText("✦ Tell me more");
            tellMore.setPadding(0, 0, dp(22), 0);
            readText = text(14, GREEN, Typeface.BOLD);
            readText.setText("文 Read the text");
            askRow.addView(tellMore);
            askRow.addView(readText);
            tellMore.setOnClickListener(v -> askFromCard("about"));
            readText.setOnClickListener(v -> askFromCard("read"));
            answer = text(14, FG, Typeface.NORMAL);
            answer.setPadding(0, dp(10), 0, 0);
            answer.setLineSpacing(0, 1.12f);
            answer.setOnLongClickListener(v -> {
                if (art == null) return false;
                android.content.ClipboardManager cm = getContext().getSystemService(android.content.ClipboardManager.class);
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Art feed", answer.getText().toString()));
                Toast.makeText(getContext(), "Copied", Toast.LENGTH_SHORT).show();
                return true;
            });
            showAll = text(14, GREEN, Typeface.BOLD);
            showAll.setPadding(0, dp(6), 0, 0);
            showAll.setOnClickListener(v -> {
                if (art == null) return;
                String k = art.key + "|" + shownMode.get(art.key);
                if (!answerOpen.remove(k)) answerOpen.add(k);
                bindAnswer();
            });
            answerNote = text(13, GREY, Typeface.NORMAL);
            answerNote.setPadding(0, dp(6), 0, 0);
            answerNote.setOnClickListener(v -> {      // "Ask again" / "Try again"
                if (art == null) return;
                String mode = shownMode.get(art.key);
                if (mode == null) return;
                Job j = jobs.get(art.key + "|" + mode);
                if (j != null && j.error == null) return;     // still answering
                jobs.remove(art.key + "|" + mode);
                askFromCard(mode, true);
            });
            // follow-up questions (build 26): shown once there is an answer and Claude is idle
            followRow = new LinearLayout(ctx);
            followRow.setOrientation(HORIZONTAL);
            followRow.setGravity(Gravity.CENTER_VERTICAL);
            followRow.setPadding(0, dp(8), 0, 0);
            follow = new EditText(ctx);
            follow.setHint("Ask a follow-up…");
            follow.setHintTextColor(GREY);
            follow.setTextColor(FG);
            follow.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            follow.setSingleLine(true);
            follow.setImeOptions(EditorInfo.IME_ACTION_SEND);
            follow.setBackground(round(BG_IMAGE, dp(18)));
            follow.setPadding(dp(14), dp(8), dp(14), dp(8));
            follow.setOnEditorActionListener((v, id, ev) -> { sendFollowUp(); return true; });
            follow.setOnTouchListener((v, ev) -> {   // focus + keyboard on tap, like the search box
                if (ev.getActionMasked() == android.view.MotionEvent.ACTION_UP) {
                    v.requestFocus();
                    InputMethodManager im = getContext().getSystemService(InputMethodManager.class);
                    if (im != null) im.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT);
                }
                return false;
            });
            followSend = text(14, GREEN, Typeface.BOLD);
            followSend.setText("Ask");
            followSend.setPadding(dp(14), dp(8), dp(4), dp(8));
            followSend.setOnClickListener(v -> sendFollowUp());
            followRow.addView(follow, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
            followRow.addView(followSend);
            wall = new LinearLayout(ctx);
            wall.setOrientation(HORIZONTAL);
            wall.setGravity(Gravity.CENTER_VERTICAL);
            wall.setPadding(0, dp(10), 0, 0);
            TextView wl = text(14, GREY, Typeface.NORMAL);
            wl.setText("Wallpaper:");
            wall.addView(wl);
            wall.addView(wallButton("Home", WallpaperManager.FLAG_SYSTEM));
            wall.addView(wallButton("Lock", WallpaperManager.FLAG_LOCK));
            wall.addView(wallButton("Both",
                    WallpaperManager.FLAG_SYSTEM | WallpaperManager.FLAG_LOCK));
            wallStatus = text(13, GREY, Typeface.NORMAL);
            texts.addView(title);
            texts.addView(byline);
            texts.addView(details);
            texts.addView(save);
            texts.addView(similar);
            texts.addView(askRow);
            texts.addView(answer);
            texts.addView(showAll);
            texts.addView(answerNote);
            texts.addView(followRow);
            texts.addView(wall);
            texts.addView(wallStatus);
            texts.addView(link);
            box.addView(texts);
            addView(box);
            box.setOnClickListener(v -> {
                if (art == null) return;
                if (!expanded.remove(art.key)) expanded.add(art.key);
                bindDetails();
            });
            box.setOnLongClickListener(v -> {
                if (art == null) return false;
                boolean now = toggleSave();
                Toast.makeText(getContext(), now ? "Saved" : "Removed from saved",
                        Toast.LENGTH_SHORT).show();
                return true;
            });
        }

        private void askFromCard(String mode) { askFromCard(mode, false); }

        private void askFromCard(String mode, boolean again) {
            if (art == null) return;
            Drawable d = image.getDrawable();
            if (!(d instanceof BitmapDrawable)) {
                Toast.makeText(getContext(), "The image is still loading", Toast.LENGTH_SHORT).show();
                return;
            }
            askClaude(art, mode, ((BitmapDrawable) d).getBitmap(), again);
        }

        private void sendFollowUp() {
            if (art == null) return;
            String q = follow.getText().toString().trim();
            String mode = shownMode.get(art.key);
            if (q.isEmpty() || mode == null) return;
            Drawable d = image.getDrawable();
            if (!(d instanceof BitmapDrawable)) return;
            follow.setText("");
            getContext().getSystemService(InputMethodManager.class).hideSoftInputFromWindow(follow.getWindowToken(), 0);
            askClaude(art, mode, ((BitmapDrawable) d).getBitmap(), false, q);
        }

        void bindAnswer() {
            if (art == null) return;
            boolean open = expanded.contains(art.key);
            String mode = shownMode.get(art.key);
            tellMore.setAlpha("about".equals(mode) ? 1f : 0.75f);
            readText.setAlpha("read".equals(mode) ? 1f : 0.75f);
            if (!open || mode == null) {
                answer.setVisibility(GONE);
                answerNote.setVisibility(GONE);
                followRow.setVisibility(GONE);
                showAll.setVisibility(GONE);
                return;
            }
            String k = art.key + "|" + mode;
            Job j = jobs.get(k);
            String cached = Answers.get(k);
            String body = j != null ? j.text.toString() : cached;
            answer.setVisibility(body != null && !body.isEmpty() ? VISIBLE : GONE);
            // a long finished answer starts collapsed (2026-12-04: a reading ran to several screens)
            boolean long_ = j == null && body != null && body.length() > ANSWER_PREVIEW + 200;
            boolean full = !long_ || answerOpen.contains(k);
            if (body != null) answer.setText(Md.render(full ? body : preview(body), GREEN));
            showAll.setVisibility(long_ ? VISIBLE : GONE);
            showAll.setText(full ? "Show less ▴" : "Show all ▾");
            answerNote.setVisibility(VISIBLE);
            if (j != null && j.error != null) answerNote.setText("Claude: " + j.error + " — tap to try again");
            else if (j != null) answerNote.setText(j.text.length() == 0
                    ? ("read".equals(mode) ? "Claude is reading the writing…" : "Asking Claude…") : "Claude is writing…");
            else answerNote.setText("Claude · long press to copy · tap here to start over");
            followRow.setVisibility(j == null && cached != null ? VISIBLE : GONE);
        }

        private boolean toggleSave() {
            boolean now = store.toggleSaved(art);   // notifies → rebinds the visible cards
            bindDetails();
            return now;
        }

        private TextView wallButton(String label, int which) {
            TextView b = text(14, GREEN, Typeface.BOLD);
            b.setText(label);
            b.setPadding(dp(14), dp(6), dp(4), dp(6));
            b.setOnClickListener(v -> {
                Artwork a = art;
                if (a == null) return;
                wallStatus.setText("Setting the wallpaper…");
                wallStatus.setVisibility(VISIBLE);
                store.setWallpaper(a, which, err -> {
                    if (art != a) return;   // card recycled meanwhile
                    wallStatus.setText(err != null ? err : "Wallpaper set ✓");
                });
            });
            return b;
        }

        void bind(Artwork a) {
            if (art != a) wallStatus.setVisibility(GONE);
            art = a;
            title.setText(a.title);
            String by = a.byline();
            byline.setText(by);
            byline.setVisibility(by.isEmpty() ? GONE : VISIBLE);
            bindDetails();
            ImageLoader.get().load(a.imageUrl, image, columnWidth > 0 ? columnWidth : dp(400));
        }

        private void bindDetails() {
            boolean open = expanded.contains(art.key);
            details.setText(Artwork.join("\n", art.origin, art.medium,
                    art.museum + " · " + art.rights));
            details.setVisibility(open ? VISIBLE : GONE);
            link.setText("Open on " + art.site());
            link.setVisibility(open && !art.pageUrl.isEmpty() ? VISIBLE : GONE);
            boolean isSaved = store.isSaved(art);
            String why = isSaved ? null : store.forYouReason(art);
            badge.setText(isSaved ? "♥ Saved" : why != null ? "✦ " + why : "");
            badge.setBackground(round(isSaved ? GREEN : BG_IMAGE, dp(12)));
            badge.setTextColor(isSaved ? BG : GREEN);
            badge.setVisibility(isSaved || why != null ? VISIBLE : GONE);
            save.setText(isSaved ? "♥ Saved — tap to remove" : "♡ Save");
            save.setVisibility(open ? VISIBLE : GONE);
            similar.setVisibility(open ? VISIBLE : GONE);
            wall.setVisibility(open ? VISIBLE : GONE);
            askRow.setVisibility(open ? VISIBLE : GONE);
            if (!open) wallStatus.setVisibility(GONE);
            bindAnswer();
        }
    }

    /** Full column width, height from the image's aspect ratio; a placeholder while loading. */
    private final class ArtImage extends ImageView {
        ArtImage(Context ctx) {
            super(ctx);
            setScaleType(ScaleType.FIT_CENTER);
            setBackgroundColor(BG_IMAGE);
        }

        @Override
        protected void onMeasure(int wSpec, int hSpec) {
            int w = MeasureSpec.getSize(wSpec);
            Drawable d = getDrawable();
            int h = dp(260);
            if (d != null && d.getIntrinsicWidth() > 0) {
                h = (int) ((long) w * d.getIntrinsicHeight() / d.getIntrinsicWidth());
                h = Math.min(h, (int) (w * 1.6f));   // very tall works: cap, fit inside
            }
            setMeasuredDimension(w, h);
        }
    }

    // ── helpers ──
    private TextView text(float sp, int color, int style) {
        TextView t = new TextView(getContext());
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(Typeface.create(Typeface.DEFAULT, style));
        return t;
    }

    private static GradientDrawable round(int color, float radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radius);
        return g;
    }

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }
}
