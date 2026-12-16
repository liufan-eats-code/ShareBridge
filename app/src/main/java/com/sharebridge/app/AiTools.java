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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * AI tool protocol: the tool catalogue sent to the model, the text fallback
 * for endpoints without native tool calling, and the pure permission /
 * danger gates the integration layer applies before executing anything.
 *
 * Pure Java (no Android, no I/O) so AiToolsTest covers it on the host.
 * Execution itself lives in the integration layer; nothing here touches
 * the filesystem or a shell.
 */
public final class AiTools {
    private AiTools() {}

    /** One tool invocation requested by the model. */
    public static final class Call {
        public String id;
        public String name;
        public String argsJson;

        public Call() {
            this("", "", "{}");
        }

        public Call(String id, String name, String argsJson) {
            this.id = id == null ? "" : id;
            this.name = name == null ? "" : name;
            this.argsJson = argsJson == null || argsJson.trim().isEmpty()
                    ? "{}" : argsJson;
        }
    }

    // ------------------------------------------------------------ catalogue

    private static final Set<String> READ_ONLY = new HashSet<>(Arrays.asList(
            "list_dir", "file_info", "pending_list", "transfer_status",
            "recent_log", "installed_apps"));

    private static final Set<String> ACTIONS = new HashSet<>(Arrays.asList(
            "add_to_pending", "remove_pending", "switch_mode", "start_share",
            "cancel_share", "run_shell"));

    public static boolean isReadOnly(String name) {
        return name != null && READ_ONLY.contains(name);
    }

    public static boolean isAction(String name) {
        return name != null && ACTIONS.contains(name);
    }

    public static boolean isKnown(String name) {
        return isReadOnly(name) || isAction(name);
    }

