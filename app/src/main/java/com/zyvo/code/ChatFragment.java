package com.zyvo.code;

import com.termux.R;

import android.content.Context;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;
import androidx.core.view.GravityCompat;
import androidx.drawerlayout.widget.DrawerLayout;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayDeque;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import okhttp3.sse.EventSource;

/** The product: a chat where every tool call really executes on the phone. */
public final class ChatFragment extends Fragment implements EngineManager.Listener {

    private Prefs prefs;
    private EngineManager engine;
    private ApiClient api;

    private RecyclerView list;
    private ChatAdapter adapter;
    private final List<ChatItem> items = new ArrayList<>();
    private final Map<String, ChatItem> byKey = new HashMap<>();
    private final Map<String, String> messageRoles = new HashMap<>();

    private EditText input;
    private ImageButton send;
    private View emptyView;
    private ProgressBar loadingView;
    private View banner;
    private TextView bannerText;
    private Button bannerAction;
    private TextView titleView;
    private View topDot;
    private TextView modelChip;
    private TextView composerModel;
    private TextView agentChip;
    private ImageButton scrollBottom;
    private View taskDock;
    private View taskDockDot;
    private TextView taskDockText;
    private android.animation.ObjectAnimator dockPulse;

    /** Drawer rows fade/rise in with a stagger when the sidebar opens. */
    private void staggerDrawerItems() {
        if (!isAdded() || !animationsOn()) return;
        RecyclerView list2 = getActivity().findViewById(R.id.session_list);
        if (list2 == null) return;
        list2.post(() -> {
            for (int i = 0; i < list2.getChildCount(); i++) {
                View row = list2.getChildAt(i);
                row.setAlpha(0f);
                row.setTranslationY(10f);
                row.animate().alpha(1f).translationY(0f).setDuration(180)
                        .setStartDelay(i * 30L)
                        .setInterpolator(new android.view.animation.DecelerateInterpolator())
                        .start();
            }
        });
    }

    private EventSource sse;
    private EventSource sseStartedFrom;
    /** Session whose events the transcript accepts. Written on io, read on the
     *  SSE thread — volatile. null = brand-new chat: accept NOTHING, otherwise
     *  the previous turn's parts leak into the empty screen (P0-1). */
    private volatile String sessionId;
    private boolean busy;
    /** Stop was pressed; the strip reads "Stopping…" until session.idle. */
    private boolean stopping;
    /** Part id of the assistant text being streamed in the current turn. */
    private String turnAssistantKey;
    /** A tool finished but no output followed yet — transient idle guard. */
    private boolean lastWasTool;
    /** Newest assistant message has time.completed (real end-of-turn signal). */
    private boolean lastAssistantDone = true;
    /** Last prompt the user sent — the Retry button on notice cards re-sends it. */
    private String lastUserText;

    // only auto-scroll while the user is pinned to the bottom of the transcript
    private boolean pinnedToBottom = true;
    private long workingStartMs;
    private View workingBar;
    private View workingSpinner;
    private TextView workingBarText;
    private View queuedBar;
    private TextView queuedText;
    private String queuedMessage;
    /** Context size of the newest assistant message (input + cache read + output). */
    private long ctxTokens;
    private final Runnable workingTick = new Runnable() {
        @Override
        public void run() {
            if (workingBarText != null && workingStartMs > 0 && !stopping) {
                workingBarText.setText(workingLabel() + " "
                        + liveDuration(System.currentTimeMillis() - workingStartMs)
                        + ctxSuffix());
            }
            // keep ticking for the whole turn even when a tool event flips
            // busy off between steps — the strip must never blink away
            if (workingStartMs > 0) ui.postDelayed(this, 1000);
        }
    };

    /** " · 12.4k ctx" once the engine reported token usage for this session. */
    private String ctxSuffix() {
        return ctxTokens > 0 ? " · " + fmtTokens(ctxTokens) + " ctx" : "";
    }

    private static String fmtTokens(long n) {
        if (n >= 1_000_000) return String.format(Locale.US, "%.1fM", n / 1_000_000.0);
        if (n >= 1_000) return String.format(Locale.US, "%.1fk", n / 1000.0);
        return String.valueOf(n);
    }

    /** Assistant message duration from the engine's own timestamps (replay). */
    private static long msgDuration(JsonObject info) {
        if (info == null || !info.has("time") || !info.get("time").isJsonObject()) return 0;
        JsonObject t = info.getAsJsonObject("time");
        long created = num(t, "created");
        long completed = num(t, "completed");
        return (created > 0 && completed > created) ? completed - created : 0;
    }

    private static long tokensOf(JsonObject info) {        if (info == null || !info.has("tokens") || !info.get("tokens").isJsonObject()) return 0;
        JsonObject t = info.getAsJsonObject("tokens");
        long cacheRead = 0;
        if (t.has("cache") && t.get("cache").isJsonObject()) {
            cacheRead = num(t.getAsJsonObject("cache"), "read");
        }
        return num(t, "input") + num(t, "output") + cacheRead;
    }

    /** 7.6s while running, 1m 23s when it gets long. */
    private static String liveDuration(long ms) {
        if (ms < 60_000) return String.format(Locale.US, "%.1fs", Math.max(0.1, ms / 1000.0));
        long m = ms / 60_000;
        long s = (ms % 60_000) / 1000;
        return m + "m " + s + "s";
    }

    /** 8s / 1m 23s — rounded, for the finished line. */
    private static String shortDuration(long ms) {
        long s = Math.max(1, Math.round(ms / 1000.0));
        if (s < 60) return s + "s";
        long m = s / 60;
        long r = s % 60;
        return r == 0 ? m + "m" : m + "m " + r + "s";
    }

    /** Reveals streamed assistant text a few characters at a time (no jumps). */
    private boolean revealScheduled;
    private boolean scrollQueued;
    /** Rows that still have hidden text. Only these are visited per frame; the
     *  old tick walked the whole transcript 60x/s even when nothing streamed. */
    private final java.util.LinkedHashSet<ChatItem> revealPending = new java.util.LinkedHashSet<>();
    private final Runnable revealTick = new Runnable() {
        @Override
        public void run() {
            revealScheduled = false;
            boolean active = false;
            ChatItem finished = null;
            java.util.Iterator<ChatItem> pending = revealPending.iterator();
            while (pending.hasNext()) {
                ChatItem it = pending.next();
                if (it.kind != ChatItem.ASSISTANT || it.fullText == null
                        || it.shown >= it.fullText.length()) {
                    pending.remove();
                    continue;
                }
                int i = items.indexOf(it);
                if (i < 0) { // split into segments while revealing
                    pending.remove();
                    continue;
                }
                int backlog = it.fullText.length() - it.shown;
                // steady CLI-like flow while the backlog is small: every burst
                // unfolds over ~half a second instead of popping in at once.
                // ADAPTIVE catch-up: when the model bursts faster than the
                // reveal drains (fast lane, pasted block, or a slow translated
                // device like MuMu) the pacing accelerates 4-15x so the text
                // never sits seconds behind what the engine already sent.
                int div = 30;
                int cap = 120;
                if (backlog > 2000) {
                    div = 12;
                    cap = 480;
                }
                if (backlog > 6000) {
                    div = 4;
                    cap = 2000;
                }
                int step = Math.max(2, (int) Math.ceil(backlog / (double) div));
                if (step > cap) step = cap;
                int next = Math.min(it.fullText.length(), it.shown + step);
                if (backlog > 32) {
                    // big burst - snap to the next space so words never split
                    while (next < it.fullText.length()
                            && !Character.isWhitespace(it.fullText.charAt(next))) {
                        next++;
                    }
                }
                it.shown = next;
                it.text = it.fullText.substring(0, next);
                if (it.shown >= it.fullText.length()) {
                    pending.remove();
                    // finished: one full bind for markdown, copy button, duration
                    adapter.notifyItemChanged(i);
                    // part already completed: markdown + code-card split land in
                    // the SAME frame - one end transition, not a re-render later
                    if (!it.streaming && it.key.equals(turnAssistantKey)) {
                        finished = it;
                    }
                } else {
                    // payload bind: only the TextView moves, no re-measure of the row
                    adapter.notifyItemChanged(i, ChatAdapter.PAYLOAD_STREAM);
                }
                active = true;
            }
            if (finished != null) splitAssistantCode(finished);
            if (active) {
                scrollIfPinnedThrottled();
                startReveal();
            }
        }
    };

    /** Scroll at most every 60 ms while text streams; 60 calls/s made it bounce. */
    private void scrollIfPinnedThrottled() {
        if (!pinnedToBottom || scrollQueued) return;
        scrollQueued = true;
        ui.postDelayed(() -> {
            scrollQueued = false;
            scrollIfPinned();
        }, 60);
    }
    private boolean autoScrolling;
    private final Runnable autoScrollDone = new Runnable() {
        @Override
        public void run() {
            autoScrolling = false;
            updatePinned();
        }
    };
    // the engine streams the user's own prompt back - skip those echoes
    private final ArrayDeque<String> sentTexts = new ArrayDeque<>();

    // partID -> "text" | "reasoning" | "tool" …, so token deltas know their row
    private final java.util.HashMap<String, String> partTypes = new java.util.HashMap<>();
    // deltas that arrived before the part announced its type
    private final java.util.HashMap<String, StringBuilder> pendingDeltas = new java.util.HashMap<>();
    // Run group: every tool row (and the thinking that led to it) of the current
    // working batch folds under ONE collapsible header with live counts.
    private ChatItem batchCard;
    private int batchExplore;
    private int batchRun;
    private int batchChanged;
    private int groupSeq;
    /** session.idle can fire between agent steps — settle only after silence. */
    private long idleAtMs;
    /** The gap between agent steps (the next LLM call starting) regularly runs
     *  past a second, so the settle window must cover a thinking pause. */
    private static final long IDLE_SETTLE_MS = 2500L;
    private final Runnable idleSettle = new Runnable() {
        @Override
        public void run() {
            if (!busy || stopping) return;
            if (hasRunningTool()) return;
            if (lastSignalMs > idleAtMs) return; // more work arrived after the idle
            finishTurn();
        }
    };
    // thought rows that got new tokens; flushed at most every 60 ms
    private final java.util.LinkedHashSet<ChatItem> dirtyThoughts = new java.util.LinkedHashSet<>();
    private boolean thoughtScheduled;
    private final Runnable thoughtFlush = new Runnable() {
        @Override
        public void run() {
            thoughtScheduled = false;
            if (dirtyThoughts.isEmpty()) return;
            for (ChatItem it : dirtyThoughts) {
                int idx = items.indexOf(it);
                if (idx >= 0) adapter.notifyItemChanged(idx, ChatAdapter.PAYLOAD_STREAM);
            }
            dirtyThoughts.clear();
            scrollIfPinned();
        }
    };

    private void scheduleThoughtFlush() {
        if (thoughtScheduled) return;
        thoughtScheduled = true;
        ui.postDelayed(thoughtFlush, 60);
    }

    private SessionAdapter sessionAdapter;


    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable busyWatchdog = () -> setBusy(false);

    // A turn that produces no event at all is almost always a provider quota
    // wall (the engine retries the lane silently). Say so instead of spinning.
    private long lastSignalMs;
    private boolean stallWarned;
    private String lastReportedError = "";
    private long lastReportedAt;
    /** The one live "free limit - retrying" card, updated in place per attempt. */
    private ChatItem retryNotice;
    private int retryAttempt;
    private final Runnable stallTick = new Runnable() {
        @Override
        public void run() {
            if (!busy) return;
            if (hasRunningTool()) {
                // a long command (pkg install, build) is legitimately silent
                lastSignalMs = System.currentTimeMillis();
                ui.postDelayed(this, 5000L);
                return;
            }
            long idle = System.currentTimeMillis() - lastSignalMs;
            if (idle > 150_000L) {
                failTurn("No response from the model for " + (idle / 1000) + "s.");
                return;
            }
            if (idle > 40_000L && !stallWarned) {
                stallWarned = true;
                showBanner("Waiting for the model — no reply yet (" + (idle / 1000)
                        + "s). The free lane may be rate-limited. Tap Stop to cancel.", false);
            }
            ui.postDelayed(this, 5000L);
        }
    };
    /** A reply arrived: the "waiting for the model" banner is no longer true. */
    private void clearStallBanner() {
        lastSignalMs = System.currentTimeMillis();
        if (!stallWarned) return;
        stallWarned = false;
        if (banner != null && banner.getVisibility() == View.VISIBLE) {
            banner.setVisibility(View.GONE);
        }
    }

