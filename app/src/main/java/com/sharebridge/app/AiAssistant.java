/*
 * ShareBridge - Android local-network file transfer
 * Copyright (C) 2026 liufan-eats-code
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */
package com.sharebridge.app;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.animation.PropertyValuesHolder;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * In-app AI assistant: a draggable floating ball over every screen that
 * expands into a compact chat window. Talks to the user's own
 * OpenAI-compatible endpoint (see AiClient); nothing is sent anywhere until
 * the user configures an interface and asks. Local metadata (file index,
 * logs) only leaves the device after an explicit confirmation, and the AI
 * can never run actions itself - it suggests, the user taps to confirm.
 */
public final class AiAssistant {

    /** One findable local file (metadata only; content never leaves). */
    public static final class Candidate {
        public int id;
        public String name = "";
        public String type = "";      // 照片/视频/录音/文档/其他
        public long size;
        public long dateMs;
        public String dir = "";       // directory / bucket name only
    }

    public static final class PickedInfo {
        public String name = "";
        public String rel = "";
        public long size;
    }

    public interface IndexCallback {
        void onIndex(List<Candidate> entries, String note);
    }

    public interface Host {
        AiClient.Config aiConfig();
        boolean aiBallEnabled();
        void openAiSettings();
        /** Async local file index (metadata only), capped by the host. */
        void buildFileIndex(IndexCallback cb);
        /** Adds candidate id to the pending-send list; false when duplicate. */
        boolean addCandidate(int id);
        /** Modes / connection state / pending summary, for diagnosis prompts. */
        String contextSummary();
        String recentLog();
        List<PickedInfo> pickedInfos();
        boolean removePicked(int index);
        /** Applies a suggested transport/privilege after user confirmation. */
        void applySuggestion(String transport, String privilege);
        boolean confirmBeforeSend();
        void setConfirmBeforeSend(boolean v);
        /** Effective send privilege level: 0 normal, 1 ADB, 2 Root. */
        int privilegeLevel();
        /**
         * Executes one AI tool (read-only directly, actions only after the
         * user confirmed in the window). Background thread; returns the
         * result text fed back to the model. Gate errors are returned as
         * text, not thrown, so the model can explain and suggest switching.
         */
        String executeTool(String name, String argsJson);
    }

    private static final String SYSTEM =
            "你是 ShareBridge（安卓局域网文件传输应用）内置的 AI 助手。"
            + "用简洁中文回答，优先给出可操作的步骤。"
            + "你可以使用工具查看本机目录、文件、待发送列表、状态、日志和已装应用，"
            + "也可以提议加入待发送、切换模式、开始/取消分享、执行 shell 命令；"
            + "动作类工具必须等用户在窗口内点确认才会执行，拒绝时不要重复提议同一动作。"
            + "工具权限受当前档位（普通/ADB/Root）约束，档位不足时明示并可建议切换（切换需确认）。";

    private final Activity act;
    private final FrameLayout root;
    private final Host host;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final SharedPreferences prefs;

    private TextView ball;
    private ObjectAnimator breathing;
    private FrameLayout overlay;
    private LinearLayout msgList;
    private ScrollView msgScroll;
    private EditText input;
    private TextView sendBtn;
    private boolean windowOpen;
    private boolean busy;
    private boolean findMode;
    private Runnable lastRetry;

    private final List<AiClient.Msg> history = new ArrayList<>();
    private String summary = "";
    private boolean historyLoaded;

    public AiAssistant(Activity act, FrameLayout root, Host host) {
        this.act = act;
        this.root = root;
        this.host = host;
        this.prefs = act.getSharedPreferences("sharebridge", Context.MODE_PRIVATE);
        loadHistory();
    }

    private File historyFile() {
        return new File(act.getFilesDir(), "ai-history.json");
    }

    /** History persists until the user clears it manually. */
    private void loadHistory() {
        if (historyLoaded) return;
        historyLoaded = true;
        try {
            AiHistory.Loaded loaded = AiHistory.load(historyFile());
            history.addAll(AiHistory.toAiMessages(loaded.messages));
            summary = loaded.summary == null ? "" : loaded.summary;
        } catch (Throwable e) {
            AppLog.w("ai", "AI 历史读取失败 " + e.getMessage());
        }
    }

    private void saveHistory() {
        try {
            AiHistory.save(historyFile(),
                    AiHistory.fromAiMessages(history), summary);
        } catch (Throwable e) {
            AppLog.w("ai", "AI 历史保存失败 " + e.getMessage());
        }
    }

    // ------------------------------------------------------------ ball

    public void attach() {
        if (ball != null) return;
        ball = new TextView(act);
        ball.setText("AI");
        ball.setTextColor(0xFFFFFFFF);
        ball.setTextSize(15);
        ball.setTypeface(Theme.uiMedium());
        ball.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(Theme.ACCENT);
        bg.setStroke(Theme.dp(act, 2), 0xFFFFFFFF);
        ball.setBackground(bg);
        ball.setElevation(Theme.dp(act, 8));
        int size = Theme.dp(act, 54);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(size, size);
        int[] pos = savedPos();
        lp.leftMargin = pos[0];
        lp.topMargin = pos[1];
        root.addView(ball, lp);
        ball.setVisibility(host.aiBallEnabled() ? View.VISIBLE : View.GONE);
        installDrag();
        startBreathing();
    }

    public void refreshVisibility() {
        if (ball == null) attach();
        ball.setVisibility(host.aiBallEnabled() ? View.VISIBLE : View.GONE);
        if (!host.aiBallEnabled()) closeWindow();
    }