    /**
     * OpenAI {@code tools} array as a JSON string. Descriptions are Chinese
     * and state the permission constraint of each tool so the model does not
     * promise what the current privilege level cannot do; the hard gate is
     * {@link #gateError} plus user confirmation for actions.
     */
    public static String toolsJson() {
        StringBuilder sb = new StringBuilder("[");
        tool(sb, "list_dir",
                "列出某个目录下的条目（名称、类型、大小）。只读。"
                        + "普通权限只能看共享存储等可读范围，/data/data、/data/user、"
                        + "/data/app、/system、/proc、/dev 需要 ADB 或 Root；"
                        + "ADB 也看不了 /data/data 与 /data/user（应用内部数据），那需要 Root。",
                "{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\","
                        + "\"description\":\"要列出的目录绝对路径，如 /sdcard/Download\"}},"
                        + "\"required\":[\"path\"]}");
        tool(sb, "file_info",
                "查看单个文件或目录的信息（大小、修改时间、类型）。只读，权限约束同 list_dir。",
                "{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\","
                        + "\"description\":\"文件或目录的绝对路径\"}},"
                        + "\"required\":[\"path\"]}");
        tool(sb, "pending_list",
                "查看当前待发送列表（已加入、尚未开始传输的条目及其序号）。只读。",
                "{\"type\":\"object\",\"properties\":{}}");
        tool(sb, "transfer_status",
                "查看当前传输状态（是否在传、进度、速度、当前文件）。只读。",
                "{\"type\":\"object\",\"properties\":{}}");
        tool(sb, "recent_log",
                "查看最近的诊断日志（已脱敏）。只读。排查连接/传输失败时先看日志，不要臆测原因。",
                "{\"type\":\"object\",\"properties\":{\"lines\":{\"type\":\"integer\","
                        + "\"description\":\"要看的行数，默认 100，最大 500\"}}}");
        tool(sb, "installed_apps",
                "列出已安装应用，可按名称/包名关键字过滤。只读。query 为空时返回全部（可能较长）。",
                "{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\","
                        + "\"description\":\"过滤关键字（应用名或包名的一部分），可省略\"}}}");
        tool(sb, "add_to_pending",
                "把一个文件或文件夹加入待发送列表。动作类：执行前需要用户确认。"
                        + "权限约束同 list_dir，普通权限加不了应用内部数据等受限路径。",
                "{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\","
                        + "\"description\":\"要加入的文件或文件夹绝对路径\"}},"
                        + "\"required\":[\"path\"]}");
        tool(sb, "remove_pending",
                "从待发送列表移除一项。动作类：执行前需要用户确认。"
                        + "index 是 pending_list 返回的序号（从 0 开始），先确认序号再移除。",
                "{\"type\":\"object\",\"properties\":{\"index\":{\"type\":\"integer\","
                        + "\"description\":\"待发送列表中的序号，从 0 开始\"}},"
                        + "\"required\":[\"index\"]}");
        tool(sb, "switch_mode",
                "切换发送模式：权限档位和/或传输方式，至少给出一个。动作类：执行前需要用户确认。"
                        + "privilege 取 normal（普通）/adb（ADB）/root（Root），"
                        + "transport 取 lan（局域网）/direct（Direct 热点直连）。"
                        + "切到 adb/root 后仍需对应授权（无线调试配对/Shizuku/su）才能真正生效。",
                "{\"type\":\"object\",\"properties\":{"
                        + "\"privilege\":{\"type\":\"string\","
                        + "\"enum\":[\"normal\",\"adb\",\"root\"],"
                        + "\"description\":\"权限档位，可省略\"},"
                        + "\"transport\":{\"type\":\"string\","
                        + "\"enum\":[\"lan\",\"direct\"],"
                        + "\"description\":\"传输方式，可省略\"}}}");
        tool(sb, "start_share",
                "开始发送待发送列表中的内容。动作类：执行前需要用户确认。"
                        + "待发送列表为空时不要调用，先用 add_to_pending 加入。",
                "{\"type\":\"object\",\"properties\":{}}");
        tool(sb, "cancel_share",
                "取消正在进行的传输。动作类：执行前需要用户确认。没有传输在进行时不要调用。",
                "{\"type\":\"object\",\"properties\":{}}");
        tool(sb, "run_shell",
                "在设备上执行一条 shell 命令并返回输出。动作类：每条命令执行前都需要用户确认，"
                        + "危险命令（删除、格式化、重启、卸载等）会被额外拦截/警告。"
                        + "普通权限下不可用，需要 ADB（shell 身份）或 Root。"
                        + "优先用专用工具（list_dir 等），不要用 shell 代替；"
                        + "命令应尽量只读、短小，不要拼长管道。",
                "{\"type\":\"object\",\"properties\":{\"command\":{\"type\":\"string\","
                        + "\"description\":\"要执行的 shell 命令（单条）\"}},"
                        + "\"required\":[\"command\"]}");
        sb.append(']');
        return sb.toString();
    }

    private static void tool(StringBuilder sb, String name, String description,
                             String parametersJson) {
        if (sb.length() > 1) sb.append(',');
        sb.append("{\"type\":\"function\",\"function\":{\"name\":")
                .append(AiClient.jsonString(name))
                .append(",\"description\":").append(AiClient.jsonString(description))
                .append(",\"parameters\":").append(parametersJson)
                .append("}}");
    }

    /**
     * Serializes calls as an OpenAI assistant {@code tool_calls} array, for
     * {@link AiClient.Msg#toolCallsJson} when echoing the assistant turn back
     * to the model together with the tool results.
     */
    public static String toolCallsJson(List<Call> calls) {
        StringBuilder sb = new StringBuilder("[");
        if (calls != null) {
            for (int i = 0; i < calls.size(); i++) {
                Call c = calls.get(i);
                if (i > 0) sb.append(',');
                sb.append("{\"id\":").append(AiClient.jsonString(
                                c.id == null || c.id.isEmpty()
                                        ? "call_" + i : c.id))
                        .append(",\"type\":\"function\",\"function\":{\"name\":")
                        .append(AiClient.jsonString(c.name))
                        .append(",\"arguments\":")
                        .append(AiClient.jsonString(
                                c.argsJson == null ? "{}" : c.argsJson))
                        .append("}}");
            }
        }
        return sb.append(']').toString();
    }

