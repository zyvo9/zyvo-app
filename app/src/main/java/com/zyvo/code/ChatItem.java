package com.zyvo.code;

/** One bubble in the conversation. */
public final class ChatItem {

    public static final int USER = 0;
    public static final int ASSISTANT = 1;
    public static final int TOOL = 2;
    public static final int ERROR = 3;
    public static final int SUMMARY = 4;
    public static final int THOUGHT = 5;
    public static final int WORKING = 6;
    public static final int TODO = 7;
    /** Amber card for engine problems the user must see (quota, auth, stall). */
    public static final int NOTICE = 8;
    public static final int CODE = 9;

    /** One row of the engine's todo list. */
    public static final class Todo {
        public final String content;
        public final String status;

        public Todo(String content, String status) {
            this.content = content == null ? "" : content;
            this.status = status == null ? "pending" : status;
        }
    }

    public java.util.List<Todo> todos = null;

    public int kind;
    public String key = "";
    public String label = "";
    public String text = "";
    /** Full text received from the engine; {@link #shown} chars are revealed so far. */
    public String fullText = "";
    public int shown = 0;
    public String toolName = "";
    public String command = "";
    public String output = "";
    /** What a write/edit tool wrote (the file content) — shown in the expand box. */
    public String content = "";
    public String status = "";
    public String diff = "";
    /** Live line count while a write/edit streams (shown as +N before the diff lands). */
    public int liveLines = 0;
    /** Real line count of the streaming write/edit - the +N pill climbs toward it. */
    public int targetLines = 0;
    public String title = "";
    /** Fenced-code language tag for CODE rows. */
    public String lang = "";
    /** Bookkeeping writes (AGENTS.md / SKILL.md / vault) stay invisible. */
    public boolean hidden = false;
    /** Entrance animation already played for this row. */
    public boolean animated = false;
    /** The reply action row (copy/regenerate/share) has already slid in. */
    public boolean actionsAnimated = false;
    /** Reply split into text + code cards: only the LAST text piece keeps the
     *  copy/regen footer, otherwise every piece showed its own action row. */
    public boolean noFooter = false;
    public boolean expanded = false;
    public boolean collapsed = false;
    public boolean full = false;
    /** The "$ command" box shows the whole command, not the 120-char preview. */
    /** The `+N −N` chip was tapped — show the changed lines inline. */
    public boolean showDiff = false;
    public boolean error = false;
    /** The turn was stopped by the user — footer shows "interrupted". */
    public boolean interrupted = false;
    /** Engine error name (MessageAbortedError, ProviderAuthError, APIError, ...). */
    public String errorName = "";
    /** Tool cards belonging to one "Worked for ..." summary share a group. */
    public int group = 0;
    public long timeMs = 0;

    // ---- render caches -----------------------------------------------------
    // A row re-binds on every scroll tick. Parsing the same markdown/syntax
    // again is pure waste, so the parsed result is kept here until the source
    // string changes (streaming deltas change it on every tick, so live rows
    // simply miss the cache and stay correct).
    /** Parsed markdown for the assistant/user body. */
    public android.text.Spanned mdCache;
    public String mdSrc;
    /** LIVE markdown while streaming (rebuilt at most every ~120ms) so the
     *  finished render is no longer a visible re-layout swap - Grok style. */
    public android.text.Spanned streamMdCache;
    public long streamMdAt;
    /** Parsed markdown for a finished thinking row body. */
    public android.text.Spanned mdBodyCache;
    public String mdBodySrc;
    /** Highlighted + line-capped code card body. */
    public CharSequence codeCache;
    public String codeSrc;

    // thinking rows
    public long startMs = 0;
    public long durationMs = 0;
    public boolean streaming = false;

    public static ChatItem user(String text) {
        ChatItem i = new ChatItem();
        i.kind = USER;
        i.text = text;
        i.key = "u-" + System.nanoTime();
        i.timeMs = System.currentTimeMillis();
        return i;
    }

    public static ChatItem assistant(String key) {
        ChatItem i = new ChatItem();
        i.kind = ASSISTANT;
        i.key = key;
        i.label = "ZYVO";
        i.timeMs = System.currentTimeMillis();
        return i;
    }

    public static ChatItem tool(String key) {
        ChatItem i = new ChatItem();
        i.kind = TOOL;
        i.key = key;
        return i;
    }

    public static ChatItem code(String content, String lang) {
        ChatItem i = new ChatItem();
        i.kind = CODE;
        i.key = "code-" + System.nanoTime();
        i.text = content == null ? "" : content;
        i.lang = lang == null ? "" : lang;
        i.timeMs = System.currentTimeMillis();
        return i;
    }

    public static ChatItem thought(String key) {
        ChatItem i = new ChatItem();
        i.kind = THOUGHT;
        i.key = key;
        i.streaming = true;
        i.startMs = System.currentTimeMillis();
        return i;
    }

    public static ChatItem working() {
        ChatItem i = new ChatItem();
        i.kind = WORKING;
        i.key = "working";
        i.label = "Working";
        i.timeMs = System.currentTimeMillis();
        return i;
    }

    /** Single live card that the engine's todo list keeps updating. */
    public static ChatItem todoCard() {
        ChatItem i = new ChatItem();
        i.kind = TODO;
        i.key = "todos";
        return i;
    }

    public static ChatItem error(String text) {
        ChatItem i = new ChatItem();
        i.kind = ERROR;
        i.key = "e-" + System.nanoTime();
        i.label = "ERROR";
        i.text = text;
        i.error = true;
        i.timeMs = System.currentTimeMillis();
        return i;
    }

    /** Visible problem card; {@code text} is the body, {@code title} the headline. */
    public static ChatItem notice(String title, String body) {
        ChatItem i = new ChatItem();
        i.kind = NOTICE;
        i.key = "n-" + System.nanoTime();
        i.title = title == null ? "" : title;
        i.text = body == null ? "" : body;
        i.timeMs = System.currentTimeMillis();
        return i;
    }
}
