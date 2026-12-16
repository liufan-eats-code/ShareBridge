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

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Persistent AI conversation history plus the context-compression logic:
 * size caps with oldest-first trimming, a rough token estimate, the
 * compression threshold tiers, and summary prompt assembly.
 *
 * Pure Java + java.io (no Android), so AiToolsTest covers it on the host.
 * The stored record is {@link Msg} (role/content/ts); converters bridge to
 * {@link AiClient.Msg} for the wire. A compressed-away prefix is kept as a
 * plain-text {@code summary} alongside the surviving messages and is never
 * trimmed away by the size caps.
 */
public final class AiHistory {
    private AiHistory() {}

    public static final int MAX_MESSAGES = 400;
    public static final int MAX_BYTES = 2 * 1024 * 1024;

    /** Compression threshold tiers, in estimated tokens. OFF disables it. */
    public static final int OFF = 0;
    public static final int LOW = 8000;
    public static final int MID = 16000;
    public static final int HIGH = 32000;
    public static final int THRESHOLD_OFF = OFF;
    public static final int THRESHOLD_LOW = LOW;
    public static final int THRESHOLD_MID = MID;
    public static final int THRESHOLD_HIGH = HIGH;

    /** One stored message. {@code ts} is epoch millis (0 when unknown). */
    public static final class Msg {
        public String role;
        public String content;
        public long ts;

        public Msg(String role, String content) {
            this(role, content, System.currentTimeMillis());
        }

        public Msg(String role, String content, long ts) {
            this.role = role == null ? "" : role;
            this.content = content == null ? "" : content;
            this.ts = ts;
        }
    }

    /** Result of {@link #load} / {@link #parse}: messages plus summary. */
    public static final class Loaded {
        public List<Msg> messages = new ArrayList<>();
        public String summary = "";
    }

    /** Result of {@link #splitForCompression}. */
    public static final class Split {
        /** Older part to fold into the summary. */
        public List<Msg> toSummarize = new ArrayList<>();
        /** Recent part kept verbatim. */
        public List<Msg> keep = new ArrayList<>();
    }

    // ----------------------------------------------------------- converters

    public static Msg fromAi(AiClient.Msg m) {
        return m == null ? null : new Msg(m.role, m.content);
    }

    public static AiClient.Msg toAi(Msg m) {
        return m == null ? null : new AiClient.Msg(m.role, m.content);
    }

    public static List<Msg> fromAiMessages(List<AiClient.Msg> messages) {
        List<Msg> out = new ArrayList<>();
        if (messages != null) {
            for (AiClient.Msg m : messages) {
                if (m != null) out.add(fromAi(m));
            }
        }
        return out;
    }

    public static List<AiClient.Msg> toAiMessages(List<Msg> messages) {
        List<AiClient.Msg> out = new ArrayList<>();
        if (messages != null) {
            for (Msg m : messages) {
                if (m != null) out.add(toAi(m));
            }
        }
        return out;
    }

    // --------------------------------------------------------- serialize/IO

