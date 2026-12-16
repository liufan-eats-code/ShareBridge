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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OpenAI-compatible chat client (POST {base}/chat/completions, Bearer auth).
 *
 * The request/response shaping is pure Java (including a small JSON reader,
 * since host tests run against the android.jar stubs where org.json throws),
 * so AiClientTest can cover it with mock payloads and no network. The API key
 * is only ever placed in the Authorization header; it is never logged.
 */
public final class AiClient {
    private AiClient() {}

    public static final String DEFAULT_BASE = "https://api.openai.com/v1";
    public static final String DEFAULT_MODEL = "gpt-4o-mini";
    public static final double DEFAULT_TEMPERATURE = 0.7;

    public static final class Config {
        public String baseUrl = DEFAULT_BASE;
        public String apiKey = "";
        public String model = DEFAULT_MODEL;
        public double temperature = DEFAULT_TEMPERATURE;

        public boolean ready() {
            return baseUrl != null && !baseUrl.trim().isEmpty()
                    && apiKey != null && !apiKey.trim().isEmpty()
                    && model != null && !model.trim().isEmpty();
        }

        /** Normalized endpoint; tolerates a trailing slash or a full path. */
        public String endpoint() {
            return endpointFor(baseUrl);
        }
    }

    public static String endpointFor(String baseUrl) {
        String b = baseUrl == null ? "" : baseUrl.trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        if (b.endsWith("/chat/completions")) return b;
        if (b.endsWith("/models")) {
            b = b.substring(0, b.length() - "/models".length());
            while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        }
        return b + "/chat/completions";
    }

    /**
     * GET {base}/models endpoint. Tolerates trailing slashes and a Base URL
     * pasted as the full chat endpoint; never yields //models or /v1/v1/models
     * for the usual ".../v1" base.
     */
    public static String modelsEndpointFor(String baseUrl) {
        String b = baseUrl == null ? "" : baseUrl.trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        if (b.endsWith("/chat/completions")) {
            b = b.substring(0, b.length() - "/chat/completions".length());
            while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        }
        if (b.endsWith("/models")) return b;
        return b + "/models";
    }