    private int[] savedPos() {
        int w = act.getResources().getDisplayMetrics().widthPixels;
        int h = act.getResources().getDisplayMetrics().heightPixels;
        int size = Theme.dp(act, 54);
        int x = prefs.getInt("ai_ball_x", w - size - Theme.dp(act, 16));
        int y = prefs.getInt("ai_ball_y", h - size - Theme.dp(act, 120));
        x = Math.max(0, Math.min(x, Math.max(0, w - size)));
        y = Math.max(0, Math.min(y, Math.max(0, h - size)));
        return new int[]{x, y};
    }

    private void startBreathing() {
        stopBreathing();
        breathing = ObjectAnimator.ofPropertyValuesHolder(ball,
                PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.07f),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.07f));
        breathing.setDuration(1600);
        breathing.setRepeatCount(ObjectAnimator.INFINITE);
        breathing.setRepeatMode(ObjectAnimator.REVERSE);
        breathing.start();
    }

    private void stopBreathing() {
        if (breathing != null) {
            breathing.cancel();
            breathing = null;
            if (ball != null) { ball.setScaleX(1f); ball.setScaleY(1f); }
        }
    }

    private void installDrag() {
        ball.setOnTouchListener(new View.OnTouchListener() {
            private float downX, downY;
            private int startLeft, startTop;
            private boolean moved;

            @Override public boolean onTouch(View v, MotionEvent e) {
                FrameLayout.LayoutParams lp =
                        (FrameLayout.LayoutParams) v.getLayoutParams();
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = e.getRawX();
                        downY = e.getRawY();
                        startLeft = lp.leftMargin;
                        startTop = lp.topMargin;
                        moved = false;
                        stopBreathing();
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        int dx = (int) (e.getRawX() - downX);
                        int dy = (int) (e.getRawY() - downY);
                        if (Math.abs(dx) + Math.abs(dy) > Theme.dp(act, 8)) moved = true;
                        if (moved) {
                            int w = root.getWidth(), h = root.getHeight();
                            lp.leftMargin = clamp(startLeft + dx, 0, w - v.getWidth());
                            lp.topMargin = clamp(startTop + dy, 0, h - v.getHeight());
                            v.setLayoutParams(lp);
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (!moved) {
                            toggleWindow();
                        } else {
                            snapToEdge(lp);
                        }
                        if (!windowOpen) startBreathing();
                        return true;
                    default:
                        return false;
                }
            }
        });
    }

    private void snapToEdge(final FrameLayout.LayoutParams lp) {
        int w = root.getWidth();
        int size = ball.getWidth();
        int margin = Theme.dp(act, 12);
        final int targetX = lp.leftMargin + size / 2 < w / 2
                ? margin : Math.max(margin, w - size - margin);
        final int fromX = lp.leftMargin;
        ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(220);
        anim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override public void onAnimationUpdate(ValueAnimator a) {
                float t = (Float) a.getAnimatedValue();
                lp.leftMargin = fromX + (int) ((targetX - fromX) * t);
                ball.setLayoutParams(lp);
            }
        });
        anim.start();
        prefs.edit().putInt("ai_ball_x", targetX)
                .putInt("ai_ball_y", lp.topMargin).apply();
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(v, Math.max(lo, hi)));
    }

    // ------------------------------------------------------------ window

    public boolean isWindowOpen() { return windowOpen; }

    public void toggleWindow() {
        if (windowOpen) closeWindow();
        else openWindow();
    }

    private void openWindow() {
        if (overlay != null) return;
        windowOpen = true;
        stopBreathing();
        int screenW = act.getResources().getDisplayMetrics().widthPixels;
        int screenH = act.getResources().getDisplayMetrics().heightPixels;

        overlay = new FrameLayout(act);
        overlay.setBackgroundColor(0x66000000);
        overlay.setOnClickListener(v -> closeWindow());

        LinearLayout card = Ui.column(act);
        card.setBackground(Theme.roundStroke(act, Theme.SURFACE, 24, Theme.LINE, 1));
        card.setElevation(Theme.dp(act, 12));
        card.setOnClickListener(v -> { /* swallow */ });
        int pad = Theme.dp(act, 16);
        card.setPadding(pad, Theme.dp(act, 14), pad, Theme.dp(act, 12));

        // Header
        LinearLayout head = Ui.row(act);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView dot = new TextView(act);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(Theme.ACCENT);
        dot.setBackground(dotBg);
        head.addView(dot, new LinearLayout.LayoutParams(Theme.dp(act, 10), Theme.dp(act, 10)));
        head.addView(Ui.hspacer(act, 8));
        LinearLayout titleCol = Ui.column(act);
        titleCol.addView(Ui.text(act, "AI 助手", 16, Theme.TEXT, Theme.display()));
        AiClient.Config cfg = host.aiConfig();
        titleCol.addView(Ui.text(act,
                cfg.ready() ? cfg.model + " · " + hostOf(cfg.baseUrl) : "尚未配置接口",
                10, Theme.TEXT_MUTE, Theme.mono()));
        head.addView(titleCol, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView gear = Ui.text(act, "设置", 12, Theme.ACCENT_DEEP, Theme.uiMedium());
        gear.setPadding(Theme.dp(act, 8), Theme.dp(act, 6), Theme.dp(act, 8), Theme.dp(act, 6));
        gear.setOnClickListener(v -> { closeWindow(); host.openAiSettings(); });
        head.addView(gear);
        TextView clear = Ui.text(act, "清空", 12, Theme.TEXT_DIM, Theme.uiMedium());
        clear.setPadding(Theme.dp(act, 8), Theme.dp(act, 6), Theme.dp(act, 8), Theme.dp(act, 6));
        clear.setOnClickListener(v -> {
            history.clear();
            summary = "";
            prefs.edit().putInt("ai_compressed_upto", 0).apply();
            saveHistory();
            msgList.removeAllViews();
            addSystemNote("对话已清空（本地历史已删除）。");
        });
        head.addView(clear);
        TextView close = Ui.text(act, "✕", 15, Theme.TEXT_DIM, Theme.body());
        close.setPadding(Theme.dp(act, 8), Theme.dp(act, 6), Theme.dp(act, 4), Theme.dp(act, 6));
        close.setOnClickListener(v -> closeWindow());
        head.addView(close);
        card.addView(head);
        card.addView(Ui.spacer(act, 8));
        card.addView(Ui.hairline(act, Theme.LINE_SOFT));
        card.addView(Ui.spacer(act, 8));

        // Messages
        msgScroll = new ScrollView(act);
        msgScroll.setFillViewport(true);
        msgList = Ui.column(act);
        msgScroll.addView(msgList, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(msgScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Quick chips
        card.addView(Ui.spacer(act, 8));
        HorizontalScrollView chipScroll = new HorizontalScrollView(act);
        chipScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = Ui.row(act);
        chips.addView(chip("帮我找要发的文件", v -> startFindMode()));
        chips.addView(Ui.hspacer(act, 8));
        chips.addView(chip("分析日志", v -> analyzeLog()));
        chips.addView(Ui.hspacer(act, 8));
        chips.addView(chip("为什么连不上/传得慢", v -> diagnose()));
        chips.addView(Ui.hspacer(act, 8));
        chips.addView(chip("整理待发送列表", v -> organizePicked()));
        chips.addView(Ui.hspacer(act, 8));
        chips.addView(chip("推荐传输方式", v -> recommendTransport()));
        chipScroll.addView(chips);
        card.addView(chipScroll);

        // Input row
        card.addView(Ui.spacer(act, 10));
        LinearLayout inputRow = Ui.row(act);
        inputRow.setGravity(Gravity.CENTER_VERTICAL);
        input = new EditText(act);
        input.setHint(findMode ? "描述要找的文件，如：上周拍的视频" : "问点什么，或描述要发送的东西…");
        input.setHintTextColor(Theme.TEXT_MUTE);
        input.setTextColor(Theme.TEXT);
        input.setTextSize(14);
        input.setMaxLines(3);
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setBackground(Theme.roundStroke(act, Theme.BG, 16, Theme.LINE, 1));
        int ip = Theme.dp(act, 12);
        input.setPadding(ip, Theme.dp(act, 10), ip, Theme.dp(act, 10));
        inputRow.addView(input, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        inputRow.addView(Ui.hspacer(act, 8));
        sendBtn = Ui.button(act, busy ? "…" : "发送", Theme.ACCENT, 0xFFFFFFFF);
        sendBtn.setTextSize(14);
        sendBtn.setPadding(Theme.dp(act, 16), Theme.dp(act, 11),
                Theme.dp(act, 16), Theme.dp(act, 11));
        sendBtn.setOnClickListener(v -> onSendClicked());
        Ui.press(sendBtn);
        inputRow.addView(sendBtn);
        card.addView(inputRow);

        int cardW = (int) (screenW * 0.86f);
        int cardH = (int) (screenH * 0.55f);
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(cardW, cardH);
        clp.gravity = Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM;
        clp.bottomMargin = Theme.dp(act, 76);
        overlay.addView(card, clp);
        root.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // Keep the ball above the scrim so it stays tappable to close.
        root.bringChildToFront(ball);

        card.setAlpha(0f);
        card.setScaleX(0.92f);
        card.setScaleY(0.92f);
        card.setTranslationY(Theme.dp(act, 24));
        card.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0)
                .setDuration(240).start();

        if (msgList.getChildCount() == 0 && !history.isEmpty()) {
            if (!summary.isEmpty()) {
                addSystemNote("已恢复历史对话（早期内容已自动压缩为摘要，本地记录保留）。");
            }
            int from = Math.max(0, history.size() - 60);
            for (int i = from; i < history.size(); i++) {
                AiClient.Msg m = history.get(i);
                if ("user".equals(m.role)) addBubble(m.content, true);
                else if ("assistant".equals(m.role) && !m.content.isEmpty()) {
                    addBubble(m.content, false);
                }
            }
        }
        if (msgList.getChildCount() == 0) {
            if (!cfg.ready()) {
                addSystemNote("先配置 AI 接口才能对话：点右上角「设置」，填 Base URL、API Key 和模型名"
                        + "（支持 OpenAI 及兼容接口）。Key 只加密保存在本机。");
            } else {
                addSystemNote("你好，我可以帮你找要发送的文件、分析日志、排查连接与速度问题，"
                        + "也可以整理待发送列表。点下方快捷功能，或直接描述你想发的东西。");
            }
        }
        scrollToBottom();
    }

    public void closeWindow() {
        if (overlay == null) { windowOpen = false; return; }
        final FrameLayout ov = overlay;
        overlay = null;
        windowOpen = false;
        findMode = false;
        ov.animate().alpha(0f).setDuration(180)
                .withEndAction(() -> root.removeView(ov)).start();
        if (host.aiBallEnabled()) startBreathing();
    }

    private TextView chip(String label, View.OnClickListener click) {
        TextView c = Ui.text(act, label, 12, Theme.ACCENT_DEEP, Theme.uiMedium());
        c.setBackground(Theme.roundStroke(act, Theme.ACCENT_DIM, 100, Theme.LINE, 1));
        c.setPadding(Theme.dp(act, 12), Theme.dp(act, 7),
                Theme.dp(act, 12), Theme.dp(act, 7));
        c.setOnClickListener(click);
        Ui.press(c);
        return c;
    }

    private static String hostOf(String url) {
        if (url == null) return "";
        String s = url.trim();
        int i = s.indexOf("://");
        if (i >= 0) s = s.substring(i + 3);
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        return s;
    }

    // ------------------------------------------------------------ messages

    private void scrollToBottom() {
        if (msgScroll == null) return;
        msgScroll.post(() -> msgScroll.fullScroll(View.FOCUS_DOWN));
    }

    private TextView addBubble(String text, boolean mine) {
        LinearLayout row = Ui.row(act);
        row.setGravity(mine ? Gravity.END : Gravity.START);
        TextView bubble = Ui.text(act, text, 13.5f,
                mine ? 0xFFFFFFFF : Theme.TEXT, Theme.body());
        bubble.setLineSpacing(0, 1.35f);
        bubble.setBackground(Theme.round(act,
                mine ? Theme.INK : Theme.BG_ELEV, 16));
        int p = Theme.dp(act, 11);
        bubble.setPadding(p, Theme.dp(act, 9), p, Theme.dp(act, 9));
        bubble.setTextIsSelectable(true);
        int maxW = (int) (act.getResources().getDisplayMetrics().widthPixels * 0.68f);
        bubble.setMaxWidth(maxW);
        row.addView(bubble);
        msgList.addView(row);
        msgList.addView(Ui.spacer(act, 8));
        scrollToBottom();
        return bubble;
    }

    private void addSystemNote(String text) {
        TextView note = Ui.text(act, text, 11.5f, Theme.TEXT_MUTE, Theme.body());
        note.setLineSpacing(0, 1.35f);
        note.setGravity(Gravity.CENTER);
        note.setPadding(Theme.dp(act, 10), 0, Theme.dp(act, 10), 0);
        msgList.addView(note);
        msgList.addView(Ui.spacer(act, 10));
        scrollToBottom();
    }

    private void addActionRow(String label, View.OnClickListener click) {
        LinearLayout row = Ui.row(act);
        TextView btn = Ui.ghost(act, label);
        btn.setTextSize(12.5f);
        btn.setOnClickListener(click);
        Ui.press(btn);
        row.addView(btn);
        msgList.addView(row);
        msgList.addView(Ui.spacer(act, 8));
        scrollToBottom();
    }

    private void setBusy(boolean b) {
        busy = b;
        if (sendBtn != null) {
            sendBtn.setText(b ? "…" : "发送");
            sendBtn.setAlpha(b ? 0.55f : 1f);
        }
    }

    // ------------------------------------------------------------ chat core

    private void onSendClicked() {
        if (busy) return;
        String text = input.getText().toString().trim();
        if (text.isEmpty()) {
            if (findMode) toast("先描述一下要找的文件");
            return;
        }
        input.setText("");
        if (findMode || looksLikeFind(text)) {
            findMode = false;
            input.setHint("问点什么，或描述要发送的东西…");
            findFiles(text);
        } else {
            ask(text, text, null);
        }
    }

    public static boolean looksLikeFind(String text) {
        return text.contains("帮我找") || text.contains("找一下")
                || text.contains("在哪") || text.contains("想发")
                || text.contains("要发");
    }

    private boolean requireConfig() {
        if (host.aiConfig().ready()) return true;
        addSystemNote("尚未配置 AI 接口。点右上角「设置」填写 Base URL、API Key 和模型名后再试。");
        return false;
    }

    /**
     * One chat round. displayText is the user bubble; prompt is what actually
     * goes to the model (may carry local context the user confirmed sending).
     * onReply runs on the UI thread with the full reply (for candidate cards).
     */
    private void ask(final String displayText, final String prompt,
                     final java.util.function.Consumer<String> onReply) {
        if (!requireConfig()) return;
        addBubble(displayText, true);
        final TextView bubble = addBubble("思考中…", false);
        setBusy(true);
        lastRetry = () -> ask(displayText, prompt, onReply);
        final AiClient.Config cfg = host.aiConfig();
        final long startedAt = System.currentTimeMillis();
        AppLog.i("ai", "AI 请求开始 model=" + cfg.model
                + " host=" + hostOf(cfg.baseUrl)
                + " endpoint=" + cfg.endpoint());
        final StringBuilder streamed = new StringBuilder();
        final Runnable[] ticker = new Runnable[1];
        ticker[0] = () -> {
            if (!busy) return;
            if (streamed.length() == 0) {
                long sec = (System.currentTimeMillis() - startedAt) / 1000;
                bubble.setText("思考中…（已等待 " + sec + " 秒）");
            }
            ui.postDelayed(ticker[0], 1000);
        };
        ui.postDelayed(ticker[0], 1000);
        new Thread(() -> {
            try {
                maybeCompress(cfg);
                final List<AiClient.Msg> messages = new ArrayList<>();
                messages.add(new AiClient.Msg("system", SYSTEM
                        + (summary.isEmpty() ? ""
                                : "\n\n此前对话摘要（自动压缩）：\n" + summary)
                        + "\n\n当前状态：\n" + host.contextSummary()));
                int from = Math.max(0, history.size() - 24);
                messages.addAll(history.subList(from, history.size()));
                messages.add(new AiClient.Msg("user", prompt));

                String reply = runToolLoop(cfg, messages, bubble, streamed);
                long elapsed = System.currentTimeMillis() - startedAt;
                AppLog.i("ai", "AI 请求成功 model=" + cfg.model
                        + " elapsedMs=" + elapsed
                        + " replyChars=" + reply.length());
                final String finalReply = reply;
                ui.post(() -> {
                    setBusy(false);
                    bubble.setText(finalReply.isEmpty() ? "（空回复）" : finalReply);
                    history.add(new AiClient.Msg("user", displayText));
                    history.add(new AiClient.Msg("assistant", finalReply));
                    saveHistory();
                    addActionRow("复制回复", v -> copyText(finalReply));
                    if (onReply != null) onReply.accept(finalReply);
                    scrollToBottom();
                });
            } catch (Throwable e) {
                long elapsed = System.currentTimeMillis() - startedAt;
                int code = e instanceof AiClient.AiException
                        ? ((AiClient.AiException) e).httpCode : 0;
                String msg = e.getMessage() == null
                        ? e.getClass().getSimpleName() : e.getMessage();
                AppLog.w("ai", "AI 请求失败 code=" + code
                        + " elapsedMs=" + elapsed + " error="
                        + AiClient.sanitizeForAi(msg, 300));
                ui.post(() -> {
                    setBusy(false);
                    bubble.setText("请求失败：" + msg);
                    bubble.setTextColor(Theme.RED);
                    final Runnable retry = lastRetry;
                    addActionRow("重试", v -> { if (retry != null && !busy) retry.run(); });
                    scrollToBottom();
                });
            }
        }, "ai-chat").start();
    }

    /**
     * Tool loop: model may call read-only tools (executed immediately,
     * visible in the window) and action tools (confirmation card first).
     * Interfaces without tools support fall back to structured text calls.
     * Background thread; confirmation blocks on a latch until the user taps.
     */
    private String runToolLoop(AiClient.Config cfg, List<AiClient.Msg> messages,
                               final TextView bubble, final StringBuilder streamed)
            throws Exception {
        boolean useTools = true;
        for (int round = 0; round < 6; round++) {
            streamed.setLength(0);
            AiClient.ChatResult result;
            try {
                result = AiClient.chatWithTools(cfg, messages, useTools, chunk -> {
                    if (chunk.isEmpty()) return;
                    streamed.append(chunk);
                    final String snapshot = streamed.toString();
                    ui.post(() -> {
                        bubble.setText(snapshot);
                        scrollToBottom();
                    });
                });
            } catch (AiClient.AiException e) {
                if (useTools && e.httpCode == 400
                        && e.getMessage() != null
                        && e.getMessage().contains(AiClient.TOOLS_UNSUPPORTED)) {
                    useTools = false;
                    AppLog.i("ai", "接口不支持 tools，回退结构化文本工具协议");
                    AiClient.Msg sys = messages.get(0);
                    messages.set(0, new AiClient.Msg("system",
                            sys.content + "\n\n" + AiTools.fallbackInstruction()));
                    continue;
                }
                throw e;
            }
            List<AiTools.Call> calls = result.toolCalls;
            if (!useTools && (calls == null || calls.isEmpty())) {
                calls = AiTools.parseTextCalls(result.content);
            }
            if (calls == null || calls.isEmpty()) {
                return result.content == null ? "" : result.content;
            }
            if (useTools) {
                messages.add(AiClient.Msg.assistantToolCalls(result.content, calls));
            } else {
                messages.add(new AiClient.Msg("assistant", result.content));
            }
            for (AiTools.Call call : calls) {
                String toolResult = executeOneTool(call);
                if (useTools) {
                    messages.add(AiClient.Msg.toolResult(
                            call.id, call.name, toolResult));
                } else {
                    messages.add(new AiClient.Msg("user",
                            "工具 " + call.name + " 执行结果：\n" + toolResult
                                    + "\n请基于结果继续回答或调用下一个工具。"));
                }
            }
            ui.post(() -> bubble.setText("思考中…"));
        }
        return "工具调用轮次过多，已停止。可以换个说法再试。";
    }

    /** Executes one tool with gate check, visibility and confirmation. */
    private String executeOneTool(final AiTools.Call call) {
        String path = AiTools.argString(call.argsJson, "path");
        String gate = AiTools.gateError(call.name, host.privilegeLevel(), path);
        if (gate != null) {
            AppLog.w("ai", "AI 工具被权限拦截 " + call.name + " " + gate);
            ui.post(() -> addSystemNote("工具 " + call.name + " 被权限拦截：" + gate));
            return "权限不足：" + gate
                    + "。当前档位无法执行，可建议用户切换权限档位（需用户确认）。";
        }
        if (AiTools.isAction(call.name)) {
            boolean ok = confirmTool(call);
            if (!ok) {
                AppLog.i("ai", "AI 动作工具被用户拒绝 " + call.name);
                return "用户拒绝执行该动作。不要重复提议同一动作。";
            }
        } else {
            ui.post(() -> addSystemNote("正在执行：" + AiTools.describe(call.name, call.argsJson) + "…"));
        }
        String argsSummary = AiClient.sanitizeForAi(
                call.argsJson == null ? "" : call.argsJson, 500);
        AppLog.i("ai", "AI 工具调用 " + call.name + " args=" + argsSummary);
        String result;
        try {
            result = host.executeTool(call.name, call.argsJson);
        } catch (Throwable e) {
            result = "执行失败：" + e.getMessage();
        }
        if (result == null) result = "";
        if (result.length() > 12000) result = result.substring(0, 12000) + "\n…（已截断）";
        AppLog.i("ai", "AI 工具结果 " + call.name + " chars=" + result.length());
        return result;
    }

    /** Confirmation card in the window; blocks the tool thread until tapped. */
    private boolean confirmTool(final AiTools.Call call) {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean approved = new AtomicBoolean(false);
        final boolean dangerous = "run_shell".equals(call.name)
                && AiTools.isDangerousCommand(
                        AiTools.argString(call.argsJson, "command"));
        ui.post(() -> {
            LinearLayout card = Ui.column(act);
            card.setBackground(Theme.roundStroke(act,
                    dangerous ? 0xFFF6E3D3 : Theme.BG_ELEV, 16,
                    dangerous ? Theme.RED : Theme.LINE, 1));
            int p = Theme.dp(act, 12);
            card.setPadding(p, p, p, p);
            card.addView(Ui.text(act,
                    dangerous ? "⚠ 危险操作确认" : "AI 请求执行动作",
                    13, dangerous ? Theme.RED : Theme.TEXT, Theme.uiMedium()));
            card.addView(Ui.spacer(act, 6));
            TextView desc = Ui.text(act,
                    AiTools.describe(call.name, call.argsJson),
                    12.5f, Theme.TEXT, Theme.body());
            desc.setTextIsSelectable(true);
            card.addView(desc);
            if (dangerous) {
                card.addView(Ui.spacer(act, 4));
                card.addView(Ui.text(act,
                        "该命令可能删除数据或改变系统状态，确认前请仔细核对全文。",
                        11.5f, Theme.RED, Theme.body()));
            }
            card.addView(Ui.spacer(act, 10));
            LinearLayout btns = Ui.row(act);
            TextView yes = Ui.button(act, "确认执行",
                    dangerous ? Theme.RED : Theme.ACCENT, 0xFFFFFFFF);
            yes.setTextSize(13);
            TextView no = Ui.ghost(act, "拒绝");
            no.setTextSize(13);
            btns.addView(yes);
            btns.addView(Ui.hspacer(act, 10));
            btns.addView(no);
            card.addView(btns);
            msgList.addView(card);
            msgList.addView(Ui.spacer(act, 8));
            scrollToBottom();
            yes.setOnClickListener(v -> {
                approved.set(true);
                yes.setEnabled(false);
                no.setEnabled(false);
                yes.setText("已确认");
                latch.countDown();
            });
            no.setOnClickListener(v -> {
                approved.set(false);
                yes.setEnabled(false);
                no.setEnabled(false);
                no.setText("已拒绝");
                latch.countDown();
            });
        });
        try {
            // Generous wait; timeout counts as rejection, never auto-run.
            if (!latch.await(10, TimeUnit.MINUTES)) return false;
        } catch (InterruptedException e) {
            return false;
        }
        return approved.get();
    }

    /**
     * Auto-compress: when estimated context exceeds the threshold, older
     * turns are summarized by the current model (local truncation fallback).
     * Local history records are kept; only the sent context shrinks.
     */
    private void maybeCompress(AiClient.Config cfg) {
        int threshold = prefs.getInt("ai_compress_threshold", AiHistory.MID);
        if (threshold <= 0) return;
        List<AiHistory.Msg> hist = AiHistory.fromAiMessages(history);
        int tokens = AiHistory.estimateTokens(hist, summary);
        if (!AiHistory.shouldCompress(tokens, threshold)) return;
        // Only summarize turns not already folded into the summary.
        int upto = Math.min(prefs.getInt("ai_compressed_upto", 0), hist.size());
        List<AiHistory.Msg> fresh = hist.subList(upto, hist.size());
        AiHistory.Split split = AiHistory.splitForCompression(fresh, 12);
        if (split.toSummarize.isEmpty()) return;
        String newSummary = null;
        try {
            List<AiClient.Msg> msgs =
                    AiHistory.buildSummaryMessages(split.toSummarize, summary);
            newSummary = AiClient.chat(cfg, msgs, null);
        } catch (Throwable e) {
            AppLog.w("ai", "AI 上下文摘要失败，本地截断兜底 " + e.getMessage());
        }
        if (newSummary == null || newSummary.trim().isEmpty()) {
            StringBuilder sb = new StringBuilder();
            if (!summary.isEmpty()) sb.append(summary).append("\n");
            for (AiHistory.Msg m : split.toSummarize) {
                String c = m.content == null ? "" : m.content;
                if (c.length() > 120) c = c.substring(0, 120) + "…";
                sb.append(m.role).append("：").append(c).append("\n");
            }
            newSummary = sb.toString();
            if (newSummary.length() > 4000) {
                newSummary = newSummary.substring(newSummary.length() - 4000);
            }
        }
        summary = AiHistory.mergeSummary(summary, newSummary);
        prefs.edit().putInt("ai_compressed_upto",
                upto + split.toSummarize.size()).apply();
        // Local history record is kept in full (storage cap applies on
        // save); compression only affects what is sent to the model.
        saveHistory();
        AppLog.i("ai", "AI 上下文已自动压缩 tokens~" + tokens
                + " summarized=" + split.toSummarize.size());
        ui.post(() -> addSystemNote("上下文已自动压缩（早期对话已总结，本地历史保留）。"));
    }

    private void copyText(String text) {
        ClipboardManager cm = (ClipboardManager)
                act.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("ShareBridge AI", text));
            toast("已复制");
        }
    }

    private void toast(String s) {
        Toast.makeText(act, s, Toast.LENGTH_SHORT).show();
    }

    /** Confirmation before local metadata/log text leaves the device. */
    private void confirmSend(String what, String detail, final Runnable go) {
        if (!host.confirmBeforeSend()) { go.run(); return; }
        final CheckBox noMore = new CheckBox(act);
        noMore.setText("不再提醒（可在设置里恢复）");
        noMore.setTextSize(12.5f);
        new AlertDialog.Builder(act)
                .setTitle("发送" + what + "给 AI？")
                .setMessage(detail + "\n\n内容将发送到你自配的接口："
                        + hostOf(host.aiConfig().baseUrl) + "。不包含文件内容本身。")
                .setView(noMore)
                .setNegativeButton("取消", null)
                .setPositiveButton("发送", (d, w) -> {
                    if (noMore.isChecked()) host.setConfirmBeforeSend(false);
                    go.run();
                })
                .show();
    }

    // ------------------------------------------------------------ features

    private void startFindMode() {
        if (!requireConfig()) return;
        findMode = true;
        input.setHint("描述要找的文件，如：上周拍的视频 / 微信下载的 PDF");
        input.requestFocus();
        addSystemNote("描述一下要找的东西：类型、大概时间、名字里的关键词都可以。"
                + "我只看本机文件名等元数据（不读文件内容），发送前会让你确认。");
    }

    private void findFiles(final String query) {
        if (!requireConfig()) return;
        addBubble(query, true);
        addSystemNote("正在索引本机媒体与常用目录…");
        host.buildFileIndex((entries, note) -> {
            if (entries.isEmpty()) {
                addSystemNote("没索引到文件。" + (note == null ? "" : note)
                        + " 可能缺少媒体权限，或文件不在常用目录——可以改用发送页的文件选择器。");
                return;
            }
            final List<Candidate> coarse = coarseFilter(entries, query, 60);
            confirmSend("文件索引元数据",
                    "将把 " + coarse.size() + " 个候选文件的名称、类型、大小、日期、所在目录名"
                            + "发给 AI 排序（索引共 " + entries.size() + " 项，"
                            + (note == null ? "" : note) + "）。",
                    () -> {
                        StringBuilder sb = new StringBuilder();
                        sb.append("用户想发送：").append(query).append("\n");
                        sb.append("下面是本机候选文件（序号 名称 | 类型 | 大小 | 日期 | 目录）：\n");
                        SimpleDateFormat df = new SimpleDateFormat("yyyy-MM-dd", Locale.CHINA);
                        for (int i = 0; i < coarse.size(); i++) {
                            Candidate c = coarse.get(i);
                            sb.append(i).append(' ').append(c.name)
                                    .append(" | ").append(c.type)
                                    .append(" | ").append(Fmt.bytes(c.size))
                                    .append(" | ").append(c.dateMs > 0
                                            ? df.format(new Date(c.dateMs)) : "未知")
                                    .append(" | ").append(c.dir).append('\n');
                        }
                        sb.append("只输出 JSON：{\"picks\":[最匹配的序号,最多8个],"
                                + "\"note\":\"一句话说明为什么选这些\"}，不要输出其他文字。");
                        ask("帮我找：" + query, sb.toString(), reply -> {
                            AiClient.Picks picks = AiClient.parsePicks(reply, coarse.size());
                            if (picks.indices.isEmpty()) {
                                addSystemNote("AI 没挑出明确候选，换个描述再试，"
                                        + "或去发送页手动浏览选择。");
                                return;
                            }
                            addSystemNote("点「加入待发送」把文件加进待发送列表：");
                            for (int idx : picks.indices) {
                                addCandidateCard(coarse.get(idx));
                            }
                        });
                    });
        });
    }

    private void addCandidateCard(final Candidate c) {
        LinearLayout card = Ui.card(act);
        card.setPadding(Theme.dp(act, 12), Theme.dp(act, 10),
                Theme.dp(act, 12), Theme.dp(act, 10));
        card.addView(Ui.text(act, c.name, 13, Theme.TEXT, Theme.uiMedium()));
        SimpleDateFormat df = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA);
        card.addView(Ui.spacer(act, 3));
        card.addView(Ui.mono(act, c.type + " · " + Fmt.bytes(c.size)
                + (c.dateMs > 0 ? " · " + df.format(new Date(c.dateMs)) : "")
                + (c.dir.isEmpty() ? "" : " · " + c.dir), 10.5f, Theme.TEXT_DIM));
        card.addView(Ui.spacer(act, 8));
        final TextView add = Ui.button(act, "加入待发送", Theme.ACCENT, 0xFFFFFFFF);
        add.setTextSize(13);
        add.setPadding(Theme.dp(act, 14), Theme.dp(act, 8),
                Theme.dp(act, 14), Theme.dp(act, 8));
        add.setOnClickListener(v -> {
            boolean ok = host.addCandidate(c.id);
            add.setText(ok ? "已加入 ✓" : "已在待发送列表");
            add.setAlpha(0.55f);
            add.setOnClickListener(null);
        });
        Ui.press(add);
        LinearLayout row = Ui.row(act);
        row.addView(add);
        card.addView(row);
        msgList.addView(card);
        msgList.addView(Ui.spacer(act, 8));
        scrollToBottom();
    }

    /**
     * Local coarse ranking before anything is sent: type words, time words
     * and name tokens from the query score the index; newest wins ties.
     */
    public static List<Candidate> coarseFilter(List<Candidate> entries, String query, int cap) {
        final long now = System.currentTimeMillis();
        final String q = query == null ? "" : query.toLowerCase(Locale.ROOT);
        List<Candidate> sorted = new ArrayList<>(entries);
        Collections.sort(sorted, new Comparator<Candidate>() {
            @Override public int compare(Candidate a, Candidate b) {
                int sa = score(a, q, now), sb = score(b, q, now);
                if (sa != sb) return sb - sa;
                return Long.compare(b.dateMs, a.dateMs);
            }
        });
        return new ArrayList<>(sorted.subList(0, Math.min(cap, sorted.size())));
    }

    static int score(Candidate c, String q, long now) {
        int s = 0;
        String name = c.name.toLowerCase(Locale.ROOT);
        String dir = c.dir.toLowerCase(Locale.ROOT);
        if ((q.contains("视频") || q.contains("录像")) && "视频".equals(c.type)) s += 40;
        if ((q.contains("照片") || q.contains("图片") || q.contains("相片"))
                && "照片".equals(c.type)) s += 40;
        if ((q.contains("录音") || q.contains("音频")) && "录音".equals(c.type)) s += 40;
        if ((q.contains("文档") || q.contains("pdf") || q.contains("文件"))
                && "文档".equals(c.type)) s += 25;
        if (q.contains("微信") && (dir.contains("weixin") || dir.contains("微信")
                || dir.contains("micromsg"))) s += 40;
        if (q.contains("下载") && (dir.contains("download") || dir.contains("下载"))) s += 30;
        if (q.contains("截图") && (dir.contains("screenshot") || name.contains("screenshot"))) s += 40;
        long ageDays = c.dateMs > 0 ? (now - c.dateMs) / 86400000L : 9999;
        if (q.contains("今天") && ageDays <= 1) s += 30;
        if (q.contains("昨天") && ageDays >= 1 && ageDays <= 2) s += 30;
        if (q.contains("上周") && ageDays >= 3 && ageDays <= 14) s += 25;
        if (q.contains("最近") && ageDays <= 7) s += 20;
        for (String token : q.split("[\\s,，。、的了个那这]+")) {
            if (token.length() >= 2 && name.contains(token)) s += 15;
        }
        if (ageDays <= 30) s += 5;
        return s;
    }

    private void analyzeLog() {
        if (!requireConfig()) return;
        confirmSend("最近日志", "将把最近约 12000 字的运行日志（已脱敏）发给 AI 分析。",
                () -> {
                    String log = AiClient.sanitizeForAi(host.recentLog(), 12000);
                    ask("分析日志", "下面是 ShareBridge 最近的运行日志，请定位异常与失败原因，"
                            + "按重要性列出问题和解决步骤；没发现问题就说明。\n\n" + log, null);
                });
    }

    private void diagnose() {
        if (!requireConfig()) return;
        confirmSend("状态与日志", "将把当前模式、连接状态摘要和最近日志（已脱敏）发给 AI 排查。",
                () -> {
                    String log = AiClient.sanitizeForAi(host.recentLog(), 8000);
                    ask("为什么连不上/传得慢",
                            "用户反馈连接不上或传输慢。当前状态：\n" + host.contextSummary()
                                    + "\n最近日志：\n" + log
                                    + "\n请给出最可能的原因和逐步排查方法，优先检查协议版本、"
                                    + "AP 隔离、权限、频段与发现广播。", null);
                });
    }

    private void organizePicked() {
        if (!requireConfig()) return;
        List<PickedInfo> picked = host.pickedInfos();
        if (picked.isEmpty()) {
            addSystemNote("待发送列表是空的，先去发送页添加文件，或让我帮你找。");
            return;
        }
        long total = 0;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < picked.size(); i++) {
            PickedInfo p = picked.get(i);
            total += p.size;
            if (i < 100) {
                sb.append(i).append(' ').append(p.rel)
                        .append(" | ").append(Fmt.bytes(p.size)).append('\n');
            }
        }
        final String listing = sb.toString();
        final long fTotal = total;
        final int count = picked.size();
        confirmSend("待发送列表", "将把待发送的 " + count + " 个文件名称与大小发给 AI 整理。",
                () -> ask("整理待发送列表",
                        "待发送共 " + count + " 个文件，总大小 " + Fmt.bytes(fTotal)
                                + "（按局域网 30MB/s、Direct 80MB/s 估算耗时）。清单：\n"
                                + listing
                                + "\n请总结构成、预计耗时，指出重复或异常大文件，"
                                + "并给出整理建议。不要替用户删除。", null));
        // Local duplicate detection with user-confirmed removal.
        java.util.Map<String, Integer> seen = new java.util.HashMap<>();
        for (int i = 0; i < picked.size(); i++) {
            PickedInfo p = picked.get(i);
            String key = p.name + "|" + p.size;
            Integer prev = seen.get(key);
            if (prev != null) {
                final int idx = i;
                addActionRow("疑似重复：" + p.name + "（点此移除第 " + (idx + 1) + " 个）",
                        v -> {
                            if (host.removePicked(idx)) {
                                toast("已移除");
                                v.setAlpha(0.4f);
                                v.setOnClickListener(null);
                            }
                        });
            } else {
                seen.put(key, i);
            }
        }
    }

    private void recommendTransport() {
        if (!requireConfig()) return;
        confirmSend("状态摘要", "将把当前模式与待发送概况发给 AI 推荐传输方式。",
                () -> ask("推荐传输方式",
                        "当前状态：\n" + host.contextSummary()
                                + "\n请推荐用局域网还是 Direct 热点、什么权限档位，说明理由，"
                                + "最后一行单独输出结论，如：结论：Direct + 普通。", null));
        LinearLayout row = Ui.row(act);
        TextView lan = Ui.ghost(act, "切到局域网发送");
        lan.setTextSize(12.5f);
        lan.setOnClickListener(v -> host.applySuggestion("lan", null));
        row.addView(lan);
        row.addView(Ui.hspacer(act, 8));
        TextView direct = Ui.ghost(act, "切到 Direct 发送");
        direct.setTextSize(12.5f);
        direct.setOnClickListener(v -> host.applySuggestion("direct", null));
        row.addView(direct);
        msgList.addView(row);
        msgList.addView(Ui.spacer(act, 8));
        scrollToBottom();
    }
}