    private final Runnable reconnect = () -> {        if (isAdded() && engine != null && engine.isReady()) connectStream();
    };

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_chat, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View v, @Nullable Bundle savedInstanceState) {
        prefs = new Prefs(requireContext());
        engine = EngineManager.get(requireContext());
        api = new ApiClient(engine.workspaceDir.getAbsolutePath(), prefs);

        // Item 4: Smooth Keyboard Slide
        androidx.core.view.ViewCompat.setWindowInsetsAnimationCallback(v, 
            new androidx.core.view.WindowInsetsAnimationCompat.Callback(androidx.core.view.WindowInsetsAnimationCompat.Callback.DISPATCH_MODE_STOP) {
            @NonNull
            @Override
            public androidx.core.view.WindowInsetsCompat onProgress(@NonNull androidx.core.view.WindowInsetsCompat insets, @NonNull java.util.List<androidx.core.view.WindowInsetsAnimationCompat> runningAnimations) {
                if (pinnedToBottom) scrollIfPinned();
                return insets;
            }
        });

        list = v.findViewById(R.id.list);
        input = v.findViewById(R.id.input);
        send = v.findViewById(R.id.btn_send);
        emptyView = v.findViewById(R.id.empty);
        loadingView = v.findViewById(R.id.loading);
        banner = v.findViewById(R.id.engine_banner);
        bannerText = v.findViewById(R.id.engine_text);
        bannerAction = v.findViewById(R.id.engine_action);
        // top bar is Grok-style: menu / tabs / new chat — no title, model chip or status dot
        titleView = null;
        topDot = null;
        modelChip = null;
        composerModel = v.findViewById(R.id.composer_model);
        attachRow = v.findViewById(R.id.attach_row);
        queuedBar = v.findViewById(R.id.queued_bar);
        queuedText = v.findViewById(R.id.queued_text);
        View queuedCancel = v.findViewById(R.id.queued_cancel);
        if (queuedCancel != null) queuedCancel.setOnClickListener(x -> clearQueue());

        View.OnClickListener pickModel = this::showModelPicker;
        if (modelChip != null) modelChip.setOnClickListener(pickModel);
        if (composerModel != null) composerModel.setOnClickListener(pickModel);
        refreshModelChips();
        loadVariants();

        View plus = v.findViewById(R.id.btn_plus);
        if (plus != null) plus.setOnClickListener(this::showPlusMenu);
        agentChip = v.findViewById(R.id.agent_chip);
        if (agentChip != null) agentChip.setOnClickListener(this::showAgentPicker);
        refreshAgentChip();

        scrollBottom = v.findViewById(R.id.btn_scroll_bottom);
        if (scrollBottom != null) {
            scrollBottom.setOnClickListener(view -> {
                pinnedToBottom = true;
                scrollToBottom();
            });
        }

        // Grok-style task dock: visible while the agent runs and the user has
        // scrolled away; tap jumps back to the live transcript.
        taskDock = v.findViewById(R.id.task_dock);
        taskDockDot = taskDock == null ? null : taskDock.findViewById(R.id.task_dock_dot);
        taskDockText = taskDock == null ? null : taskDock.findViewById(R.id.task_dock_text);
        if (taskDock != null) {
            taskDock.setOnClickListener(view -> {
                pinnedToBottom = true;
                scrollToBottom();
            });
        }


        adapter = new ChatAdapter(requireContext(), items);
        adapter.setNoticeAction(this::retryLast);
        adapter.setMessageActions(this::regenerateReply);
        list.setLayoutManager(new LinearLayoutManager(requireContext()));
        // the window size never changes with content; recycled rows stay cached
        // so scrolling back does not re-bind from scratch
        list.setHasFixedSize(true);
        list.setItemViewCacheSize(20);
        // the default change cross-fade draws the old and the new row on top of
        // each other mid-stream - reads as doubled text; swap instantly instead
        if (list.getItemAnimator() instanceof androidx.recyclerview.widget.DefaultItemAnimator) {
            ((androidx.recyclerview.widget.DefaultItemAnimator) list.getItemAnimator())
                    .setSupportsChangeAnimations(false);
        }
        list.setAdapter(adapter);
        list.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(@NonNull RecyclerView rv, int dx, int dy) {
                updatePinned();
            }

            @Override
            public void onScrollStateChanged(@NonNull RecyclerView rv, int newState) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    autoScrolling = false;
                    ui.removeCallbacks(autoScrollDone);
                }
            }
        });

        RecyclerView sessionList = getActivity() == null
                ? null : getActivity().findViewById(R.id.session_list);
        if (sessionList != null) {
            // drawer search: the magnifier toggles a filter box above the list
            View searchBtn = getActivity().findViewById(R.id.btn_session_search);
            android.widget.EditText filterBox =
                    getActivity().findViewById(R.id.session_filter);
            if (searchBtn != null && filterBox != null) {
                searchBtn.setOnClickListener(sv -> {
                    boolean show = filterBox.getVisibility() != View.VISIBLE;
                    filterBox.setVisibility(show ? View.VISIBLE : View.GONE);
                    if (show) filterBox.requestFocus();
                    else {
                        filterBox.setText("");
                        sessionAdapter.setFilter("");
                    }
                });
                filterBox.addTextChangedListener(new android.text.TextWatcher() {
                    @Override
                    public void beforeTextChanged(CharSequence s, int a, int b, int c) {
                    }

                    @Override
                    public void onTextChanged(CharSequence s, int a, int b, int c) {
                    }

                    @Override
                    public void afterTextChanged(android.text.Editable s) {
                        sessionAdapter.setFilter(s.toString());
                    }
                });
            }
            sessionAdapter = new SessionAdapter(requireContext(), new SessionAdapter.Listener() {
                @Override
                public void onSessionClick(SessionAdapter.Session session) {
                    openSession(session.id, session.title);
                    closeDrawer();
                }

                @Override
                public void onSessionLongClick(SessionAdapter.Session session) {
                    sessionActions(session);
                }
            });
            sessionList.setLayoutManager(new LinearLayoutManager(requireContext()));
            sessionList.setHasFixedSize(true);
            sessionList.setItemViewCacheSize(16);
            sessionList.setAdapter(sessionAdapter);
        }


        View.OnClickListener chipClick = view -> {
            String text = ((TextView) view).getText().toString();
            input.setText(text);
            input.setSelection(text.length());
            sendMessage();
        };
        v.findViewById(R.id.chip1).setOnClickListener(chipClick);
        v.findViewById(R.id.chip2).setOnClickListener(chipClick);
        v.findViewById(R.id.chip3).setOnClickListener(chipClick);

        send.setOnClickListener(view -> {
            view.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP);
            if (busy) {
                String typed = input.getText().toString().trim();
                if (!TextUtils.isEmpty(typed)) {
                    queueMessage(typed);
                } else {
                    stopTurn();
                }
            } else {
                sendMessage();
            }
        });

        input.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(android.text.Editable s) {
                if (busy) updateSendIcon();
            }
        });

        input.setOnEditorActionListener((tv, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendMessage();
                return true;
            }
            return false;
        });

        // the header new-chat button only exists in the classic top bar layout
        View newBtn = v.findViewById(R.id.btn_new);
        if (newBtn != null) newBtn.setOnClickListener(view -> newSession());
        v.findViewById(R.id.btn_sessions).setOnClickListener(view -> openSessionsDrawer());

        // Item 2: Spring Touch Physics (Bouncy response)
        if (send != null) send.setOnTouchListener((view, ev) -> {
            if (ev.getAction() == android.view.MotionEvent.ACTION_DOWN) {
                view.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP);
                view.animate().cancel();
                view.animate().scaleX(0.88f).scaleY(0.88f).setDuration(80)
                        .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
            } else if (ev.getAction() == android.view.MotionEvent.ACTION_UP || ev.getAction() == android.view.MotionEvent.ACTION_CANCEL) {
                // spring back with a small overshoot: 0.88 -> 1.06 -> 1.0
                view.animate().cancel();
                view.animate().scaleX(1.06f).scaleY(1.06f).setDuration(110)
                        .setInterpolator(new android.view.animation.DecelerateInterpolator())
                        .withEndAction(() -> view.animate().scaleX(1.0f).scaleY(1.0f)
                                .setDuration(140)
                                .setInterpolator(new android.view.animation.OvershootInterpolator(1.2f))
                                .start())
                        .start();
            }
            return false;
        });
        bannerAction.setOnClickListener(view -> {
            showBanner("Starting engine…", false);
            engine.restart();
        });

        String last = prefs.lastSessionId();
        if (!TextUtils.isEmpty(last)) sessionId = last;

        engine.addListener(this);
        updateEmpty();
    }

    @Override
    public void onDestroyView() {
        if (dockPulse != null) { dockPulse.cancel(); dockPulse = null; }
        engine.removeListener(this);
        closeStream();
        ui.removeCallbacksAndMessages(null);
        super.onDestroyView();
    }

    @Override
    public void onResume() {
        super.onResume();
        refreshModelChips();
    }

    /** Dropdown model changer anchored to the chip (scrollable, check on current). */
    private void showModelPicker(View anchor) {
        final Context ctx = requireContext();
        final PopupWindow[] holder = new PopupWindow[1];

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_popup_card);
        card.setPadding(dp(6), dp(6), dp(6), dp(6));

        ScrollView scroll = new ScrollView(ctx);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout rows = new LinearLayout(ctx);
        rows.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(rows);
        card.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT));

        TypedValue tv = new TypedValue();
        ctx.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true);
        int rowBg = tv.resourceId;

        final String current = prefs.modelId();
        for (final String[] m : Models.FREE) {
            boolean selected = m[0].equals(current);

            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(10), 0, dp(8), 0);
            row.setBackgroundResource(rowBg);

            ImageView icon = new ImageView(ctx);
            icon.setImageResource(R.drawable.ic_spark);
            icon.setImageTintList(ColorStateList.valueOf(ContextCompat.getColor(ctx,
                    selected ? R.color.text_primary : R.color.text_disabled)));
            row.addView(icon, new LinearLayout.LayoutParams(dp(16), dp(16)));

            TextView label = new TextView(ctx);
            label.setText(m[1]);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            label.setSingleLine(true);
            label.setEllipsize(TextUtils.TruncateAt.END);
            label.setTextColor(ContextCompat.getColor(ctx, R.color.text_primary));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            lp.setMarginStart(dp(12));
            row.addView(label, lp);

            if (selected) {
                ImageView check = new ImageView(ctx);
                check.setImageResource(R.drawable.ic_check);
                check.setImageTintList(ColorStateList.valueOf(
                        ContextCompat.getColor(ctx, R.color.text_primary)));
                row.addView(check, new LinearLayout.LayoutParams(dp(16), dp(16)));
            }

            row.setOnClickListener(v -> {
                prefs.setModel(Prefs.LANE_PROVIDER, m[0]);
                refreshModelChips();
                engine.restart();
                if (holder[0] != null) holder[0].dismiss();
                anchor.post(() -> showVariantPicker(anchor, m[0]));
            });
            rows.addView(row, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(44)));
        }

        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        int width = Math.min(dp(250), screenW - dp(32));
        int listH = Math.min(Models.FREE.length * dp(44) + dp(12), (int) (screenH * 0.6f));

        PopupWindow popup = new PopupWindow(card, width, listH, true);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setOutsideTouchable(true);
        popup.setElevation(dp(12));
        holder[0] = popup;

        int[] loc = new int[2];
        anchor.getLocationOnScreen(loc);
        int x = loc[0];
        if (x + width > screenW - dp(8)) x = screenW - width - dp(8);
        if (x < dp(8)) x = dp(8);
        int y = loc[1] - listH - dp(8);
        if (y < dp(8)) y = loc[1] + anchor.getHeight() + dp(8);
        popup.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y);
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // ------------------------------------------------------- effort variants

    /** Per-model reasoning efforts from GET /config/providers (CLI variants). */
    private final Map<String, String[]> variantCache = new HashMap<>();
    private boolean variantsLoaded;

    private void loadVariants() {
        if (variantsLoaded) return;
        io.execute(() -> {
            try {
                JsonObject all = api.providers();
                JsonArray list = all.has("providers") && all.get("providers").isJsonArray()
                        ? all.getAsJsonArray("providers") : new JsonArray();
                Map<String, String[]> found = new HashMap<>();
                for (JsonElement pe : list) {
                    if (!pe.isJsonObject()) continue;
                    JsonObject p = pe.getAsJsonObject();
                    if (!"opencode".equals(str(p, "id"))) continue;
                    JsonObject models = p.has("models") && p.get("models").isJsonObject()
                            ? p.getAsJsonObject("models") : new JsonObject();
                    for (String mid : models.keySet()) {
                        JsonElement me = models.get(mid);
                        if (me == null || !me.isJsonObject()) continue;
                        JsonObject mo = me.getAsJsonObject();
                        if (!mo.has("variants") || !mo.get("variants").isJsonObject()) continue;
                        JsonObject vars = mo.getAsJsonObject("variants");
                        String[] names = vars.keySet().toArray(new String[0]);
                        if (names.length > 0) found.put(mid, names);
                    }
                }
                ui.post(() -> {
                    variantCache.clear();
                    variantCache.putAll(found);
                    variantsLoaded = true;
                });
            } catch (Exception ignored) {
                // keep the generic low/medium/high fallback
            }
        });
    }

    /** CLI dialog-variant: Default (provider decides) + each effort. */
    private void showVariantPicker(View anchor, String modelId) {
        final Context ctx = requireContext();
        final PopupWindow[] holder = new PopupWindow[1];

        String[] efforts = variantCache.get(modelId);
        if (efforts == null || efforts.length == 0) {
            if (variantsLoaded) return; // model exposes no variants
            efforts = new String[]{"low", "medium", "high"};
        }

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_popup_card);
        card.setPadding(dp(6), dp(6), dp(6), dp(6));

        TypedValue tv = new TypedValue();
        ctx.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true);
        int rowBg = tv.resourceId;

        final String current = prefs.variantOf(modelId);
        String[] labels = new String[efforts.length + 1];
        labels[0] = getString(R.string.effort_default);
        for (int i = 0; i < efforts.length; i++) {
            String e = efforts[i];
            labels[i + 1] = Character.toUpperCase(e.charAt(0)) + e.substring(1);
        }

        for (int i = 0; i < labels.length; i++) {
            final String value = i == 0 ? "" : efforts[i - 1];
            boolean selected = value.equals(current);

            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(10), 0, dp(8), 0);
            row.setBackgroundResource(rowBg);

            TextView label = new TextView(ctx);
            label.setText(labels[i]);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            label.setTextColor(ContextCompat.getColor(ctx, R.color.text_primary));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            row.addView(label, lp);

            if (selected) {
                ImageView check = new ImageView(ctx);
                check.setImageResource(R.drawable.ic_check);
                check.setImageTintList(ColorStateList.valueOf(
                        ContextCompat.getColor(ctx, R.color.text_primary)));
                row.addView(check, new LinearLayout.LayoutParams(dp(16), dp(16)));
            }

            row.setOnClickListener(v -> {
                prefs.setVariant(modelId, value);
                refreshModelChips();
                if (holder[0] != null) holder[0].dismiss();
            });
            card.addView(row, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(44)));
        }

        int width = dp(200);
        int height = dp(44) * labels.length + dp(12);
        PopupWindow popup = new PopupWindow(card, width, height, true);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setOutsideTouchable(true);
        popup.setElevation(dp(12));
        holder[0] = popup;

        int screenW = getResources().getDisplayMetrics().widthPixels;
        int[] loc = new int[2];
        anchor.getLocationOnScreen(loc);
        int x = loc[0];
        if (x + width > screenW - dp(8)) x = screenW - width - dp(8);
        if (x < dp(8)) x = dp(8);
        int y = loc[1] - height - dp(8);
        if (y < dp(8)) y = loc[1] + anchor.getHeight() + dp(8);
        popup.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y);
    }

    /** Composer "+" menu: new chat, terminal, settings. */
    private void showPlusMenu(View anchor) {
        // the + is the attach tray: pick any file(s) from the device and they
        // ride along with the next prompt as engine file parts
        Intent pick = new Intent(Intent.ACTION_GET_CONTENT);
        pick.addCategory(Intent.CATEGORY_OPENABLE);
        pick.setType("*/*");
        pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(
                Intent.createChooser(pick, getString(R.string.attach_files)), REQ_ATTACH);
    }

    /** One pending attachment: file name + mime + data URL ready for the engine. */
    private static final class Attach {
        final String name;
        final String mime;
        final String dataUrl;

        Attach(String name, String mime, String dataUrl) {
            this.name = name;
            this.mime = mime;
            this.dataUrl = dataUrl;
        }
    }

    private static final int REQ_ATTACH = 4201;
    private final java.util.List<Attach> attachments = new ArrayList<>();
    private LinearLayout attachRow;

    @Override
    public void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_ATTACH || resultCode != android.app.Activity.RESULT_OK
                || data == null || !isAdded()) return;
        List<Uri> uris = new ArrayList<>();
        if (data.getData() != null) uris.add(data.getData());
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri u = clip.getItemAt(i).getUri();
                if (u != null) uris.add(u);
            }
        }
        for (Uri u : uris) readAttachment(u);
    }

    /** Reads one picked file (size-guarded) into a data URL on the io thread. */
    private void readAttachment(Uri u) {
        final Context c = requireContext();
        io.execute(() -> {
            try {
                InputStream in = c.getContentResolver().openInputStream(u);
                if (in == null) return;
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] b = new byte[8192];
                long total = 0;
                int n;
                while ((n = in.read(b)) > 0) {
                    total += n;
                    if (total > 6L * 1024 * 1024) {
                        in.close();
                        ui.post(() -> UiUtil.toast(c, getString(R.string.attach_too_big)));
                        return;
                    }
                    buf.write(b, 0, n);
                }
                in.close();
                String rawMime = c.getContentResolver().getType(u);
                if (rawMime == null || rawMime.isEmpty()) rawMime = "application/octet-stream";
                final String mime = rawMime;
                String dataUrl = "data:" + mime + ";base64,"
                        + android.util.Base64.encodeToString(buf.toByteArray(),
                        android.util.Base64.NO_WRAP);
                ui.post(() -> {
                    attachments.add(new Attach(attachName(c, u), mime, dataUrl));
                    refreshAttachRow();
                });
            } catch (Exception e) {
                ui.post(() -> UiUtil.toast(c, "Attach failed: " + e.getMessage()));
            }
        });
    }

    private static String attachName(Context c, Uri u) {
        try (android.database.Cursor cur = c.getContentResolver().query(u, null, null, null, null)) {
            if (cur != null && cur.moveToFirst()) {
                int i = cur.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (i >= 0) {
                    String n = cur.getString(i);
                    if (!TextUtils.isEmpty(n)) return n;
                }
            }
        } catch (Throwable ignored) {
        }
        String last = u.getLastPathSegment();
        return last == null ? "file" : last;
    }

    private void refreshAttachRow() {
        if (attachRow == null) return;
        attachRow.removeAllViews();
        attachRow.setVisibility(attachments.isEmpty() ? View.GONE : View.VISIBLE);
        for (int i = 0; i < attachments.size(); i++) {
            final Attach a = attachments.get(i);
            LinearLayout chip = new LinearLayout(requireContext());
            chip.setOrientation(LinearLayout.HORIZONTAL);
            chip.setGravity(android.view.Gravity.CENTER_VERTICAL);
            chip.setBackgroundResource(R.drawable.bg_popup_card);
            chip.setPadding(dp(8), dp(4), dp(8), dp(4));

            TextView label = new TextView(requireContext());
            String n = a.name == null ? "file" : a.name;
            label.setText(n.length() > 24 ? n.substring(0, 23) + "…" : n);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            label.setTextColor(ContextCompat.getColor(requireContext(), R.color.text_primary));
            chip.addView(label);

            ImageView x = new ImageView(requireContext());
            x.setImageResource(R.drawable.ic_lc_circle_x);
            x.setImageTintList(ColorStateList.valueOf(
                    ContextCompat.getColor(requireContext(), R.color.text_disabled)));
            x.setContentDescription(getString(R.string.attach_remove));
            LinearLayout.LayoutParams xlp = new LinearLayout.LayoutParams(dp(14), dp(14));
            xlp.setMarginStart(dp(6));
            x.setLayoutParams(xlp);
            x.setOnClickListener(v -> {
                int idx = attachments.indexOf(a);
                if (idx >= 0) attachments.remove(idx);
                refreshAttachRow();
            });
            chip.addView(x);

            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            clp.setMarginEnd(dp(6));
            attachRow.addView(chip, clp);
        }
    }

    private void clearAttachments() {
        attachments.clear();
        refreshAttachRow();
    }

    private void refreshAgentChip() {
        if (agentChip == null) return;
        boolean plan = "plan".equals(prefs.agentMode());
        agentChip.setText(getString(plan ? R.string.agent_plan : R.string.agent_build));
    }

    /** Build = full tools; Plan = read-only planning agent (zyvo agent modes). */
    private void showAgentPicker(View anchor) {
        final Context ctx = requireContext();
        final PopupWindow[] holder = new PopupWindow[1];

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_popup_card);
        card.setPadding(dp(6), dp(6), dp(6), dp(6));

        TypedValue tv = new TypedValue();
        ctx.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true);
        int rowBg = tv.resourceId;

        String[] modes = {"build", "plan"};
        String[] labels = {getString(R.string.agent_build), getString(R.string.agent_plan)};
        String[] hints = {getString(R.string.agent_build_hint), getString(R.string.agent_plan_hint)};

        for (int i = 0; i < modes.length; i++) {
            final String mode = modes[i];
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(12), dp(9), dp(12), dp(9));
            row.setBackgroundResource(rowBg);

            TextView label = new TextView(ctx);
            label.setText(labels[i]);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            label.setTextColor(ContextCompat.getColor(ctx,
                    mode.equals(prefs.agentMode()) ? R.color.text_primary : R.color.text_secondary));
            label.setTypeface(null, android.graphics.Typeface.BOLD);
            row.addView(label);

            TextView hint = new TextView(ctx);
            hint.setText(hints[i]);
            hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
            hint.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary));
            row.addView(hint);

            row.setOnClickListener(v -> {
                prefs.setAgentMode(mode);
                refreshAgentChip();
                if (holder[0] != null) holder[0].dismiss();
            });
            card.addView(row, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(52)));
        }

        int width = dp(240);
        int height = dp(52) * modes.length + dp(12);
        PopupWindow popup = new PopupWindow(card, width, height, true);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setOutsideTouchable(true);
        popup.setElevation(dp(12));
        holder[0] = popup;

        int screenW = getResources().getDisplayMetrics().widthPixels;
        int[] loc = new int[2];
        anchor.getLocationOnScreen(loc);
        int x = loc[0];
        if (x + width > screenW - dp(8)) x = screenW - width - dp(8);
        if (x < dp(8)) x = dp(8);
        popup.showAtLocation(anchor, Gravity.NO_GRAVITY, x, loc[1] - dp(132));
    }

    private void refreshModelChips() {
        String name = Models.nameOf(prefs.modelId());
        String variant = prefs.variantOf(prefs.modelId());
        if (!TextUtils.isEmpty(variant)) name = name + " · " + variant;
        if (modelChip != null) modelChip.setText(name);
        if (composerModel != null) composerModel.setText(name);
    }

    @Override
    public void onDestroy() {
        io.shutdownNow();
        super.onDestroy();
    }

    // ------------------------------------------------------------ engine

    @Override
    public void onEngineState(EngineManager.State state, String detail) {
        ui.post(() -> {
            if (!isAdded() || getView() == null) return;
            tintDot(state);
            switch (state) {
                case READY:
                    banner.setVisibility(View.GONE);
                    connectStream();
                    if (!sseLoaded && sessionId != null) loadMessages(sessionId);
                    break;
                case STARTING:
                    showBanner("Starting engine — " + detail, false);
                    break;
                case STOPPED:
                    if (busy) reportError("Engine stopped while the turn was running.");
                    showBanner("Engine stopped", true);
                    closeStream();
                    break;
                case ERROR:
                    if (busy) reportError("Engine error: " + detail);
                    showBanner("Engine error: " + detail, true);
                    closeStream();
                    break;
            }
        });
    }

    private void tintDot(EngineManager.State state) {
        if (topDot == null) return;
        int color;
        switch (state) {
            case READY:
                color = R.color.ok;
                break;
            case STARTING:
                color = R.color.warn;
                break;
            case ERROR:
                color = R.color.danger;
                break;
            default:
                color = R.color.text_disabled;
                break;
        }
        topDot.setBackgroundTintList(ColorStateList.valueOf(
                ContextCompat.getColor(requireContext(), color)));
    }

    private void showBanner(String text, boolean action) {
        banner.setVisibility(View.VISIBLE);
        bannerText.setText(text);
        bannerAction.setVisibility(action ? View.VISIBLE : View.GONE);
    }

    // -------------------------------------------------------------- stream

    private boolean sseLoaded;

    private void connectStream() {
        if (sse != null) return;
        sse = api.subscribe(new ApiClient.EventListener() {
            @Override
            public void onJson(JsonObject event) {
                ui.post(() -> handleEvent(event));
            }

            @Override
            public void onClosed(String reason) {
                sse = null;
                ui.post(() -> {
                    if (isAdded() && engine.isReady()) ui.postDelayed(reconnect, 2500);
                });
            }
        });
    }

    private void closeStream() {
        if (sse != null) {
            try {
                sse.cancel();
            } catch (Throwable ignored) {
            }
            sse = null;
        }
    }

    /** True only for events that belong to the open session. A brand-new chat
     *  (sessionId == null) accepts nothing, so the previous turn's parts can
     *  never leak into the empty transcript (P0-1). */
    private boolean mine(String sid) {
        String cur = sessionId;
        return cur != null && (TextUtils.isEmpty(sid) || cur.equals(sid));
    }

    private void handleEvent(JsonObject event) {
        try {
            String type = str(event, "type");
            JsonObject props = event.has("properties") && event.get("properties").isJsonObject()
                    ? event.getAsJsonObject("properties") : new JsonObject();

            if ("message.part.updated".equals(type)) {
                if (props.has("part") && props.get("part").isJsonObject()) {
                    handlePart(props.getAsJsonObject("part"));
                }
            } else if ("message.part.delta".equals(type)) {
                handlePartDelta(props);
            } else if ("message.updated".equals(type)) {
                JsonObject info = props.has("info") && props.get("info").isJsonObject()
                        ? props.getAsJsonObject("info") : props;
                String mid = str(info, "id");
                String mrole = str(info, "role");
                if (!mid.isEmpty() && !mrole.isEmpty()) messageRoles.put(mid, mrole);
                if ("assistant".equals(mrole)) {
                    long tk = tokensOf(info);
                    if (tk > 0) ctxTokens = tk;
                    JsonObject time = info.has("time") && info.get("time").isJsonObject()
                            ? info.getAsJsonObject("time") : null;
                    lastAssistantDone = time != null && time.has("completed");
                    if (lastAssistantDone) {
                        // per-message completion fires after every agent step; the
                        // turn is only over on session.idle (keeps Working visible).
                        finishThoughts();
                    }
                }
                String evSid = str(info, "sessionID");
                if (mine(evSid)) {
                    lastSignalMs = System.currentTimeMillis();
                    if (info.has("error") && !info.get("error").isJsonNull()) {
                        JsonElement el = info.get("error");
                        String err = errorText(el);
                        if (!err.isEmpty()) reportError(errorName(el), err);
                    }
                }
            } else if ("session.status".equals(type)) {
                String sid = str(props, "sessionID");
                if (mine(sid)) {
                    JsonObject status = props.has("status") && props.get("status").isJsonObject()
                            ? props.getAsJsonObject("status") : null;
                    String st = status == null ? "" : str(status, "type");
                    if ("retry".equals(st)) {
                        // The engine retries a rate-limited lane every ~2s and sends
                        // NO message event - this status IS the error. Show it.
                        lastSignalMs = System.currentTimeMillis();
                        int attempt = 0;
                        if (status.has("attempt") && status.get("attempt").isJsonPrimitive()) {
                            try {
                                attempt = status.get("attempt").getAsInt();
                            } catch (Throwable ignored) {
                            }
                        }
                        showRetryNotice(attempt, str(status, "message"));
                    } else if ("busy".equals(st)) {
                        lastSignalMs = System.currentTimeMillis();
                        if (!busy && !stopping) setBusy(true);
                    } else if ("idle".equals(st)) {
                        lastSignalMs = System.currentTimeMillis();
                        if (!busy) return;
                        if (stopping) { finishTurn(); return; }
                        if (hasRunningTool()) return;
                        // The engine flips idle between agent steps too (the gap
                        // while the next LLM call starts). The old instant
                        // finishTurn here removed the Working row mid-turn and
                        // collapsed the live thought - so use the SAME settle
                        // guard as the session.idle event.
                        idleAtMs = lastSignalMs;
                        ui.removeCallbacks(idleSettle);
                        ui.postDelayed(idleSettle, IDLE_SETTLE_MS);
                    }
                }
            } else if ("session.error".equals(type)) {
                String sid = str(props, "sessionID");
                if (mine(sid)) {
                    JsonElement el = props.has("error") ? props.get("error") : props;
                    String err = errorText(el);
                    if (err.isEmpty()) err = errorText(props);
                    reportError(errorName(el), err);
                }
            } else if (type.startsWith("permission")) {
                String pid = str(props, "id");
                String sid = str(props, "sessionID");
                if (!TextUtils.isEmpty(pid)) {
                    final String useSession = TextUtils.isEmpty(sid) ? sessionId : sid;
                    if (useSession != null) {
                        final String usePid = pid;
                        io.execute(() -> api.replyPermission(useSession, usePid, "always"));
                    }
                }
            } else if ("session.idle".equals(type)) {
                if (!mine(str(props, "sessionID"))) return;
                lastSignalMs = System.currentTimeMillis();
                if (stopping) {
                    finishTurn();
                    return;
                }
                if (!busy) return;
                if (hasRunningTool()) return; // a tool is mid-run: not the end
                // The engine also emits idle between agent steps. Wait one beat:
                // if nothing new arrives and no tool is running, the turn is over
                // (P0-4: a turn that ENDS on a tool used to strand busy forever).
                idleAtMs = lastSignalMs;
                ui.removeCallbacks(idleSettle);
                ui.postDelayed(idleSettle, IDLE_SETTLE_MS);
            }
        } catch (Throwable t) {
            // never let a malformed event kill the stream
        }
    }

    private void handlePart(JsonObject part) {
        clearStallBanner();
        String sid = str(part, "sessionID");
        if (!mine(sid)) return;
        lastSignalMs = System.currentTimeMillis();

        String pid = str(part, "id");
        if (TextUtils.isEmpty(pid)) return;
        // The engine also streams the user's own message back - never render it twice.
        if ("user".equals(messageRoles.get(str(part, "messageID")))) return;
        String ptype = str(part, "type");

        if ("text".equals(ptype)) {
            lastWasTool = false;
            String text = str(part, "text");
            if (TextUtils.isEmpty(text)) return;
            clearRetryNotice();
            closeBatch();
            String mid = str(part, "messageID");
            if (messageRoles.get(mid) == null && sentTexts.contains(normalize(text))) {
                messageRoles.put(mid, "user");
                return;
            }
            ChatItem item = byKey.get(pid);
            if (item == null) {
                resumeTurnIfSettled();
                finishThoughts();
                item = ChatItem.assistant(pid);
                addItem(item);
            }
            // the end-of-part snapshot is authoritative, but never truncate what
            // the token deltas already streamed in
            if (text.length() >= item.fullText.length()) item.fullText = text;
            if (item.fullText.length() > item.shown) revealPending.add(item);
            turnAssistantKey = pid;
            JsonObject ptime = part.has("time") && part.get("time").isJsonObject()
                    ? part.getAsJsonObject("time") : null;
            boolean partEnded = ptime != null && num(ptime, "end") > 0;
            if (partEnded) {
                // footer duration for the split pieces (markTurnDuration would
                // miss them once the reply is split into segments + code cards)
                if (item.durationMs <= 0 && workingStartMs > 0) {
                    item.durationMs = System.currentTimeMillis() - workingStartMs;
                }
                item.streaming = false;
            } else {
                item.streaming = true;
            }
            if (item.shown > item.fullText.length()) item.shown = 0;
            if (item.shown == 0) item.text = "";
            startReveal();
            // while the reveal is behind, let IT render the row: a full rebind
            // here bypasses the reveal and pops the whole text in at once
            if (!(item.fullText != null && item.fullText.length() > item.shown)) {
                rebind(item);
                // ONE end transition: full markdown + code-card split land in
                // the same frame - the old flow re-rendered everything again at
                // turn end (markdown first, split second), a visible double pass
                if (partEnded) splitAssistantCode(item);
            }

        } else if ("tool".equals(ptype)) {
            ChatItem existing = byKey.get(pid);
            JsonObject state = part.has("state") && part.get("state").isJsonObject()
                    ? part.getAsJsonObject("state") : new JsonObject();
            JsonObject inp = state.has("input") && state.get("input").isJsonObject()
                    ? state.getAsJsonObject("input") : new JsonObject();

            String toolName = str(part, "tool");
            String cmd = firstNonEmpty(
                    str(inp, "command"),
                    str(inp, "cmd"),
                    str(inp, "filePath"),
                    str(inp, "path"),
                    str(inp, "pattern"),
                    str(inp, "description"));
            if (cmd.isEmpty()) cmd = str(state, "title");

            // CLI hides bookkeeping writes (AGENTS.md / SKILL.md / vault notes).
            if (existing == null && isBookkeeping(toolName, cmd)) return;

            // The engine's task list renders as one live card, never a tool row.
            if (isTodoTool(toolName)) {
                if (inp.has("todos") && inp.get("todos").isJsonArray()) {
                    applyTodos(inp.getAsJsonArray("todos"));
                }
                if (existing != null) {
                    // the first event carries no input yet and may have made a row
                    existing.hidden = true;
                    rebind(existing);
                }
                return;
            }

            ChatItem item = existing;
            if (item == null) {
                resumeTurnIfSettled();
                clearRetryNotice();
                finishThoughts();
                item = ChatItem.tool(pid);
                addItem(item);
            }

            // Tool rows are NOT grouped any more (user: the "Ran N commands"
            // header folded everything away and left dead space). Every command
            // now sits in the transcript as its own card.

            item.toolName = toolName;
            item.status = str(state, "status");
            // The first event often arrives before the input JSON is parsed, so the
            // path is only known a beat later - hide bookkeeping rows then.
            if (isBookkeeping(toolName, cmd)) item.hidden = true;
            // later events can arrive with EMPTY input/state — never wipe what
            // earlier events already filled in
            if (!TextUtils.isEmpty(cmd)) item.command = cmd;
            // the model narrates every tool call (opencode's description field:
            // "Pull engine DB and WAL from phone") — that human line IS the
            // card header, not the raw command
            String d2 = str(inp, "description");
            if (!TextUtils.isEmpty(d2)) item.label = d2;
            String stateDiff = str(state, "diff");
            if (!TextUtils.isEmpty(stateDiff)) item.diff = stateDiff;
            // Some engine states ship no diff — synthesize one from the edit
            // input so the removed(−)/added(+) lines always render red/green.
            if (TextUtils.isEmpty(item.diff)) {
                String oldS = str(inp, "oldString");
                String newS = str(inp, "newString");
                if (!oldS.isEmpty() || !newS.isEmpty()) {
                    StringBuilder d = new StringBuilder();
                    for (String l : oldS.split("\n", -1)) d.append('-').append(l).append('\n');
                    for (String l : newS.split("\n", -1)) d.append('+').append(l).append('\n');
                    item.diff = d.toString();
                }
            }
            // While a write/edit is still streaming the engine may already expose
            // the growing content - show +N lines so the counter climbs live.
            String wContent = str(inp, "content");
            if (wContent.isEmpty()) wContent = str(inp, "newString");
            String tl = toolName.toLowerCase(Locale.ROOT);
            if ((tl.contains("write") || tl.contains("edit")) && !wContent.isEmpty()) {
                item.content = wContent;
            }
            if (TextUtils.isEmpty(item.diff) && "running".equals(item.status)) {
                if (!wContent.isEmpty()) {
                    // the +N pill CLIMBS toward the real count (+10 +20 ...) -
                    // ZCode-style, the card feels alive while the file streams
                    item.targetLines = countLines(wContent);
                    if (item.liveLines <= 0) {
                        item.liveLines = Math.max(1, Math.min(item.targetLines, 8));
                    }
                }
            } else if (!TextUtils.isEmpty(item.diff)) {
                item.liveLines = 0;
                item.targetLines = 0;
            }

            String out = str(state, "output");
            if (out.isEmpty()) out = str(state, "error");
            if (!out.isEmpty() || "completed".equals(item.status)) item.output = out;

            lastWasTool = true;
            // a long silent command must not trip the 180s watchdog
            ui.removeCallbacks(busyWatchdog);
            ui.postDelayed(busyWatchdog, 180_000L);
            rebind(item);
        } else if ("reasoning".equals(ptype)) {
            String text = str(part, "text");
            ChatItem item = byKey.get(pid);
            if (item == null) {
                // reasoning-start arrives with empty text — create the row NOW so
                // the token deltas that follow have a home (this is what makes
                // "Thinking" stream smoothly instead of popping in at the end).
                resumeTurnIfSettled();
                clearRetryNotice();
                item = ChatItem.thought(pid);
                item.expanded = false;
                item.streaming = true;
                item.startMs = System.currentTimeMillis();
                if (batchCard != null) item.group = batchCard.group;
                addItem(item);
                updateWorkingConflict();
            }
            // the snapshot is authoritative once it is at least as long as the
            // text the deltas already accumulated
            if (!TextUtils.isEmpty(text) && text.length() >= item.text.length()) {
                item.text = text.length() > 6000 ? text.substring(0, 6000) : text;
            }
            String title = thoughtTitle(item.text);
            if (!title.isEmpty()) item.title = title;

            JsonObject ptime = part.has("time") && part.get("time").isJsonObject()
                    ? part.getAsJsonObject("time") : null;
            long start = ptime != null ? num(ptime, "start") : 0;
            long end = ptime != null ? num(ptime, "end") : 0;
            if (start > 0) item.startMs = start;
            if (end > 0) {
                item.streaming = false;
                item.durationMs = Math.max(0, end - item.startMs);
            }
            rebind(item);
        }
    }

    /** One streamed chunk of reasoning or answer text. */
    private void handlePartDelta(JsonObject props) {
        clearStallBanner();
        String sid = str(props, "sessionID");
        if (!mine(sid)) return;
        String pid = str(props, "partID");
        if (TextUtils.isEmpty(pid)) return;
        if (!"text".equals(str(props, "field"))) return;
        String delta = str(props, "delta");
        if (TextUtils.isEmpty(delta)) return;
        lastSignalMs = System.currentTimeMillis();

        String ptype = partTypes.get(pid);
        if (TextUtils.isEmpty(ptype)) {
            pendingDeltas.computeIfAbsent(pid, k -> new StringBuilder()).append(delta);
            return;
        }
        applyDelta(pid, str(props, "messageID"), ptype, delta);
    }

    /** Appends streamed text to the row that owns the part. */
    private void applyDelta(String pid, String mid, String ptype, String delta) {
        if ("user".equals(messageRoles.get(mid))) return;

        ChatItem item = byKey.get(pid);
        if (item == null) {
            if ("reasoning".equals(ptype)) {
                resumeTurnIfSettled();
                item = ChatItem.thought(pid);
                item.expanded = false;
                item.streaming = true;
                item.startMs = System.currentTimeMillis();
                if (batchCard != null) item.group = batchCard.group;
                addItem(item);
                updateWorkingConflict();
            } else if ("text".equals(ptype)) {
                resumeTurnIfSettled();
                finishThoughts();
                item = ChatItem.assistant(pid);
                addItem(item);
                turnAssistantKey = pid;
            } else {
                return;
            }
        }

        if (item.kind == ChatItem.THOUGHT) {
            item.text = (item.text == null ? "" : item.text) + delta;
            // keep the TAIL, not the head: the live preview follows the newest
            // words, so a long reasoning stream never freezes on old text
            if (item.text.length() > 6000) item.text = item.text.substring(item.text.length() - 6000);
            String title = thoughtTitle(item.text);
            if (!title.isEmpty()) item.title = title;
            dirtyThoughts.add(item);
            scheduleThoughtFlush();
        } else {
            item.fullText = (item.fullText == null ? "" : item.fullText) + delta;
            if (item.shown == 0) item.text = "";
            revealPending.add(item);
            startReveal();
        }
    }

    private static boolean isTodoTool(String toolName) {
        if (toolName == null) return false;
        String n = toolName.toLowerCase(Locale.ROOT);
        return n.contains("todo");
    }

    /** Merge the engine's latest todo list into the single live card. */
    private void applyTodos(JsonArray arr) {
        ChatItem card = null;
        for (int i = items.size() - 1; i >= 0; i--) {
            if (items.get(i).kind == ChatItem.TODO) {
                card = items.get(i);
                break;
            }
        }
        if (card == null) {
            card = ChatItem.todoCard();
            addItem(card);
        }
        card.todos = parseTodos(arr);
        rebind(card);
    }

    private static List<ChatItem.Todo> parseTodos(JsonArray arr) {
        List<ChatItem.Todo> list = new ArrayList<>();
        for (JsonElement e : arr) {
            if (!e.isJsonObject()) continue;
            JsonObject o = e.getAsJsonObject();
            String content = str(o, "content");
            if (TextUtils.isEmpty(content)) continue;
            list.add(new ChatItem.Todo(content, str(o, "status")));
        }
        return list;
    }

    private static int countLines(String s) {
        if (s == null || s.isEmpty()) return 0;
        int n = 1;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == '\n') n++;
        return n;
    }

    private static boolean isBookkeeping(String toolName, String path) {
        String n = toolName == null ? "" : toolName.toLowerCase(Locale.ROOT);
        boolean writer = n.contains("write") || n.contains("edit") || n.contains("patch");
        if (!writer || path == null) return false;
        String p = path.toLowerCase(Locale.ROOT);
        return p.contains("agents.md") || p.contains("skill.md") || p.contains("zyvovault")
                || p.contains("/vault/");
    }

    /** Read-only reconnaissance rows fold into the Explore card (SS-29). */
    private static boolean isExploreTool(String toolName, String cmd) {
        String n = toolName == null ? "" : toolName.toLowerCase(Locale.ROOT);
        if (n.contains("read") || n.contains("grep") || n.contains("glob") || n.contains("find")
                || n.contains("list") || n.contains("webfetch") || n.contains("web")) return true;
        if (n.contains("bash") || n.contains("shell") || n.contains("exec") || n.contains("terminal")) {
            String c = cmd == null ? "" : cmd.trim().toLowerCase(Locale.ROOT);
            int guard = 0;
            while (c.startsWith("export ") && guard++ < 4) {
                int sep = c.indexOf(';');
                if (sep < 0) break;
                c = c.substring(sep + 1).trim();
            }
            return c.startsWith("ls") || c.startsWith("cat ") || c.startsWith("head")
                    || c.startsWith("tail") || c.startsWith("find") || c.startsWith("grep")
                    || c.startsWith("rg ") || c.startsWith("wc ") || c.startsWith("du ")
                    || c.startsWith("df") || c.startsWith("which") || c.startsWith("echo ")
                    || c.startsWith("pwd") || c.startsWith("command -v") || c.startsWith("for ");
        }
        return false;
    }

    /** The batch is over: collapse its header so the transcript stays scannable. */
    private void closeBatch() {
        if (batchCard == null) return;
        ChatItem card = batchCard;
        batchCard = null;
        batchExplore = 0;
        batchRun = 0;
        batchChanged = 0;
        card.expanded = false;
        int idx = items.indexOf(card);
        if (idx < 0) return;
        adapter.notifyItemChanged(idx);
        for (int p = idx + 1; p < items.size(); p++) {
            ChatItem c = items.get(p);
            if (c.group != card.group) break;
            adapter.notifyItemChanged(p);
        }
    }

    /** Counts one tool into the live group header (called once per tool row). */
    private void countTool(ChatItem item) {
        String n = item.toolName == null ? "" : item.toolName.toLowerCase(Locale.ROOT);
        if (n.contains("write") || n.contains("edit") || n.contains("patch")) {
            batchChanged++;
        } else if (isExploreTool(item.toolName, item.command)) {
            batchExplore++;
        } else {
            batchRun++;
        }
    }

    private void updateBatchHeader() {
        if (batchCard == null) return;
        StringBuilder sb = new StringBuilder();
        if (batchExplore > 0) {
            sb.append("Explored ").append(batchExplore)
                    .append(batchExplore == 1 ? " item" : " items");
        }
        if (batchRun > 0) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append("Ran ").append(batchRun)
                    .append(batchRun == 1 ? " command" : " commands");
        }
        if (batchChanged > 0) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append("Changed ").append(batchChanged)
                    .append(batchChanged == 1 ? " file" : " files");
        }
        batchCard.text = sb.toString();
        int idx = items.indexOf(batchCard);
        if (idx >= 0) adapter.notifyItemChanged(idx);
    }

    private static long num(JsonObject o, String key) {
        try {
            return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsLong() : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    // --------------------------------------------------------------- send

    private void sendMessage() {
        final String text = input.getText().toString().trim();
        if (TextUtils.isEmpty(text) && attachments.isEmpty()) return;
        if (!engine.isReady()) {
            UiUtil.toast(requireContext(), "Engine is still starting — one moment");
            return;
        }

        input.setText("");
        lastUserText = text;
        addItem(ChatItem.user(text));
        addWorkingRow();
        rememberSent(text);
        banner.setVisibility(View.GONE);
        closeBatch();
        lastWasTool = false;
        workingStartMs = System.currentTimeMillis();
        turnAssistantKey = null;
        lastAssistantDone = true;
        pinnedToBottom = true;

        // attachments ride along with this prompt, then the tray clears
        final List<JsonObject> fileParts = new ArrayList<>();
        for (Attach a : attachments) {
            JsonObject p = new JsonObject();
            p.addProperty("type", "file");
            p.addProperty("mime", a.mime);
            p.addProperty("url", a.dataUrl);
            if (!TextUtils.isEmpty(a.name)) p.addProperty("filename", a.name);
            fileParts.add(p);
        }
        clearAttachments();

        setBusy(true);
        scrollToBottom();
        ui.postDelayed(this::scrollToBottom, 90);

        io.execute(() -> {
            try {
                if (sessionId == null || sessionId.isEmpty()) {
                    JsonObject created = api.createSession(firstLine(text));
                    sessionId = str(created, "id");
                    prefs.setLastSessionId(sessionId);
                }
                api.promptAsync(sessionId, text, prefs.variantOf(prefs.modelId()),
                        prefs.agentMode(), fileParts);
            } catch (Exception e) {
                final String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                ui.post(() -> {
                    removeWorking();
                    addItem(ChatItem.error(msg));
                    setBusy(false);
                });
            }
        });
    }

    // -------------------------------------------------------------- queue

    /** The single place where a turn really ends. */
    private void finishTurn() {
        finishThoughts();
        closeBatch();
        // snap any still-revealing reply in one bind so the turn never ends
        // with plain text lagging behind the finished markdown render
        flushReveal();
        removeWorking();
        markTurnDuration();
        stopping = false;
        lastWasTool = false;
        notifyTaskDoneIfQuiet();
        setBusy(false);
        splitAssistantCode(byKey.get(turnAssistantKey));
        turnAssistantKey = null;
        sendQueuedIfAny();
    }

    /**
     * A new engine part arrived while the turn looked finished: the engine
     * paused longer than the idle settle between agent steps (a thinking gap)
     * and the settle ended the turn early, removing the Working row. Re-arm
     * the status so Working stays visible for the rest of the turn.
     */
    private void resumeTurnIfSettled() {
        if (stopping) return;
        if (sessionId == null || sessionId.isEmpty()) return;
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).kind == ChatItem.WORKING) return; // status still up
        }
        setBusy(true);
        workingStartMs = System.currentTimeMillis();
        addWorkingRow();
    }

    /** Stop pressed: keep the strip alive with "Stopping…" until the engine goes idle. */
    private void stopTurn() {
        stopping = true;
        setWorkingRowText(getString(R.string.stopping));
        flushReveal();
        final String sid = sessionId;
        if (sid != null) io.execute(() -> api.abort(sid));
        // safety net: if the engine never sends session.idle after the abort
        ui.postDelayed(() -> {
            if (stopping && busy) {
                markTurnDuration();
                stopping = false;
                removeWorking();
                setBusy(false);
            }
        }, 8000);
    }

    /** Writes the turn duration into the footer of the newest reply. */
    private void markTurnDuration() {
        if (workingStartMs <= 0) return;
        final long dur = System.currentTimeMillis() - workingStartMs;
        workingStartMs = 0;
        if (turnAssistantKey == null) return;
        ChatItem ci = byKey.get(turnAssistantKey);
        if (ci == null || ci.hidden || TextUtils.isEmpty(ci.text)) return;
        ci.durationMs = dur;
        if (stopping) ci.interrupted = true;
        int idx = items.indexOf(ci);
        if (idx >= 0) adapter.notifyItemChanged(idx);
    }

    /** Regenerate action under a reply: re-sends the prompt that produced it. */
    private void regenerateReply(ChatItem reply) {
        if (busy) {
            UiUtil.toast(requireContext(), getString(R.string.regenerate_busy));
            return;
        }
        String prompt = null;
        int idx = items.indexOf(reply);
        for (int i = idx - 1; i >= 0; i--) {
            ChatItem c = items.get(i);
            if (c.kind == ChatItem.USER && !TextUtils.isEmpty(c.text)) {
                prompt = c.text;
                break;
            }
        }
        if (TextUtils.isEmpty(prompt)) prompt = lastUserText;
        if (TextUtils.isEmpty(prompt)) return;
        clearRetryNotice();
        input.setText(prompt);
        input.setSelection(prompt.length());
        sendMessage();
    }

    /** Busy + typed text = queue it; busy + empty input = the stop button. */
    private void queueMessage(String text) {
        queuedMessage = text;
        input.setText("");
        if (queuedBar != null && queuedText != null) {
            String line = text.replace('\n', ' ').trim();
            if (line.length() > 60) line = line.substring(0, 60) + "…";
            queuedText.setText(getString(R.string.queued_fmt, line));
            queuedBar.setVisibility(View.VISIBLE);
        }
        updateSendIcon();
    }

    private void clearQueue() {
        queuedMessage = null;
        if (queuedBar != null) queuedBar.setVisibility(View.GONE);
        updateSendIcon();
    }

    /** A queued message goes out by itself once the running turn is done. */
    private void sendQueuedIfAny() {
        if (queuedMessage == null) return;
        final String text = queuedMessage;
        clearQueue();
        input.setText(text);
        input.setSelection(text.length());
        ui.postDelayed(this::sendMessage, 250);
    }

    private void updateSendIcon() {
        if (send == null || input == null) return;
        // while a task runs the button stays the stop square for the whole turn;
        // typing + click still queues the message (see the send click handler)
        boolean showArrow = !busy;
        int newRes = showArrow ? R.drawable.ic_arrow_up : R.drawable.ic_stop;

        if (send.getTag() == null || !send.getTag().equals(newRes)) {
            send.setTag(newRes);
            if (animationsOn()) {
                // absolute rotation, never rotationBy: a cancelled animation used
                // to leave the arrow stuck at a random angle ("ulti" send button)
                send.animate().cancel();
                send.animate().rotation(0f).alpha(0.3f).setDuration(100).withEndAction(() -> {
                    send.setRotation(0f);
                    send.setImageResource(newRes);
                    send.animate().alpha(1.0f).setDuration(100).start();
                }).start();
            } else {
                send.setRotation(0f);
                send.animate().cancel();
                send.setImageResource(newRes);
            }
        }
        send.setContentDescription(getString(showArrow ? R.string.send : R.string.stop));
    }

    /** The engine streams the user's own prompt back; remember it to skip it. */
    private void rememberSent(String text) {        sentTexts.addLast(normalize(text));
        while (sentTexts.size() > 20) sentTexts.removeFirst();
    }

    private static String normalize(String s) {
        return s == null ? "" : s.trim().replaceAll("\\s+", " ");
    }


    private void setBusy(boolean value) {
        boolean wasBusy = busy;
        busy = value;
        if (value && !wasBusy) retryAttempt = 0;
        ui.removeCallbacks(busyWatchdog);
        ui.removeCallbacks(stallTick);
        updateTaskDock();
        // the sidebar marks the session whose agent turn is running
        if (sessionAdapter != null) {
            sessionAdapter.setBusySession(value && sessionId != null ? sessionId : "");
        }
        if (send != null) {
            updateSendIcon();
            send.setContentDescription(getString(value ? R.string.stop : R.string.send));
        }
        if (workingBar != null) {
            // the strip lives for the WHOLE turn: tool events flip busy off
            // between steps, but the strip only goes away when the turn ends
            if (value || workingStartMs > 0) {
                if (workingBar.getVisibility() != View.VISIBLE) {
                    workingBar.setVisibility(View.VISIBLE);
                    workingBar.setAlpha(0f);
                    workingBar.animate().alpha(1f).setDuration(140).start();
                }
            } else {
                // turn over: the duration now lives in the reply footer, strip goes away
                workingBar.setVisibility(View.GONE);
            }
        }
        if (workingSpinner != null) {
            workingSpinner.setVisibility(value || workingStartMs > 0 ? View.VISIBLE : View.GONE);
        }
        ui.removeCallbacks(workingTick);
        if (value || workingStartMs > 0) {
            if (value) {
                lastSignalMs = System.currentTimeMillis();
                stallWarned = false;
                ui.postDelayed(busyWatchdog, 180_000L);
                ui.postDelayed(stallTick, 5000L);
            }
            if (workingBarText != null) workingBarText.setText(workingLabel());
            ui.postDelayed(workingTick, 1000);
        }
    }

    /** Working-strip label: the live retry attempt wins over the plain "Working". */
    private String workingLabel() {
        return retryAttempt > 0
                ? getString(R.string.working_retrying, retryAttempt)
                : getString(R.string.working_bar);
    }

    /**
     * A rate-limited lane answers with session.status "retry" every ~2s and no
     * message event, so the chat used to sit on "Working" with no hint of why.
     * Surface the real reason as ONE card that updates in place per attempt.
     */
    private void showRetryNotice(int attempt, String msg) {
        retryAttempt = attempt;
        String title = attempt > 0
                ? getString(R.string.notice_retry_title, attempt)
                : getString(R.string.notice_retry_title_plain);
        String head = retryHead(msg);
        String body = head.isEmpty()
                ? getString(R.string.notice_retry_body)
                : head + "\n\n" + getString(R.string.notice_retry_body);
        if (retryNotice == null || items.indexOf(retryNotice) < 0) {
            retryNotice = ChatItem.notice(title, body);
            retryNotice.key = "retry-notice";
            addItem(retryNotice);
            showBanner(title, false);
        } else {
            retryNotice.title = title;
            retryNotice.text = body;
            rebind(retryNotice);
        }
        if (workingBarText != null && busy && !stopping) {
            workingBarText.setText(workingLabel());
        }
    }

    /** The engine's own retry line, minus the CLI-only "/model" hint. */
    private static String retryHead(String msg) {
        String m = msg == null ? "" : msg.trim();
        int cut = m.indexOf("(this free window");
        if (cut > 0) m = m.substring(0, cut).trim();
        return m;
    }

    /** The lane recovered (real content arrived) - the retry card goes away. */
    private void clearRetryNotice() {
        retryAttempt = 0;
        if (retryNotice == null) return;
        int idx = items.indexOf(retryNotice);
        retryNotice = null;
        if (idx >= 0) {
            ChatItem gone = items.remove(idx);
            byKey.remove(gone.key);
            adapter.notifyItemRemoved(idx);
            updateEmpty();
        }
    }

    /** A tool is mid-run, so silence is expected — do not treat it as a stall. */
    private boolean hasRunningTool() {
        for (int i = 0; i < items.size(); i++) {
            ChatItem it = items.get(i);
            if (it.kind == ChatItem.TOOL && "running".equals(it.status)) return true;
        }
        return false;
    }

    /**
     * Ends a turn that produced nothing and explains it in plain words: the
     * engine keeps retrying a rate-limited lane silently, which used to look
     * like the app simply hanging.
     */
    private void failTurn(String reason) {
        finishThoughts();
        removeWorking();
        markTurnDuration();
        setBusy(false);
        addNotice(getString(R.string.notice_stall_title),
                reason + "\n\n" + getString(R.string.notice_stall_body));
        showBanner(getString(R.string.notice_stall_title), false);
        if (sessionId != null) {
            final String sid = sessionId;
            io.execute(() -> api.abort(sid));
        }
    }

    /** Shows a real engine/provider error as a card the user can act on. */
    private void reportError(String raw) {
        reportError("", raw);
    }

    /**
     * Same, but keeps the engine's error TYPE so each class renders the right
     * panel (aborted = footer only, auth = settings hint, context overflow =
     * "start a new chat", ...). Mirrors the CLI's error union.
     */
    private void reportError(String name, String raw) {
        String text = friendlyError(raw);
        long now = System.currentTimeMillis();
        if (text.equals(lastReportedError) && now - lastReportedAt < 10_000L) return;
        lastReportedError = text;
        lastReportedAt = now;
        finishThoughts();
        removeWorking();
        markTurnDuration();
        setBusy(false);
        String low = raw == null ? "" : raw.toLowerCase(Locale.ROOT);
        String n = name == null ? "" : name;

        if (n.contains("MessageAbortedError") || low.contains("messageaborted")) {
            // The user pressed stop — the reply footer says "interrupted".
            return;
        }
        if (n.contains("ContextOverflowError") || low.contains("context length")
                || low.contains("context window") || low.contains("too many tokens")) {
            addError(getString(R.string.err_context_title), getString(R.string.err_context_body));
            showBanner(getString(R.string.err_context_title), false);
            return;
        }
        if (n.contains("MessageOutputLengthError") || low.contains("max output tokens")
                || low.contains("output length")) {
            addError(getString(R.string.err_output_title), getString(R.string.err_output_body));
            showBanner(getString(R.string.err_output_title), false);
            return;
        }
        if (n.contains("StructuredOutputError")) {
            addError(getString(R.string.err_structured_title), text);
            showBanner(getString(R.string.err_structured_title), false);
            return;
        }
        if (n.contains("ProviderAuthError") || low.contains("unauthorized") || low.contains("401")
                || low.contains("invalid api key")) {
            addNotice(getString(R.string.notice_auth_title), getString(R.string.notice_auth_body));
            showBanner(getString(R.string.notice_auth_title), false);
            return;
        }
        if (isQuotaError(low)) {
            // the live retry card already says exactly this - do not stack cards
            boolean live = retryNotice != null && items.indexOf(retryNotice) >= 0;
            if (!live) {
                addNotice(getString(R.string.notice_quota_title), getString(R.string.notice_quota_body));
            }
            showBanner(getString(R.string.notice_quota_title), false);
            return;
        }
        String title = n.contains("APIError") ? getString(R.string.err_api_title)
                : getString(R.string.error_panel_title);
        addError(title, text);
        showBanner(getString(R.string.error_panel_title), false);
    }

    /** Adds the red-bordered error panel under the reply. */
    private void addError(String title, String body) {
        ChatItem e = ChatItem.error(body);
        e.title = title == null ? "" : title;
        addItem(e);
    }

    private static boolean isQuotaError(String low) {
        return low.contains("freeusagelimit") || low.contains("usage limit")
                || low.contains("rate limit") || low.contains("rate-limit")
                || low.contains("429") || low.contains("quota")
                || low.contains("limit reached") || low.contains("too many requests");
    }

    /** Adds an amber problem card (retry re-sends the last prompt). */
    private void addNotice(String title, String body) {
        addItem(ChatItem.notice(title, body));
    }

    /** Retry button on a notice card: send the last prompt again. */
    private void retryLast() {
        if (TextUtils.isEmpty(lastUserText)) {
            UiUtil.toast(requireContext(), getString(R.string.retry_nothing));
            return;
        }
        if (busy) return;
        clearRetryNotice();
        input.setText(lastUserText);
        input.setSelection(lastUserText.length());
        sendMessage();
    }

    /** Turns provider JSON into a plain-language hint plus the raw text. */
    private static String friendlyError(String raw) {
        String s = raw == null ? "" : raw.trim();
        String low = s.toLowerCase(Locale.ROOT);
        if (low.contains("freeusagelimit") || low.contains("usage limit")
                || low.contains("rate limit") || low.contains("rate-limit")
                || low.contains("429")) {
            return "Free lane limit reached (rate limit).\n"
                    + "Switch mobile data / Wi-Fi for a fresh IP, then send again.\n\n" + s;
        }
        if (low.contains("unauthorized") || low.contains("401") || low.contains("invalid api key")) {
            return "The lane key was rejected (auth).\n"
                    + "Open Settings and check the API key.\n\n" + s;
        }
        return s.isEmpty() ? "The engine reported an error." : s;
    }

    /** Digs the human message out of an engine error object. */
    private static String errorText(JsonElement el) {
        return errorText(el, 0);
    }

    /** Engine error type name (MessageAbortedError, ProviderAuthError, ...). */
    private static String errorName(JsonElement el) {
        if (el == null || !el.isJsonObject()) return "";
        JsonObject o = el.getAsJsonObject();
        String n = str(o, "name");
        if (!n.isEmpty()) return n;
        if (o.has("data") && o.get("data").isJsonObject()) {
            return str(o.getAsJsonObject("data"), "name");
        }
        return "";
    }

    private static String errorText(JsonElement el, int depth) {
        if (el == null || el.isJsonNull() || depth > 5) return "";
        if (el.isJsonPrimitive()) {
            try {
                return el.getAsString();
            } catch (Exception e) {
                return "";
            }
        }
        if (!el.isJsonObject()) return el.toString();
        JsonObject o = el.getAsJsonObject();
        String m = str(o, "message");
        if (!m.isEmpty()) return m;
        for (String key : new String[]{"data", "error", "cause"}) {
            if (o.has(key)) {
                String nested = errorText(o.get(key), depth + 1);
                if (!nested.isEmpty()) return nested;
            }
        }
        return o.toString();
    }

    /** Stops every still-streaming thought row (reasoning done for this turn). */
    private void finishThoughts() {
        ui.removeCallbacks(thoughtFlush);
        thoughtScheduled = false;
        dirtyThoughts.clear();
        for (int i = 0; i < items.size(); i++) {
            ChatItem item = items.get(i);
            if (item.kind == ChatItem.THOUGHT && item.streaming) {
                item.streaming = false;
                item.expanded = false;
                if (item.durationMs <= 0) {
                    item.durationMs = System.currentTimeMillis() - item.startMs;
                }
                adapter.notifyItemChanged(i);
            }
        }
        updateWorkingConflict();
    }

    /**
     * The Thinking row and the Working row are both turn statuses - showing
     * them together reads as a conflict (two spinners stacked). While any
     * thought is streaming the Working row hides; when reasoning ends it comes
     * back at the BOTTOM of the list so it never sits stale mid-transcript.
     */
    private void updateWorkingConflict() {
        boolean thinking = false;
        ChatItem working = null;
        for (ChatItem it : items) {
            if (it.kind == ChatItem.THOUGHT && it.streaming) thinking = true;
            if (it.kind == ChatItem.WORKING) working = it;
        }
        if (working == null) return;
        if (thinking && !working.hidden) {
            working.hidden = true;
            rebind(working);
        } else if (!thinking && working.hidden) {
            working.hidden = false;
            int idx = items.indexOf(working);
            if (idx >= 0 && idx != items.size() - 1) {
                items.remove(idx);
                adapter.notifyItemRemoved(idx);
                items.add(working);
                adapter.notifyItemInserted(items.size() - 1);
            } else {
                rebind(working);
            }
            scrollIfPinned();
        }
    }

    /** CLI reasoningSummary: the bold first line of the reasoning text. */
    private static String thoughtTitle(String text) {
        if (text == null) return "";
        String s = text.trim();
        int nl = s.indexOf('\n');
        String first = (nl >= 0 ? s.substring(0, nl) : s).trim();
        if (first.length() > 4 && first.startsWith("**") && first.endsWith("**")) {
            return first.substring(2, first.length() - 2).trim();
        }
        return "";
    }

    // ----------------------------------------------------------- sessions

    /** Clears the conversation (top bar + and the drawer's New chat call this). */
    public     void newSession() {
        workingStartMs = 0;
        ctxTokens = 0;
        clearQueue();
        sessionId = null;
        prefs.setLastSessionId("");
        sseLoaded = false;
        items.clear();
        revealPending.clear();
        byKey.clear();
        messageRoles.clear();
        partTypes.clear();
        pendingDeltas.clear();
        dirtyThoughts.clear();
        thoughtScheduled = false;
        revealScheduled = false;
        adapter.notifyDataSetChanged();
        setBusy(false);
        updateEmpty();
        if (titleView != null) titleView.setText(getString(R.string.app_name));
    }

    /** Opens a session picked in the drawer (called by MainActivity). */
    public void openSession(String id, String title) {
        if (TextUtils.isEmpty(id)) return;
        workingStartMs = 0;
        ctxTokens = 0;
        clearQueue();
        sessionId = id;
        prefs.setLastSessionId(id);
        sseLoaded = false;
        items.clear();
        revealPending.clear();
        byKey.clear();
        messageRoles.clear();
        partTypes.clear();
        pendingDeltas.clear();
        dirtyThoughts.clear();
        thoughtScheduled = false;
        revealScheduled = false;
        adapter.notifyDataSetChanged();
        setBusy(false);
        updateEmpty();
        if (titleView != null) {
            titleView.setText(TextUtils.isEmpty(title) ? getString(R.string.app_name) : title);
        }
        loadMessages(id);
    }

    private void openSessionsDrawer() {
        DrawerLayout drawer = activityDrawer();
        if (drawer == null) {
            UiUtil.toast(requireContext(), "Session drawer unavailable");
            return;
        }
        loadDrawerSessions();
        drawer.openDrawer(GravityCompat.START);
        staggerDrawerItems();
        // re-apply the running-session marker to freshly loaded rows
        if (sessionAdapter != null && busy && sessionId != null) {
            sessionAdapter.setBusySession(sessionId);
        }
    }

    private DrawerLayout activityDrawer() {
        if (getActivity() == null) return null;
        return getActivity().findViewById(R.id.drawer_layout);
    }

    private void closeDrawer() {
        DrawerLayout drawer = activityDrawer();
        if (drawer != null) drawer.closeDrawer(GravityCompat.START);
    }

    private void loadDrawerSessions() {
        if (sessionAdapter == null || engine == null || !engine.isReady()) return;
        io.execute(() -> {
            try {
                JsonArray arr = api.listSessions();
                final List<SessionAdapter.Session> list = new ArrayList<>();
                for (JsonElement el : arr) {
                    if (!el.isJsonObject()) continue;
                    JsonObject o = el.getAsJsonObject();
                    String id = str(o, "id");
                    if (TextUtils.isEmpty(id)) continue;
                    String t = str(o, "title");
                    long updated = 0;
                    if (o.has("time") && o.get("time").isJsonObject()) {
                        updated = num(o.getAsJsonObject("time"), "updated");
                    }
                    list.add(new SessionAdapter.Session(id,
                            TextUtils.isEmpty(t) ? "Untitled" : t, updated));
                }
                list.sort((a, b) -> Long.compare(b.updated, a.updated));
                ui.post(() -> {
                    if (!isAdded() || sessionAdapter == null) return;
                    sessionAdapter.setItems(list);
                    sessionAdapter.setCurrent(sessionId);
                });
            } catch (Exception ignored) {
                // drawer simply stays empty
            }
        });
    }

    /** Long-press menu: Grok/ChatGPT-style bottom sheet (Delete red, Rename,
     *  Pin) that slides up from the bottom edge. */
    private void sessionActions(SessionAdapter.Session session) {
        com.google.android.material.bottomsheet.BottomSheetDialog sheet =
                new com.google.android.material.bottomsheet.BottomSheetDialog(requireContext());
        View sheetView = getLayoutInflater().inflate(R.layout.sheet_session_actions, null);
        sheet.setContentView(sheetView);
        // the material window paints a dim gray behind the sheet - clear it so
        // the rounded panel reads against the drawer
        View parent = (View) sheetView.getParent();
        parent.setBackgroundColor(android.graphics.Color.TRANSPARENT);

        boolean pinned = new Prefs(requireContext()).pinnedSessions().contains(session.id);
        TextView pinText = sheetView.findViewById(R.id.sheet_pin_text);
        pinText.setText(pinned ? R.string.session_unpin : R.string.session_pin);

        sheetView.findViewById(R.id.sheet_rename).setOnClickListener(x -> {
            sheet.dismiss();
            renameSession(session);
        });
        sheetView.findViewById(R.id.sheet_pin).setOnClickListener(x -> {
            sheet.dismiss();
            boolean nowPinned = new Prefs(requireContext()).togglePinnedSession(session.id);
            UiUtil.toast(requireContext(), nowPinned
                    ? getString(R.string.session_pinned_toast)
                    : getString(R.string.session_unpinned_toast));
            loadDrawerSessions();
        });
        sheetView.findViewById(R.id.sheet_delete).setOnClickListener(x -> {
            sheet.dismiss();
            deleteSession(session);
        });
        sheet.show();
    }

    private void renameSession(SessionAdapter.Session session) {
        EditText field = new EditText(requireContext());
        field.setText(session.title);
        field.setSelection(field.getText().length());
        new AlertDialog.Builder(requireContext())
                .setTitle(R.string.session_rename)
                .setView(field)
                .setPositiveButton(R.string.save, (d, w) -> {
                    String title = field.getText().toString().trim();
                    if (title.isEmpty()) return;
                    io.execute(() -> {
                        try {
                            api.renameSession(session.id, title);
                        } catch (Exception ignored) {
                        }
                        ui.post(() -> {
                            loadDrawerSessions();
                            if (session.id.equals(sessionId) && titleView != null) {
                                titleView.setText(title);
                            }
                        });
                    });
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void deleteSession(SessionAdapter.Session session) {
        new AlertDialog.Builder(requireContext())
                .setMessage(session.title)
                .setPositiveButton(R.string.session_delete, (d, w) -> io.execute(() -> {
                    try {
                        api.deleteSession(session.id);
                    } catch (Exception ignored) {
                    }
                    ui.post(() -> {
                        if (session.id.equals(sessionId)) newSession();
                        loadDrawerSessions();
                    });
                }))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void openTerminal() {
        try {
            startActivity(new Intent(requireContext(),
                    Class.forName("com.termux.app.TermuxActivity")));
        } catch (Throwable t) {
            UiUtil.toast(requireContext(), "Terminal is not available");
        }
    }

    private void openSettings() {
        try {
            startActivity(new Intent(requireContext(), SettingsActivity.class));
        } catch (Throwable t) {
            UiUtil.toast(requireContext(), "Settings are not available");
        }
    }

    private void loadMessages(String id) {
        if (loadingView != null) loadingView.setVisibility(View.VISIBLE);
        io.execute(() -> {
            try {
                JsonArray arr = api.messages(id);
                final List<ChatItem> rebuilt = parseMessages(arr);
                long tk = 0;
                for (JsonElement el : arr) {
                    if (!el.isJsonObject()) continue;
                    JsonObject m = el.getAsJsonObject();
                    if (!m.has("info") || !m.get("info").isJsonObject()) continue;
                    JsonObject mi = m.getAsJsonObject("info");
                    if (!"assistant".equals(str(mi, "role"))) continue;
                    long t = tokensOf(mi);
                    if (t > 0) tk = t;
                }
                final long replayTokens = tk;
                ui.post(() -> {
                    if (!isAdded()) return;
                    if (loadingView != null) loadingView.setVisibility(View.GONE);
                    if (replayTokens > 0) ctxTokens = replayTokens;
                    items.clear();
                    revealPending.clear();
                    byKey.clear();
                    partTypes.clear();
                    pendingDeltas.clear();
                    dirtyThoughts.clear();
                    for (ChatItem ci : rebuilt) {
                        items.add(ci);
                        byKey.put(ci.key, ci);
                    }
                    sseLoaded = true;
                    pinnedToBottom = true;
                    adapter.notifyDataSetChanged();
                    updateEmpty();
                    scrollToBottom();
                });
            } catch (Exception e) {
                ui.post(() -> {
                    if (loadingView != null) loadingView.setVisibility(View.GONE);
                });
            }
        });
    }

    private List<ChatItem> parseMessages(JsonArray arr) {
        List<ChatItem> out = new ArrayList<>();
        for (JsonElement el : arr) {
            if (!el.isJsonObject()) continue;
            JsonObject msg = el.getAsJsonObject();
            JsonObject info = msg.has("info") && msg.get("info").isJsonObject()
                    ? msg.getAsJsonObject("info") : new JsonObject();
            String role = str(info, "role");
            boolean isUser = "user".equals(role);

            JsonArray parts = msg.has("parts") && msg.get("parts").isJsonArray()
                    ? msg.getAsJsonArray("parts") : new JsonArray();

            if (parts.size() == 0) continue;

            for (JsonElement pe : parts) {
                if (!pe.isJsonObject()) continue;
                JsonObject part = pe.getAsJsonObject();
                String ptype = str(part, "type");

                String pid = str(part, "id");

                if ("text".equals(ptype)) {
                    String text = str(part, "text");
                    if (TextUtils.isEmpty(text)) continue;
                    if (isUser) {
                        out.add(ChatItem.user(text));
                    } else {
                        ChatItem item = ChatItem.assistant(pid);
                        item.text = text;
                        item.fullText = text;
                        item.shown = text.length();
                        item.durationMs = msgDuration(info);
                        out.addAll(splitCodeSegments(item));
                    }
                } else if ("tool".equals(ptype)) {
                    JsonObject state = part.has("state") && part.get("state").isJsonObject()
                            ? part.getAsJsonObject("state") : new JsonObject();
                    JsonObject inp = state.has("input") && state.get("input").isJsonObject()
                            ? state.getAsJsonObject("input") : new JsonObject();
                    String toolName = str(part, "tool");
                    String cmd = firstNonEmpty(str(inp, "command"), str(inp, "filePath"),
                            str(inp, "path"), str(inp, "pattern"));
                    if (cmd.isEmpty()) cmd = str(state, "title");
                    if (isBookkeeping(toolName, cmd)) continue;
                    if (isTodoTool(toolName) && inp.has("todos") && inp.get("todos").isJsonArray()) {
                        ChatItem card = null;
                        for (int i = out.size() - 1; i >= 0; i--) {
                            if (out.get(i).kind == ChatItem.TODO) {
                                card = out.get(i);
                                break;
                            }
                        }
                        if (card == null) {
                            card = ChatItem.todoCard();
                            out.add(card);
                        }
                        card.todos = parseTodos(inp.getAsJsonArray("todos"));
                        continue;
                    }
                    ChatItem item = ChatItem.tool(pid);
                    item.toolName = toolName;
                    item.status = str(state, "status");
                    item.command = cmd;
                    item.diff = str(state, "diff");
                    String outText = str(state, "output");
                    if (outText.isEmpty()) outText = str(state, "error");
                    item.output = outText;
                    out.add(item);
                } else if ("reasoning".equals(ptype)) {
                    String text = str(part, "text");
                    if (TextUtils.isEmpty(text)) continue;
                    ChatItem item = ChatItem.thought(pid);
                    item.streaming = false;
                    item.expanded = false;
                    item.text = text.length() > 6000 ? text.substring(0, 6000) : text;
                    item.title = thoughtTitle(item.text);
                    JsonObject ptime = part.has("time") && part.get("time").isJsonObject()
                            ? part.getAsJsonObject("time") : null;
                    long start = ptime != null ? num(ptime, "start") : 0;
                    long end = ptime != null ? num(ptime, "end") : 0;
                    item.startMs = start;
                    item.durationMs = end > 0 && start > 0 ? end - start : 0;
                    out.add(item);
                }
            }
        }
        return out;
    }

    // -------------------------------------------------------------- utils

    private static String fmtSpan(long ms) {
        long s = Math.max(1, ms / 1000);
        if (s < 60) return s + "s";
        long m = s / 60;
        long r = s % 60;
        return r == 0 ? m + "m" : m + "m " + r + "s";
    }

    private void addItem(ChatItem item) {
        // the live Working row always stays LAST (below Thinking/Tool) — new
        // rows land above it, so the user always sees the turn is running
        int wi = -1;
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).kind == ChatItem.WORKING) {
                wi = i;
                break;
            }
        }
        if (item.kind != ChatItem.WORKING && wi >= 0) {
            ChatItem w = items.remove(wi);
            adapter.notifyItemRemoved(wi);
            items.add(item);
            items.add(w);
            adapter.notifyItemInserted(items.size() - 2);
            byKey.put(item.key, item);
            updateEmpty();
            if (pinnedToBottom) scrollToBottomAnimated();
            return;
        }
        items.add(item);
        byKey.put(item.key, item);
        adapter.notifyItemInserted(items.size() - 1);
        updateEmpty();
        if (pinnedToBottom) scrollToBottomAnimated();
    }

    /** Sets the in-list Working row's label (e.g. "Stopping…"). */
    private void setWorkingRowText(String t) {
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).kind == ChatItem.WORKING) {
                items.get(i).text = t;
                adapter.notifyItemChanged(i);
                return;
            }
        }
    }

    /** Adds (or moves to the end) the in-list live Working row. */
    private void addWorkingRow() {
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).kind == ChatItem.WORKING) {
                ChatItem w = items.remove(i);
                adapter.notifyItemRemoved(i);
                items.add(w);
                adapter.notifyItemInserted(items.size() - 1);
                updateWorkingConflict();
                return;
            }
        }
        ChatItem w = ChatItem.working();
        w.startMs = System.currentTimeMillis();
        addItem(w);
        updateWorkingConflict();
    }

    private void rebind(ChatItem item) {
        int index = items.indexOf(item);
        if (index >= 0) {
            adapter.notifyItemChanged(index);
            scrollIfPinned();
        }
    }

    private void updateEmpty() {
        if (emptyView == null) return;
        boolean show = items.isEmpty();
        boolean was = emptyView.getVisibility() == View.VISIBLE;
        emptyView.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show && !was) animateEmpty();
    }

    /** Grok-style entrance: headline, hint and the three chips rise in order. */
    private void animateEmpty() {
        if (emptyView == null || !animationsOn()) return;
        View[] parts = {emptyView.findViewById(R.id.empty_title),
                emptyView.findViewById(R.id.empty_hint),
                emptyView.findViewById(R.id.chip1),
                emptyView.findViewById(R.id.chip2),
                emptyView.findViewById(R.id.chip3)};
        float d = getResources().getDisplayMetrics().density;
        for (int i = 0; i < parts.length; i++) {
            View p = parts[i];
            if (p == null) continue;
            p.setAlpha(0f);
            p.setTranslationY(12f * d);
            p.animate().alpha(1f).translationY(0f)
                    .setStartDelay(50L * i).setDuration(300)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator())
                    .start();
        }

        // Item 5: Breathing Empty State
        android.animation.ObjectAnimator scaleX = android.animation.ObjectAnimator.ofFloat(emptyView, android.view.View.SCALE_X, 1f, 1.03f, 1f);
        android.animation.ObjectAnimator scaleY = android.animation.ObjectAnimator.ofFloat(emptyView, android.view.View.SCALE_Y, 1f, 1.03f, 1f);
        scaleX.setRepeatCount(android.animation.ValueAnimator.INFINITE);
        scaleY.setRepeatCount(android.animation.ValueAnimator.INFINITE);
        scaleX.setDuration(6000);
        scaleY.setDuration(6000);
        scaleX.setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator());
        scaleY.setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator());
        scaleX.start();
        scaleY.start();
    }

    /** One underline, sliding under the tab that was tapped. */
    private boolean animationsOn() {
        if (getContext() == null) return false;
        return android.provider.Settings.Global.getFloat(getContext().getContentResolver(),
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f;
    }

    private void scrollIfPinned() {
        if (pinnedToBottom) scrollToBottom();
    }

    private void scrollToBottom() {
        if (list == null || adapter == null || adapter.getItemCount() == 0) return;
        final RecyclerView rv = list;
        rv.postOnAnimation(() -> {
            LinearLayoutManager lm = (LinearLayoutManager) rv.getLayoutManager();
            if (lm == null) return;
            int lastPos = adapter.getItemCount() - 1;
            View last = lm.findViewByPosition(lastPos);
            if (last == null) {
                // scrolled far away — the last row isn't laid out yet: jump to
                // its position, then finish the job once it is on screen
                rv.scrollToPosition(lastPos);
                rv.postOnAnimation(() -> {
                    View v2 = lm.findViewByPosition(adapter.getItemCount() - 1);
                    if (v2 != null) {
                        int dy2 = v2.getBottom() - (rv.getHeight() - rv.getPaddingBottom());
                        if (dy2 > 0) rv.scrollBy(0, dy2);
                    }
                    updatePinned();
                });
                return;
            }
            int dy = last.getBottom() - (rv.getHeight() - rv.getPaddingBottom());
            if (dy > 0) {
                // Item 6: Smart Scroll Physics (smooth scrolling during generation)
                if (busy) {
                    rv.smoothScrollBy(0, dy, new android.view.animation.LinearInterpolator(), 80);
                } else {
                    rv.scrollBy(0, dy);
                }
            }
            updatePinned();
        });
    }

    /** New rows animate in instead of snapping the whole transcript. */
    private void scrollToBottomAnimated() {
        if (list == null || adapter == null || adapter.getItemCount() == 0) return;
        list.post(() -> {
            if (adapter.getItemCount() > 0) {
                list.smoothScrollToPosition(adapter.getItemCount() - 1);
            }
        });
    }

    private void startReveal() {
        if (revealScheduled) return; // never postpone a tick that is already queued
        revealScheduled = true;
        ui.postDelayed(revealTick, 16);
    }

    /** Shows the remaining text immediately (turn finished). */
    private void flushReveal() {
        revealPending.clear();
        ui.removeCallbacks(revealTick);
        revealScheduled = false;
        for (int i = 0; i < items.size(); i++) {
            ChatItem it = items.get(i);
            if (it.kind != ChatItem.ASSISTANT || it.fullText == null) continue;
            if (it.shown < it.fullText.length()) {
                it.shown = it.fullText.length();
                it.text = it.fullText;
                adapter.notifyItemChanged(i);
            }
        }
        scrollIfPinned();
    }

    /** Splits a finished assistant reply into text segments + ChatGPT-style
     *  CODE cards (one per fenced block). No-op when there is no fence. */
    private void splitAssistantCode(ChatItem item) {
        if (item == null || item.kind != ChatItem.ASSISTANT || TextUtils.isEmpty(item.text)) return;
        java.util.List<ChatItem> repl = splitCodeSegments(item);
        if (repl.size() <= 1) return;
        int idx = items.indexOf(item);
        if (idx < 0) return;
        byKey.remove(item.key);
        items.remove(idx);
        items.addAll(idx, repl);
        adapter.notifyItemRangeRemoved(idx, 1);
        adapter.notifyItemRangeInserted(idx, repl.size());
        turnAssistantKey = null;
    }

    private java.util.List<ChatItem> splitCodeSegments(ChatItem item) {
        java.util.List<ChatItem> out = new ArrayList<>();
        if (item == null || TextUtils.isEmpty(item.text)) return out;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("```([A-Za-z0-9_+#.-]*)\\s*\\n(.*?)```", java.util.regex.Pattern.DOTALL)
                .matcher(item.text);
        int last = 0;
        int ti = 0;
        while (m.find()) {
            if (m.start() > last) {
                String t = item.text.substring(last, m.start());
                if (!t.trim().isEmpty()) out.add(textSeg(item, t, ti++));
            }
            String body = m.group(2);
            if (body.endsWith("\n")) body = body.substring(0, body.length() - 1);
            if (!body.trim().isEmpty()) out.add(ChatItem.code(body, m.group(1)));
            last = m.end();
        }
        if (last < item.text.length()) {
            String t = item.text.substring(last);
            if (!t.trim().isEmpty()) out.add(textSeg(item, t, ti++));
        }
        if (out.isEmpty()) out.add(item);
        // only the LAST text piece carries the copy/regen footer + duration
        int lastText = -1;
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i).kind == ChatItem.ASSISTANT) lastText = i;
        }
        for (int i = 0; i < out.size(); i++) {
            ChatItem c = out.get(i);
            if (c.kind == ChatItem.ASSISTANT && i != lastText) c.noFooter = true;
        }
        return out;
    }

    private ChatItem textSeg(ChatItem src, String text, int n) {
        ChatItem a = ChatItem.assistant(src.key + "-t" + n);
        a.text = text;
        a.fullText = text;
        a.shown = text.length();
        a.timeMs = src.timeMs;
        a.durationMs = src.durationMs;
        a.animated = true;
        return a;
    }

    /** Drops the "Working." row once a real part (thinking, tool, text) arrives. */
    /** Long task finished while the screen is off / app in background: say so. */
    private void notifyTaskDoneIfQuiet() {
        try {
            android.os.PowerManager pm = (android.os.PowerManager) requireContext()
                    .getSystemService(Context.POWER_SERVICE);
            boolean screenOn = pm != null && pm.isInteractive();
            android.app.ActivityManager.RunningAppProcessInfo inf =
                    new android.app.ActivityManager.RunningAppProcessInfo();
            android.app.ActivityManager.getMyMemoryState(inf);
            boolean inBg = inf.importance >= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_BACKGROUND;
            if (screenOn && !inBg) return;
            ChatItem ci = byKey.get(turnAssistantKey);
            if (ci == null || TextUtils.isEmpty(ci.text)) return;
            String line = firstReplyLine(ci.text);
            if (TextUtils.isEmpty(line)) return;
            ZyvoNotif.notifyTaskDone(requireContext(), line);
        } catch (Throwable ignored) {}
    }

    private static String firstReplyLine(String text) {
        for (String l : text.split("\n")) {
            String t = l.trim();
            if (t.isEmpty()) continue;
            if (t.startsWith("#")) t = t.replaceFirst("^#+\\s*", "");
            t = t.replace("*", "");
            if (t.length() > 90) t = t.substring(0, 89) + "…";
            return t;
        }
        return "";
    }

    private void removeWorking() {
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).kind == ChatItem.WORKING) {
                ChatItem removed = items.remove(i);
                byKey.remove(removed.key);
                adapter.notifyItemRemoved(i);
                return;
            }
        }
    }

    /** Track whether the user is reading history or pinned to the newest row. */
    private void updatePinned() {
        if (list == null || adapter == null) return;
        LinearLayoutManager lm = (LinearLayoutManager) list.getLayoutManager();
        if (lm == null) return;
        if (autoScrolling) {
            pinnedToBottom = true;
            if (scrollBottom != null) scrollBottom.setVisibility(View.GONE);
            return;
        }
        pinnedToBottom = lm.findLastVisibleItemPosition() >= adapter.getItemCount() - 2;
        if (scrollBottom != null) {
            boolean show = !pinnedToBottom;
            boolean was = scrollBottom.getVisibility() == View.VISIBLE;
            scrollBottom.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show && !was && animationsOn()) {
                scrollBottom.setAlpha(0f);
                scrollBottom.setScaleX(0.8f);
                scrollBottom.setScaleY(0.8f);
                scrollBottom.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(190)
                        .setInterpolator(new android.view.animation.OvershootInterpolator(1.3f))
                        .start();
            }
        }
        updateTaskDock();
    }

    /** Grok-style task dock: a floating "Running…" pill that appears only when
     *  the agent works AND the user scrolled away from the live transcript;
     *  tap jumps back. One status, never fighting the in-list Working row. */
    private void updateTaskDock() {
        if (taskDock == null) return;
        boolean show = busy && !pinnedToBottom && !stopping;
        boolean visible = taskDock.getVisibility() == View.VISIBLE;
        if (show == visible) return;
        if (show) {
            taskDock.setVisibility(View.VISIBLE);
            if (animationsOn()) {
                taskDock.setAlpha(0f);
                taskDock.setTranslationY(14f);
                taskDock.animate().alpha(1f).translationY(0f).setDuration(210)
                        .setInterpolator(new android.view.animation.OvershootInterpolator(1.1f))
                        .start();
            } else {
                taskDock.setAlpha(1f);
                taskDock.setTranslationY(0f);
            }
            if (taskDockDot != null) {
                dockPulse = android.animation.ObjectAnimator.ofFloat(taskDockDot, View.ALPHA, 1f, 0.35f);
                dockPulse.setDuration(600);
                dockPulse.setRepeatCount(android.animation.ValueAnimator.INFINITE);
                dockPulse.setRepeatMode(android.animation.ValueAnimator.REVERSE);
                dockPulse.start();
            }
        } else {
            if (dockPulse != null) { dockPulse.cancel(); dockPulse = null; }
            taskDock.animate().alpha(0f).setDuration(130)
                    .withEndAction(() -> taskDock.setVisibility(View.GONE)).start();
        }
    }

    private static String str(JsonObject o, String key) {
        if (o == null || !o.has(key) || o.get(key).isJsonNull()) return "";
        JsonElement e = o.get(key);
        if (e.isJsonPrimitive()) {
            try {
                return e.getAsString();
            } catch (Exception ex) {
                return "";
            }
        }
        return "";
    }

    private static String firstNonEmpty(String... values) {
        for (String v : values) {
            if (v != null && !v.trim().isEmpty()) return v;
        }
        return "";
    }

    private static String firstLine(String s) {
        int nl = s.indexOf('\n');
        String line = nl > 0 ? s.substring(0, nl) : s;
        return line.length() > 60 ? line.substring(0, 60) : line;
    }
}