    /**
     * Fetches the provider's model ids via GET {base}/models. The key is sent
     * only as the Bearer header and only when present, so keyless local
     * gateways can still list models. 15s connect/read timeouts.
     */
    public static List<String> fetchModels(Config cfg) throws AiException {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(modelsEndpointFor(cfg.baseUrl));
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(15000);
            conn.setRequestProperty("Accept", "application/json");
            String key = cfg.apiKey == null ? "" : cfg.apiKey.trim();
            if (!key.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + key);
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                String err = readAll(conn.getErrorStream(), 8192);
                throw new AiException(modelsHttpErrorText(code, err, key.isEmpty()), code);
            }
            return parseModels(readAll(conn.getInputStream(), 4 * 1024 * 1024));
        } catch (AiException e) {
            throw e;
        } catch (IOException e) {
            throw new AiException("网络错误：" + friendlyIo(e), 0);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** Human text for a /models failure, with the manual-entry way out. */
    public static String modelsHttpErrorText(int code, String body, boolean keyless) {
        String detail = extractErrorMessage(body);
        String head;
        switch (code) {
            case 401:
                head = keyless
                        ? "鉴权失败（401），该接口需要 API Key，先填写 Key 再拉取"
                        : "鉴权失败（401），检查 API Key";
                break;
            case 403: head = "无权访问（403），检查 Key 权限"; break;
            case 404:
            case 405:
                head = "该接口不支持拉取模型列表（" + code
                        + "），检查 Base URL，或手动填写模型名";
                break;
            case 429: head = "请求过频或额度不足（429）"; break;
            default:
                head = code >= 500 ? "服务商错误（" + code + "）"
                        : "拉取失败（" + code + "）";
        }
        return detail.isEmpty() ? head : head + "：" + detail;
    }

    /**
     * OpenAI-style {"data":[{"id":"..."}]} -> model ids, order preserved,
     * duplicates and entries without a usable id dropped. A top-level
     * "models" array (some gateways) is accepted too. Empty data yields an
     * empty list; a non-JSON body is an error.
     */
    public static List<String> parseModels(String body) throws AiException {
        List<String> out = new ArrayList<>();
        if (body == null || body.trim().isEmpty()) return out;
        Object root;
        try {
            root = Json.parse(body);
        } catch (Exception e) {
            throw new AiException("接口返回不是合法 JSON，无法拉取模型列表："
                    + truncate(body.trim(), 200), 0);
        }
        Object data = dig(root, "data");
        if (!(data instanceof List)) data = dig(root, "models");
        if (data instanceof List) {
            for (Object item : (List<?>) data) {
                String id = null;
                if (item instanceof Map) {
                    Object v = ((Map<?, ?>) item).get("id");
                    if (!(v instanceof String)) v = ((Map<?, ?>) item).get("name");
                    if (v instanceof String) id = (String) v;
                } else if (item instanceof String) {
                    id = (String) item;
                }
                if (id != null) {
                    id = id.trim();
                    if (!id.isEmpty() && !out.contains(id)) out.add(id);
                }
            }
            return out;
        }
        // extractErrorMessage falls back to the raw body; only surface it
        // when the payload actually carries an error/message field.
        boolean hasError = dig(root, "error") != null
                || dig(root, "message") instanceof String;
        String err = hasError ? extractErrorMessage(body) : "";
        throw new AiException(err.isEmpty()
                ? "接口返回中没有模型列表（缺少 data 字段），可手动填写模型名"
                : err, 0);
    }

    /** Case-insensitive substring filter for the model picker search box. */
    public static List<String> filterModels(List<String> models, String query) {
        List<String> out = new ArrayList<>();
        String q = query == null ? "" : query.trim().toLowerCase(java.util.Locale.ROOT);
        for (String m : models) {
            if (q.isEmpty() || m.toLowerCase(java.util.Locale.ROOT).contains(q)) {
                out.add(m);
            }
        }
        return out;
    }

    /** One chat turn; role is "system", "user" or "assistant". */
    public static final class Msg {
        public final String role;
        public final String content;
        public Msg(String role, String content) {
            this.role = role;
            this.content = content == null ? "" : content;
        }
    }

    public interface DeltaListener {
        /** Called on the network thread with each streamed text chunk. */
        void onDelta(String chunk);
    }

    public static final class AiException extends Exception {
        public final int httpCode;
        public AiException(String msg, int httpCode) {
            super(msg);
            this.httpCode = httpCode;
        }
    }

    // ------------------------------------------------------------- requests

    public static String buildRequestJson(Config cfg, List<Msg> messages, boolean stream) {
        return buildRequestJson(cfg, messages, stream, true);
    }

    public static String buildRequestJson(Config cfg, List<Msg> messages,
                                          boolean stream, boolean includeTemperature) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"model\":").append(jsonString(cfg.model.trim()));
        if (includeTemperature) {
            sb.append(",\"temperature\":").append(formatTemp(cfg.temperature));
        }
        sb.append(",\"stream\":").append(stream);
        sb.append(",\"messages\":[");
        for (int i = 0; i < messages.size(); i++) {
            if (i > 0) sb.append(',');
            Msg m = messages.get(i);
            sb.append("{\"role\":").append(jsonString(m.role));
            sb.append(",\"content\":").append(jsonString(m.content));
            sb.append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    public static String formatTemp(double t) {
        if (t < 0) t = 0;
        if (t > 2) t = 2;
        // Locale-independent, no trailing zeros beyond one decimal need.
        String s = String.format(java.util.Locale.US, "%.2f", t);
        while (s.endsWith("0")) s = s.substring(0, s.length() - 1);
        if (s.endsWith(".")) s = s + "0";
        return s;
    }

    public static String jsonString(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        sb.append('"');
        return sb.toString();
    }

    /**
     * Sends the conversation and returns the full reply text. When the server
     * honours streaming, deltas are reported as they arrive; a server that
     * answers with a plain JSON body instead is handled transparently.
     */
    /**
     * Sends the conversation and returns the full reply text. Retry ladder for
     * picky gateways/reasoning models: stream+temperature, then (on a 400
     * naming an optional parameter, or a stream that yields no content)
     * stream without temperature, then a plain non-streamed request.
     */
    public static String chat(Config cfg, List<Msg> messages, DeltaListener listener)
            throws AiException {
        AiException last = null;
        boolean[][] attempts = {{true, true}, {true, false}, {false, false}};
        for (int i = 0; i < attempts.length; i++) {
            boolean stream = attempts[i][0];
            boolean temp = attempts[i][1];
            try {
                String reply = chatOnce(cfg, messages, listener, stream, temp);
                if (reply != null && !reply.trim().isEmpty()) return reply;
                last = new AiException("接口返回了空回复（模型可能只输出了推理内容，"
                        + "或该网关的流式格式不兼容）", 0);
                // Empty content: fall through to the next, plainer attempt.
            } catch (AiException e) {
                last = e;
                boolean retryable = (e.httpCode == 400
                        && shouldRetryWithoutParams(e.getMessage()))
                        || (stream && e.httpCode == 0
                            && e.getMessage() != null
                            && e.getMessage().contains("空回复"));
                if (!retryable || i == attempts.length - 1) throw e;
            }
        }
        throw last != null ? last : new AiException("接口返回了空回复", 0);
    }

    /** True when a 400 blames an optional parameter we can simply drop. */
    public static boolean shouldRetryWithoutParams(String errorText) {
        if (errorText == null) return false;
        String t = errorText.toLowerCase(java.util.Locale.ROOT);
        return t.contains("temperature") || t.contains("stream")
                || t.contains("max_tokens") || t.contains("unsupported")
                || t.contains("not supported") || t.contains("invalid parameter")
                || t.contains("unrecognized") || t.contains("unknown parameter");
    }

    private static String chatOnce(Config cfg, List<Msg> messages,
                                   DeltaListener listener,
                                   boolean stream, boolean includeTemperature)
            throws AiException {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(cfg.endpoint());
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(90000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Accept", "text/event-stream, application/json");
            String key = cfg.apiKey == null ? "" : cfg.apiKey.trim();
            if (!key.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + key);
            }
            byte[] body = buildRequestJson(cfg, messages, stream, includeTemperature)
                    .getBytes(StandardCharsets.UTF_8);
            OutputStream out = conn.getOutputStream();
            out.write(body);
            out.close();

            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                String err = readAll(conn.getErrorStream(), 8192);
                throw new AiException(httpErrorText(code, err), code);
            }
            InputStream in = conn.getInputStream();
            if (stream) {
                return readStreamOrJson(in, listener);
            }
            String text = readAll(in, 2 * 1024 * 1024);
            String reply = parseReply(text);
            if (listener != null && !reply.isEmpty()) listener.onDelta(reply);
            return reply;
        } catch (AiException e) {
            throw e;
        } catch (IOException e) {
            throw new AiException("网络错误：" + friendlyIo(e), 0);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    static String friendlyIo(IOException e) {
        String m = e.getMessage();
        if (e instanceof java.net.SocketTimeoutException) return "请求超时，检查网络或接口地址";
        if (e instanceof java.net.UnknownHostException) return "无法解析接口域名，检查 Base URL 与网络";
        if (e instanceof javax.net.ssl.SSLException) return "TLS 握手失败，检查接口地址与证书";
        return m == null ? e.getClass().getSimpleName() : m;
    }

    /** Human text for an HTTP failure; surfaces the provider's error message. */
    public static String httpErrorText(int code, String body) {
        String detail = extractErrorMessage(body);
        String head;
        switch (code) {
            case 401: head = "鉴权失败（401），检查 API Key"; break;
            case 403: head = "无权访问（403），检查 Key 权限或模型开通情况"; break;
            case 404: head = "接口不存在（404），检查 Base URL 与模型名"; break;
            case 429: head = "请求过频或额度不足（429）"; break;
            default:
                head = code >= 500 ? "服务商错误（" + code + "）" : "请求失败（" + code + "）";
        }
        return detail.isEmpty() ? head : head + "：" + detail;
    }

    public static String extractErrorMessage(String body) {
        if (body == null || body.trim().isEmpty()) return "";
        try {
            Object root = Json.parse(body);
            Object err = dig(root, "error");
            if (err instanceof Map) {
                Object msg = ((Map<?, ?>) err).get("message");
                if (msg != null) return truncate(String.valueOf(msg), 300);
            }
            if (err instanceof String) return truncate((String) err, 300);
            Object msg = dig(root, "message");
            if (msg instanceof String) return truncate((String) msg, 300);
        } catch (Exception ignored) { }
        return truncate(body.trim(), 300);
    }

    /**
     * Reads a streamed response line by line. Some gateways ignore
     * stream=true and answer with one JSON body, and reasoning models emit
     * reasoning_content deltas long before any content; both are handled:
     * a first non-SSE line switches to whole-body JSON parsing, and
     * reasoning deltas are reported as progress (empty chunk) so the UI can
     * show the model is thinking instead of hanging silently.
     */
    private static String readStreamOrJson(InputStream in, DeltaListener listener)
            throws IOException, AiException {
        StringBuilder full = new StringBuilder();
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8));
        String line;
        boolean sawSse = false;
        StringBuilder plain = new StringBuilder();
        while ((line = reader.readLine()) != null) {
            String t = line.trim();
            if (!sawSse && !t.isEmpty() && !t.startsWith("data:")
                    && !t.startsWith(":") && !t.startsWith("event:")
                    && !t.startsWith("id:") && !t.startsWith("retry:")) {
                plain.append(line).append('\n');
                continue;
            }
            if (t.startsWith("data:")) {
                // A gateway that emits leading non-SSE text and then switches
                // to SSE: the stray prefix is not a JSON body, so drop it and
                // keep parsing, otherwise every SSE line below is discarded
                // and the reply comes back empty.
                sawSse = true;
                plain.setLength(0);
            }
            if (plain.length() > 0) continue;
            StreamDelta d = parseStreamDelta(line);
            if (d == null) continue;
            if (d.error != null) throw new AiException(d.error, 0);
            if (d.reasoning && listener != null) listener.onDelta("");
            if (!d.content.isEmpty()) {
                full.append(d.content);
                if (listener != null) listener.onDelta(d.content);
            }
        }
        if (!sawSse && plain.length() > 0) {
            String reply = parseReply(plain.toString());
            if (listener != null && !reply.isEmpty()) listener.onDelta(reply);
            return reply;
        }
        return full.toString();
    }

    /** Host-test hook for the stream reader; same path the app uses. */
    public static String readStreamForTest(InputStream in, DeltaListener listener)
            throws IOException, AiException {
        return readStreamOrJson(in, listener);
    }

    /** Parsed SSE delta: content text, reasoning-only flag, or an error. */
    public static final class StreamDelta {
        public String content = "";
        public boolean reasoning;
        public String error;
    }

    public static StreamDelta parseStreamDelta(String line) {
        if (line == null) return null;
        String s = line.trim();
        if (s.isEmpty() || s.startsWith(":") || s.startsWith("event:")
                || s.startsWith("id:") || s.startsWith("retry:")) {
            return null;
        }
        if (!s.startsWith("data:")) return null;
        s = s.substring(5).trim();
        if (s.isEmpty() || "[DONE]".equals(s)) return null;
        StreamDelta out = new StreamDelta();
        try {
            Object root = Json.parse(s);
            Object err = dig(root, "error");
            if (err != null) {
                String msg = extractErrorMessage(s);
                out.error = msg.isEmpty() ? "接口返回错误" : msg;
                return out;
            }
            Object choices = dig(root, "choices");
            if (!(choices instanceof List) || ((List<?>) choices).isEmpty()) return null;
            Object first = ((List<?>) choices).get(0);
            Object delta = dig(first, "delta");
            if (delta instanceof String) {
                out.content = (String) delta;
                return out;
            }
            String content = contentText(dig(delta, "content"));
            if (content == null) {
                Object message = dig(first, "message");
                content = contentText(dig(message, "content"));
            }
            if (content == null) content = contentText(dig(first, "text"));
            if (content != null) {
                out.content = content;
                return out;
            }
            Object reasoning = dig(delta, "reasoning_content");
            if (reasoning == null) reasoning = dig(delta, "reasoning");
            if (reasoning instanceof String && !((String) reasoning).isEmpty()) {
                out.reasoning = true;
                return out;
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    /** content may be a string or an array of {type:"text",text:"..."} parts. */
    public static String contentText(Object content) {
        if (content instanceof String) return (String) content;
        if (content instanceof List) {
            StringBuilder sb = new StringBuilder();
            for (Object part : (List<?>) content) {
                if (part instanceof String) {
                    sb.append((String) part);
                } else if (part instanceof Map) {
                    Object text = ((Map<?, ?>) part).get("text");
                    if (text instanceof String) sb.append((String) text);
                }
            }
            return sb.length() == 0 ? null : sb.toString();
        }
        return null;
    }

    /**
     * One SSE line -> text delta, or null when the line carries no content
     * (blank lines, comments, [DONE], role-only first chunks).
     */
    public static String parseStreamLine(String line) {
        StreamDelta d = parseStreamDelta(line);
        if (d == null || d.error != null || d.content.isEmpty()) return null;
        return d.content;
    }

    /** Non-streamed chat/completions body -> assistant text. */
    public static String parseReply(String body) throws AiException {
        if (body == null || body.trim().isEmpty()) {
            throw new AiException("接口返回为空", 0);
        }
        Object root;
        try {
            root = Json.parse(body);
        } catch (Exception e) {
            throw new AiException("接口返回不是合法 JSON：" + truncate(body.trim(), 200), 0);
        }
        Object choices = dig(root, "choices");
        if (choices instanceof List && !((List<?>) choices).isEmpty()) {
            Object first = ((List<?>) choices).get(0);
            Object message = dig(first, "message");
            String content = contentText(dig(message, "content"));
            if (content != null && !content.isEmpty()) return content;
            String text = contentText(dig(first, "text"));
            if (text != null && !text.isEmpty()) return text;
            Object reasoning = dig(message, "reasoning_content");
            if (reasoning instanceof String && !((String) reasoning).trim().isEmpty()) {
                throw new AiException("接口返回了空回复（模型只输出了推理内容，"
                        + "可换个模型或重试）", 0);
            }
        }
        String err = extractErrorMessage(body);
        throw new AiException(err.isEmpty() ? "接口返回中没有回复内容" : err, 0);
    }

    static Object dig(Object node, String key) {
        if (node instanceof Map) return ((Map<?, ?>) node).get(key);
        return null;
    }

    static String readAll(InputStream in, int cap) throws IOException {
        if (in == null) return "";
        StringBuilder sb = new StringBuilder();
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8));
        char[] buf = new char[4096];
        int n;
        while ((n = reader.read(buf)) > 0) {
            sb.append(buf, 0, n);
            if (sb.length() >= cap) break;
        }
        reader.close();
        return sb.toString();
    }

    public static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    // ------------------------------------------------------- structured picks

    /** AI file-finding answer: candidate indices into the list we sent. */
    public static final class Picks {
        public final List<Integer> indices = new ArrayList<>();
        public String note = "";
    }

    /**
     * Parses {"picks":[1,3],"note":"..."} from a reply that may be wrapped in
     * markdown fences or prose. Out-of-range and duplicate indices are dropped.
     */
    public static Picks parsePicks(String reply, int candidateCount) {
        Picks out = new Picks();
        if (reply == null) return out;
        String json = extractJsonObject(reply);
        if (json == null) {
            out.note = reply.trim();
            return out;
        }
        try {
            Object root = Json.parse(json);
            Object picks = dig(root, "picks");
            if (picks instanceof List) {
                for (Object o : (List<?>) picks) {
                    int idx = toIndex(o);
                    if (idx >= 0 && idx < candidateCount
                            && !out.indices.contains(idx)) {
                        out.indices.add(idx);
                    }
                }
            }
            Object note = dig(root, "note");
            if (note instanceof String) out.note = (String) note;
        } catch (Exception e) {
            out.note = reply.trim();
        }
        return out;
    }

    static int toIndex(Object o) {
        if (o instanceof Number) return ((Number) o).intValue();
        if (o instanceof String) {
            try { return Integer.parseInt(((String) o).trim()); }
            catch (NumberFormatException e) { return -1; }
        }
        return -1;
    }

    /** First balanced {...} block in the text, or null. */
    public static String extractJsonObject(String text) {
        int start = text.indexOf('{');
        if (start < 0) return null;
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == '"') inString = false;
                continue;
            }
            if (c == '"') inString = true;
            else if (c == '{') depth++;
            else if (c == '}') {
                depth--;
                if (depth == 0) return text.substring(start, i + 1);
            }
        }
        return null;
    }

    // ------------------------------------------------------------ privacy

    /** Masked key for display: sk-…wxyz, never the full secret. */
    public static String maskKey(String key) {
        if (key == null || key.trim().isEmpty()) return "未填写";
        String k = key.trim();
        if (k.length() <= 8) return "••••";
        return k.substring(0, 3) + "…" + k.substring(k.length() - 4);
    }

    /**
     * Truncates log text for sending to the AI and strips anything that looks
     * like a credential. AppLog already redacts at write time; this is the
     * second line of defence before text leaves the device.
     */
    public static String sanitizeForAi(String text, int maxChars) {
        if (text == null) return "";
        String s = text;
        s = s.replaceAll("(?i)(authorization\\s*[:=]\\s*bearer\\s+)\\S+", "$1***");
        s = s.replaceAll("(?i)(api[_-]?key\\s*[:=]\\s*)\\S+", "$1***");
        s = s.replaceAll("sk-[A-Za-z0-9_\\-]{8,}", "sk-***");
        s = s.replaceAll("(?i)(token\\s*[:=]\\s*)\\S+", "$1***");
        s = s.replaceAll("(?i)(passphrase\\s*[:=]\\s*)\\S+", "$1***");
        s = s.replaceAll("(?i)(password\\s*[:=]\\s*)\\S+", "$1***");
        if (s.length() > maxChars) {
            s = "…（前面已截断）\n" + s.substring(s.length() - maxChars);
        }
        return s;
    }

    // ------------------------------------------------------------- mini JSON

    /** Minimal JSON reader: objects, arrays, strings, numbers, literals. */
    static final class Json {
        private final String s;
        private int pos;

        private Json(String s) { this.s = s; }

        static Object parse(String text) {
            Json j = new Json(text);
            j.ws();
            Object v = j.value();
            j.ws();
            if (j.pos != j.s.length()) throw new IllegalArgumentException("trailing data");
            return v;
        }

        private void ws() {
            while (pos < s.length() && s.charAt(pos) <= ' ') pos++;
        }

        private Object value() {
            if (pos >= s.length()) throw new IllegalArgumentException("unexpected end");
            char c = s.charAt(pos);
            if (c == '{') return object();
            if (c == '[') return array();
            if (c == '"') return string();
            if (c == 't') { expect("true"); return Boolean.TRUE; }
            if (c == 'f') { expect("false"); return Boolean.FALSE; }
            if (c == 'n') { expect("null"); return null; }
            return number();
        }

        private void expect(String lit) {
            if (!s.startsWith(lit, pos)) throw new IllegalArgumentException("bad literal");
            pos += lit.length();
        }

        private Map<String, Object> object() {
            Map<String, Object> map = new LinkedHashMap<>();
            pos++; // {
            ws();
            if (pos < s.length() && s.charAt(pos) == '}') { pos++; return map; }
            while (true) {
                ws();
                String key = string();
                ws();
                if (pos >= s.length() || s.charAt(pos) != ':') {
                    throw new IllegalArgumentException("expected :");
                }
                pos++;
                ws();
                map.put(key, value());
                ws();
                if (pos >= s.length()) throw new IllegalArgumentException("unterminated object");
                char c = s.charAt(pos++);
                if (c == '}') return map;
                if (c != ',') throw new IllegalArgumentException("expected , or }");
            }
        }

        private List<Object> array() {
            List<Object> list = new ArrayList<>();
            pos++; // [
            ws();
            if (pos < s.length() && s.charAt(pos) == ']') { pos++; return list; }
            while (true) {
                ws();
                list.add(value());
                ws();
                if (pos >= s.length()) throw new IllegalArgumentException("unterminated array");
                char c = s.charAt(pos++);
                if (c == ']') return list;
                if (c != ',') throw new IllegalArgumentException("expected , or ]");
            }
        }

        private String string() {
            if (pos >= s.length() || s.charAt(pos) != '"') {
                throw new IllegalArgumentException("expected string");
            }
            pos++;
            StringBuilder sb = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c != '\\') { sb.append(c); continue; }
                if (pos >= s.length()) break;
                char e = s.charAt(pos++);
                switch (e) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u':
                        if (pos + 4 > s.length()) throw new IllegalArgumentException("bad \\u");
                        int code = Integer.parseInt(s.substring(pos, pos + 4), 16);
                        pos += 4;
                        // Combine a surrogate pair when present.
                        if (Character.isHighSurrogate((char) code)
                                && pos + 6 <= s.length()
                                && s.charAt(pos) == '\\' && s.charAt(pos + 1) == 'u') {
                            int low = Integer.parseInt(s.substring(pos + 2, pos + 6), 16);
                            if (Character.isLowSurrogate((char) low)) {
                                pos += 6;
                                sb.append((char) code).append((char) low);
                                break;
                            }
                        }
                        sb.append((char) code);
                        break;
                    default: throw new IllegalArgumentException("bad escape");
                }
            }
            throw new IllegalArgumentException("unterminated string");
        }

        private Number number() {
            int start = pos;
            while (pos < s.length() && "+-0123456789.eE".indexOf(s.charAt(pos)) >= 0) pos++;
            if (start == pos) throw new IllegalArgumentException("bad value");
            String num = s.substring(start, pos);
            try {
                if (num.indexOf('.') < 0 && num.indexOf('e') < 0 && num.indexOf('E') < 0) {
                    return Long.parseLong(num);
                }
                return Double.parseDouble(num);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("bad number " + num);
            }
        }
    }
}