    // ------------------------------------------------------------ arguments

    /** String argument from an args JSON object, or null when absent/bad. */
    public static String argString(String argsJson, String key) {
        Object v = argValue(argsJson, key);
        if (v instanceof String) return (String) v;
        if (v instanceof Number || v instanceof Boolean) return String.valueOf(v);
        return null;
    }

    /** Integer argument from an args JSON object, or {@code fallback}. */
    public static int argInt(String argsJson, String key, int fallback) {
        Object v = argValue(argsJson, key);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try {
                return Integer.parseInt(((String) v).trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static Object argValue(String argsJson, String key) {
        if (argsJson == null || key == null) return null;
        try {
            return AiClient.dig(AiClient.Json.parse(argsJson), key);
        } catch (Exception e) {
            return null;
        }
    }

    /** Minimal JSON writer for parsed values (Map/List/String/Number/Boolean). */
    static String writeJson(Object v) {
        StringBuilder sb = new StringBuilder();
        writeJson(sb, v);
        return sb.toString();
    }

    private static void writeJson(StringBuilder sb, Object v) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof String) {
            sb.append(AiClient.jsonString((String) v));
        } else if (v instanceof Number || v instanceof Boolean) {
            sb.append(v.toString());
        } else if (v instanceof Map) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
                if (!first) sb.append(',');
                first = false;
                sb.append(AiClient.jsonString(String.valueOf(e.getKey()))).append(':');
                writeJson(sb, e.getValue());
            }
            sb.append('}');
        } else if (v instanceof List) {
            sb.append('[');
            List<?> list = (List<?>) v;
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) sb.append(',');
                writeJson(sb, list.get(i));
            }
            sb.append(']');
        } else {
            sb.append(AiClient.jsonString(String.valueOf(v)));
        }
    }

    // ------------------------------------------------------------- describe

    /** Human-readable (Chinese) description for the confirmation card. */
    public static String describe(String name, String argsJson) {
        if (name == null) return "执行未知工具";
        String path = argString(argsJson, "path");
        switch (name) {
            case "list_dir":
                return "查看目录：" + orMissing(path, "未指定路径");
            case "file_info":
                return "查看文件信息：" + orMissing(path, "未指定路径");
            case "pending_list":
                return "查看待发送列表";
            case "transfer_status":
                return "查看传输状态";
            case "recent_log": {
                int lines = argInt(argsJson, "lines", 100);
                return "查看最近 " + lines + " 行诊断日志";
            }
            case "installed_apps": {
                String q = argString(argsJson, "query");
                return q == null || q.trim().isEmpty()
                        ? "查看已安装应用列表"
                        : "查看已安装应用（搜索“" + q.trim() + "”）";
            }
            case "add_to_pending":
                return "把 " + orMissing(path, "未指定路径") + " 加入待发送列表";
            case "remove_pending": {
                int index = argInt(argsJson, "index", -1);
                return index >= 0
                        ? "移除待发送列表第 " + (index + 1) + " 项（序号 " + index + "）"
                        : "移除待发送列表中的一项（未指定序号）";
            }
            case "switch_mode": {
                String privilege = argString(argsJson, "privilege");
                String transport = argString(argsJson, "transport");
                List<String> parts = new ArrayList<>();
                if (privilege != null && !privilege.trim().isEmpty()) {
                    parts.add("权限档位改为" + privilegeLabel(privilege.trim()));
                }
                if (transport != null && !transport.trim().isEmpty()) {
                    parts.add("传输方式改为" + transportLabel(transport.trim()));
                }
                return parts.isEmpty()
                        ? "切换模式（未指定要改什么）"
                        : "切换模式：" + join(parts, "，");
            }
            case "start_share":
                return "开始发送待发送列表中的内容";
            case "cancel_share":
                return "取消正在进行的传输";
            case "run_shell": {
                String cmd = argString(argsJson, "command");
                String text = "执行命令：" + orMissing(cmd, "未指定命令");
                return isDangerousCommand(cmd) ? "⚠ 危险命令，" + text : text;
            }
            default:
                return "执行未知工具 " + name;
        }
    }

    private static String orMissing(String v, String missing) {
        return v == null || v.trim().isEmpty() ? "（" + missing + "）" : v.trim();
    }

    private static String join(List<String> parts, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(parts.get(i));
        }
        return sb.toString();
    }

    private static String privilegeLabel(String v) {
        switch (v.toLowerCase(java.util.Locale.ROOT)) {
            case "normal": return "普通";
            case "adb": return "ADB";
            case "root": return "Root";
            default: return v;
        }
    }

    private static String transportLabel(String v) {
        switch (v.toLowerCase(java.util.Locale.ROOT)) {
            case "lan": return "LAN 局域网";
            case "direct": return "Direct 热点直连";
            default: return v;
        }
    }

    // --------------------------------------------------------- danger check

    private static final Pattern[] DANGEROUS = {
            // rm -rf / rm -fr (any target), rm -r of a root-ish path.
            Pattern.compile("(?i)\\brm\\s+(?:-\\S+\\s+)*-[a-z]*r[a-z]*f[a-z]*(\\s|$)"),
            Pattern.compile("(?i)\\brm\\s+(?:-\\S+\\s+)*-[a-z]*f[a-z]*r[a-z]*(\\s|$)"),
            Pattern.compile("(?i)\\brm\\s+(?:-\\S+\\s+)*-[a-z]*r[a-z]*\\s+"
                    + "(/\\*|/(\\s|$|;|&|\\|)"
                    + "|/(data|system|vendor|proc|dev|sdcard|storage)(/\\*|\\s|$|;|&|\\|))"),
            Pattern.compile("(?i)\\bmkfs(\\.\\w+)?\\b"),
            Pattern.compile("(?i)(^|[;&|]\\s*)format\\b"),
            Pattern.compile("(?i)\\bfastboot\\b[^;&|]*\\b(flash|erase|format)\\b"),
            Pattern.compile("(?i)\\bdd\\b[^;&|]*\\bof\\s*=\\s*/dev/"),
            // Redirect into a device node, but /dev/null is fine.
            Pattern.compile(">\\s*/dev/(?!null(\\s|$|;|&|\\|))"),
            Pattern.compile("(?i)\\b(reboot|shutdown|poweroff|halt)\\b"),
            Pattern.compile("(?i)\\bpm\\s+uninstall\\b"),
            Pattern.compile("(?i)\\bsettings\\s+put\\b"),
            Pattern.compile("(?i)\\bchmod\\s+(-\\S+\\s+)*777\\s+/"),
            Pattern.compile("(?i)\\bwipe(_data|_cache|_system)?\\b"),
            Pattern.compile(":\\s*\\(\\s*\\)\\s*\\{"), // fork bomb
    };

    /**
     * True when a shell command matches a destructive pattern (recursive
     * delete, mkfs/format/wipe, dd or redirect into /dev, reboot/shutdown,
     * pm uninstall, settings put, chmod 777 on an absolute path, ...).
     * This is a warning/block heuristic for the confirmation card, not a
     * sandbox: every run_shell still needs user confirmation.
     */
    public static boolean isDangerousCommand(String cmd) {
        if (cmd == null || cmd.trim().isEmpty()) return false;
        for (Pattern p : DANGEROUS) {
            if (p.matcher(cmd).find()) return true;
        }
        return false;
    }

    // ----------------------------------------------------------- permission

    private static final String[] LEVEL0_BLOCKED = {
            "/data/data", "/data/user", "/data/app", "/system", "/proc", "/dev"};
    private static final String[] LEVEL1_BLOCKED = {"/data/data", "/data/user"};

    /**
     * Permission gate, pure logic. {@code level} is the effective privilege
     * level (0 normal, 1 ADB/shell, 2 Root, see PrivilegeMode). Returns a
     * Chinese error message when the call must not run at this level, or
     * null when it may proceed (action tools still need user confirmation;
     * that is the integration layer's job, not this gate's).
     *
     * <p>{@code path} is only consulted for list_dir / file_info /
     * add_to_pending and may be null for the other tools. The path is
     * normalized lexically first, so {@code /sdcard/../data/data/x} cannot
     * slip past the prefix check.
     */
    public static String gateError(String name, int level, String path) {
        if (!isKnown(name)) return "未知工具：" + name;
        if ("run_shell".equals(name)) {
            return level <= 0
                    ? "普通权限下不能执行 shell 命令，需要先切换到 ADB 或 Root 模式"
                    : null;
        }
        if ("list_dir".equals(name) || "file_info".equals(name)
                || "add_to_pending".equals(name)) {
            if (path == null || path.trim().isEmpty()) return "缺少 path 参数";
            if (level >= 2) return null;
            String normalized = normalizePath(path);
            String[] blocked = level <= 0 ? LEVEL0_BLOCKED : LEVEL1_BLOCKED;
            for (String prefix : blocked) {
                if (normalized.equals(prefix)
                        || normalized.startsWith(prefix + "/")) {
                    return level <= 0
                            ? "普通权限访问不了 " + prefix
                                    + " 下的内容，需要先切换到 ADB 或 Root 模式"
                            : "ADB（shell）访问不了 " + prefix
                                    + " 下的应用内部数据，需要 Root 模式";
                }
            }
        }
        return null;
    }

    /**
     * Lexical path normalization for the gate: percent-decodes %2e/%2f/%5c,
     * collapses duplicate slashes and resolves "." / ".." segments without
     * touching the filesystem (no symlink resolution — the executor's real
     * permission check is the second line of defence).
     */
    public static String normalizePath(String path) {
        String p = path == null ? "" : path.trim();
        p = p.replaceAll("(?i)%2e", ".")
                .replaceAll("(?i)%2f", "/")
                .replaceAll("(?i)%5c", "/")
                .replace('\\', '/');
        boolean absolute = p.startsWith("/");
        List<String> parts = new ArrayList<>();
        for (String seg : p.split("/")) {
            if (seg.isEmpty() || ".".equals(seg)) continue;
            if ("..".equals(seg)) {
                if (!parts.isEmpty()
                        && !"..".equals(parts.get(parts.size() - 1))) {
                    parts.remove(parts.size() - 1);
                } else if (!absolute) {
                    parts.add(seg);
                }
                continue;
            }
            parts.add(seg);
        }
        String joined = join(parts, "/");
        return absolute ? "/" + joined : joined;
    }

    // --------------------------------------------------------- text fallback

    /**
     * Instruction injected into the system prompt when the endpoint does not
     * support native tool calling: the model emits one fenced {@code tool}
     * block per call, which {@link #parseTextCalls} picks up.
     */
    public static String fallbackInstruction() {
        return "你可以使用工具来查看设备状态和执行操作。需要调用工具时，只输出一个"
                + "如下格式的代码块（一次只调用一个工具），不要在代码块外加解释：\n"
                + "```tool\n"
                + "{\"tool\":\"工具名\",\"args\":{参数}}\n"
                + "```\n"
                + "可用工具（只读）：list_dir{path} 列目录、file_info{path} 查看文件信息、"
                + "pending_list{} 查看待发送列表、transfer_status{} 查看传输状态、"
                + "recent_log{lines} 查看诊断日志、installed_apps{query} 查看已安装应用。\n"
                + "可用工具（动作，执行前会请用户确认）：add_to_pending{path} 加入待发送列表、"
                + "remove_pending{index} 移除待发送项（序号从 0 开始）、"
                + "switch_mode{privilege,transport} 切换模式"
                + "（privilege: normal/adb/root，transport: lan/direct）、"
                + "start_share{} 开始发送、cancel_share{} 取消传输、"
                + "run_shell{command} 执行 shell 命令（仅 ADB/Root，普通权限不可用）。\n"
                + "调用后等待工具结果返回再继续，不要编造工具结果；"
                + "不需要工具时直接用普通文本回答，不要输出 tool 代码块。";
    }

    /**
     * Parses tool calls out of a plain-text reply (the fallback protocol):
     * a fenced {@code ```tool {...}```} block, or a bare
     * {@code {"tool":"name","args":{...}}} object / array of such objects,
     * possibly embedded in prose. Only known tool names are accepted;
     * anything unparseable yields an empty list, never an exception.
     * {@code args} may also be spelled {@code arguments}/{@code parameters}
     * and may be a JSON string instead of an object.
     */
    public static List<Call> parseTextCalls(String reply) {
        List<Call> out = new ArrayList<>();
        if (reply == null || reply.trim().isEmpty()) return out;

        // Fenced blocks first: when the model used the fence, the same JSON
        // also appears in the raw text and must not be counted twice.
        int from = 0;
        while (true) {
            int open = reply.indexOf("```", from);
            if (open < 0) break;
            int close = reply.indexOf("```", open + 3);
            if (close < 0) break;
            String block = reply.substring(open + 3, close);
            // Drop the info string (e.g. "tool" / "json") on the first line.
            int nl = block.indexOf('\n');
            String body = nl >= 0 ? block.substring(nl + 1) : block;
            collectCalls(body.trim(), out);
            from = close + 3;
        }
        if (!out.isEmpty()) return out;

        // Bare JSON object/array embedded in prose: try each balanced
        // {...} / [...] span until one yields known tool calls.
        for (int i = 0; i < reply.length(); i++) {
            char c = reply.charAt(i);
            if (c != '{' && c != '[') continue;
            String span = balancedSpan(reply, i);
            if (span == null) continue;
            int before = out.size();
            collectCalls(span, out);
            if (out.size() > before) i += span.length() - 1;
        }
        return out;
    }

    /** Parses one JSON text and appends any known tool calls it carries. */
    private static void collectCalls(String json, List<Call> out) {
        if (json == null || json.isEmpty()) return;
        Object root;
        try {
            root = AiClient.Json.parse(json);
        } catch (Exception e) {
            return;
        }
        if (root instanceof List) {
            for (Object item : (List<?>) root) collectOne(item, out);
        } else {
            collectOne(root, out);
        }
    }

    private static void collectOne(Object node, List<Call> out) {
        if (!(node instanceof Map)) return;
        Map<?, ?> map = (Map<?, ?>) node;
        Object nameObj = map.get("tool");
        if (!(nameObj instanceof String)) nameObj = map.get("name");
        if (!(nameObj instanceof String)) return;
        String name = ((String) nameObj).trim();
        if (!isKnown(name)) return;

        Object args = map.get("args");
        if (args == null) args = map.get("arguments");
        if (args == null) args = map.get("parameters");
        String argsJson;
        if (args == null) {
            argsJson = "{}";
        } else if (args instanceof String) {
            String s = ((String) args).trim();
            argsJson = isJsonObject(s) ? s : "{}";
        } else if (args instanceof Map) {
            argsJson = writeJson(args);
        } else {
            argsJson = "{}";
        }
        Object idObj = map.get("id");
        String id = idObj instanceof String && !((String) idObj).isEmpty()
                ? (String) idObj : "text_" + out.size();
        out.add(new Call(id, name, argsJson));
    }

    private static boolean isJsonObject(String s) {
        try {
            return AiClient.Json.parse(s) instanceof Map;
        } catch (Exception e) {
            return false;
        }
    }

    /** Balanced {...} or [...] span starting at {@code start}, string-aware. */
    private static String balancedSpan(String text, int start) {
        char open = text.charAt(start);
        char close = open == '{' ? '}' : ']';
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
            else if (c == open) depth++;
            else if (c == close) {
                depth--;
                if (depth == 0) return text.substring(start, i + 1);
            }
        }
        return null;
    }
}