    /**
     * History as one JSON document:
     * {@code {"version":1,"summary":"...","messages":[{role,content,ts}]}}.
     * Does not trim; {@link #save} applies the caps.
     */
    public static String serialize(List<Msg> messages, String summary) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"version\":1,\"summary\":")
                .append(AiClient.jsonString(summary == null ? "" : summary))
                .append(",\"messages\":[");
        if (messages != null) {
            for (int i = 0; i < messages.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(msgJson(messages.get(i)));
            }
        }
        return sb.append("]}").toString();
    }

    private static String msgJson(Msg m) {
        if (m == null) m = new Msg("", "", 0);
        return "{\"role\":" + AiClient.jsonString(m.role)
                + ",\"content\":" + AiClient.jsonString(m.content)
                + ",\"ts\":" + m.ts + "}";
    }

    /**
     * Inverse of {@link #serialize}; also accepts a bare messages array.
     * Null/blank/corrupt input yields an empty {@link Loaded} rather than
     * throwing, so a damaged history file degrades to a fresh conversation.
     */
    public static Loaded parse(String text) {
        Loaded out = new Loaded();
        if (text == null || text.trim().isEmpty()) return out;
        Object root;
        try {
            root = AiClient.Json.parse(text);
        } catch (Exception e) {
            return out;
        }
        Object messages = root;
        if (root instanceof Map) {
            Object summary = ((Map<?, ?>) root).get("summary");
            if (summary instanceof String) out.summary = (String) summary;
            messages = ((Map<?, ?>) root).get("messages");
        }
        if (messages instanceof List) {
            for (Object item : (List<?>) messages) {
                if (!(item instanceof Map)) continue;
                Map<?, ?> map = (Map<?, ?>) item;
                Object role = map.get("role");
                Object content = map.get("content");
                Object ts = map.get("ts");
                out.messages.add(new Msg(
                        role instanceof String ? (String) role : "",
                        content instanceof String ? (String) content : "",
                        ts instanceof Number ? ((Number) ts).longValue() : 0));
            }
        }
        return out;
    }

    /**
     * Writes the history to {@code file} (UTF-8), trimming oldest messages
     * to the caps first (the summary is always kept). Parent directories
     * are created. The write goes through a sibling temp file + rename when
     * possible so a crash mid-write does not corrupt the previous history.
     */
    public static void save(File file, List<Msg> messages, String summary)
            throws IOException {
        byte[] bytes = serialize(trim(messages, summary), summary)
                .getBytes(StandardCharsets.UTF_8);
        File parent = file.getAbsoluteFile().getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        File tmp = new File(parent, file.getName() + ".tmp");
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            out.write(bytes);
        } finally {
            out.close();
        }
        if (!tmp.renameTo(file)) {
            // Rename can fail across filesystems / over an existing file on
            // some platforms; fall back to a direct write.
            FileOutputStream direct = new FileOutputStream(file);
            try {
                direct.write(bytes);
            } finally {
                direct.close();
            }
            tmp.delete();
        }
    }

    /**
     * Reads a history file written by {@link #save}. A missing file yields
     * an empty {@link Loaded}; corrupt content does too (see {@link #parse}).
     */
    public static Loaded load(File file) throws IOException {
        if (file == null || !file.exists()) return new Loaded();
        FileInputStream in = new FileInputStream(file);
        try {
            byte[] buf = new byte[(int) Math.min(file.length(), MAX_BYTES * 2L)];
            int off = 0;
            int n;
            while (off < buf.length
                    && (n = in.read(buf, off, buf.length - off)) > 0) {
                off += n;
            }
            return parse(new String(buf, 0, off, StandardCharsets.UTF_8));
        } finally {
            in.close();
        }
    }

    /**
     * Copy of {@code messages} trimmed to {@link #MAX_MESSAGES} and
     * {@link #MAX_BYTES} (serialized size including the summary), dropping
     * the oldest first. A single message that alone exceeds the byte cap
     * has its content truncated (head kept) rather than being dropped.
     */
    public static List<Msg> trim(List<Msg> messages, String summary) {
        List<Msg> out = new ArrayList<>();
        if (messages != null) {
            for (Msg m : messages) {
                if (m != null) out.add(m);
            }
        }
        while (out.size() > MAX_MESSAGES) out.remove(0);

        int overhead = utf8Length("{\"version\":1,\"summary\":"
                + AiClient.jsonString(summary == null ? "" : summary)
                + ",\"messages\":[]}");
        int[] sizes = new int[out.size()];
        long total = overhead;
        for (int i = 0; i < out.size(); i++) {
            sizes[i] = utf8Length(msgJson(out.get(i))) + 1; // + comma
            total += sizes[i];
        }
        int drop = 0;
        while (total > MAX_BYTES && out.size() - drop > 1) {
            total -= sizes[drop];
            drop++;
        }
        if (drop > 0) out = new ArrayList<>(out.subList(drop, out.size()));
        if (total > MAX_BYTES && out.size() == 1) {
            Msg only = out.get(0);
            int budget = Math.max(0, MAX_BYTES - overhead - 64);
            String content = only.content;
            // Shrink by characters until the escaped UTF-8 form fits; the
            // loop converges in a couple of passes for realistic content.
            while (!content.isEmpty()
                    && utf8Length(AiClient.jsonString(content)) > budget) {
                int excess = utf8Length(AiClient.jsonString(content)) - budget;
                int cut = Math.max(1, Math.min(content.length(),
                        excess / 2 + 1));
                content = content.substring(0, content.length() - cut);
            }
            out.set(0, new Msg(only.role, content, only.ts));
        }
        return out;
    }

    private static int utf8Length(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }

    // ------------------------------------------------------------ compression

    /**
     * Rough token estimate: CJK characters (Han, kana, hangul, fullwidth)
     * count ~1 token each, everything else ~4 characters per token, plus a
     * small per-message overhead. Good enough for threshold decisions; it
     * is not a real tokenizer.
     */
    public static int estimateTokens(List<Msg> messages, String summary) {
        long tokens = estimateTextTokens(summary);
        if (messages != null) {
            for (Msg m : messages) {
                if (m == null) continue;
                tokens += 4 + estimateTextTokens(m.content);
            }
        }
        return tokens > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) tokens;
    }

    private static long estimateTextTokens(String text) {
        if (text == null || text.isEmpty()) return 0;
        long cjk = 0;
        long other = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (isCjk(c)) cjk++;
            else other++;
        }
        return cjk + (other + 3) / 4;
    }

    private static boolean isCjk(char c) {
        return (c >= 0x2E80 && c <= 0x9FFF)      // radicals .. unified ideographs
                || (c >= 0x3400 && c <= 0x4DBF)  // extension A (inside above, kept explicit)
                || (c >= 0xF900 && c <= 0xFAFF)  // compatibility ideographs
                || (c >= 0x3040 && c <= 0x30FF)  // hiragana / katakana
                || (c >= 0xAC00 && c <= 0xD7AF)  // hangul syllables
                || (c >= 0xFF00 && c <= 0xFFEF); // fullwidth forms
    }

    /**
     * True when the estimated size reaches the threshold. A threshold of
     * {@link #OFF} (0) or below never compresses.
     */
    public static boolean shouldCompress(int tokens, int thresholdTokens) {
        return thresholdTokens > 0 && tokens >= thresholdTokens;
    }

    /**
     * Splits history for compression: the last {@code keepRecent} messages
     * stay verbatim, everything older goes to the summarizer. The boundary
     * is nudged back so the kept part never starts with an orphan
     * {@code tool} result whose assistant tool-call turn was summarized away.
     */
    public static Split splitForCompression(List<Msg> messages, int keepRecent) {
        Split split = new Split();
        if (messages == null || messages.isEmpty()) return split;
        int keep = Math.max(0, Math.min(keepRecent, messages.size()));
        int boundary = messages.size() - keep;
        while (boundary > 0 && boundary < messages.size()
                && "tool".equals(messages.get(boundary).role)) {
            boundary--;
        }
        split.toSummarize = new ArrayList<>(messages.subList(0, boundary));
        split.keep = new ArrayList<>(messages.subList(boundary, messages.size()));
        return split;
    }

    /**
     * Prompt asking the model to fold {@code oldMessages} (and the previous
     * summary, when present) into one updated summary. Send it as a user
     * message (see {@link #buildSummaryMessages}); the reply becomes the new
     * summary via {@link #mergeSummary} or replaces it outright.
     */
    public static String buildSummaryPrompt(List<Msg> oldMessages,
                                            String oldSummary) {
        StringBuilder sb = new StringBuilder();
        sb.append("请把下面这段对话历史压缩成一份简洁但信息完整的摘要，"
                + "供后续对话继续使用。要求：\n"
                + "1. 保留关键事实：用户需求、已确认的决定、涉及的文件路径/应用名、"
                + "待发送列表与传输状态、模式（权限/传输）设置、未解决的问题；\n"
                + "2. 工具调用只保留结论，不要抄录大段工具输出或日志原文；\n"
                + "3. 用中文，分条列出，不要寒暄，不要提及“摘要”之外的元信息。\n");
        if (oldSummary != null && !oldSummary.trim().isEmpty()) {
            sb.append("\n已有的旧摘要（请合并更新，不要丢失其中仍有效的信息）：\n")
                    .append(oldSummary.trim()).append('\n');
        }
        sb.append("\n待压缩的对话历史：\n");
        if (oldMessages != null) {
            for (Msg m : oldMessages) {
                if (m == null) continue;
                sb.append('[').append(m.role).append("] ")
                        .append(m.content).append('\n');
            }
        }
        return sb.toString();
    }

    /** System+user messages ready to send for a compression round. */
    public static List<AiClient.Msg> buildSummaryMessages(
            List<Msg> oldMessages, String oldSummary) {
        List<AiClient.Msg> out = new ArrayList<>();
        out.add(new AiClient.Msg("system",
                "你负责压缩对话历史，只输出摘要正文。"));
        out.add(new AiClient.Msg("user",
                buildSummaryPrompt(oldMessages, oldSummary)));
        return out;
    }

    /**
     * Combines the previous summary with a newly produced one. When the new
     * summary already contains the old (the usual case when
     * {@link #buildSummaryPrompt} fed the old summary in), it wins as-is;
     * otherwise the two are concatenated so nothing is silently lost.
     */
    public static String mergeSummary(String oldSummary, String newSummary) {
        String oldS = oldSummary == null ? "" : oldSummary.trim();
        String newS = newSummary == null ? "" : newSummary.trim();
        if (oldS.isEmpty()) return newS;
        if (newS.isEmpty()) return oldS;
        if (newS.contains(oldS)) return newS;
        if (oldS.contains(newS)) return oldS;
        return oldS + "\n" + newS;
    }
}
