package com.sharebridge.app;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Host tests for the AI tool protocol (AiTools), tool-aware AiClient
 * shaping, and AiHistory persistence/compression. No network.
 * Same package as the app so the mini JSON reader can validate payloads.
 */
public final class AiToolsTest {
    private static int checks;
    private static int failures;

    private static void check(boolean cond, String name) {
        checks++;
        if (!cond) {
            failures++;
            System.out.println("FAIL: " + name);
        }
    }

    private static void eq(Object want, Object got, String name) {
        check(want == null ? got == null : want.equals(got),
                name + " (want=" + want + " got=" + got + ")");
    }

    public static void main(String[] args) throws Exception {
        toolsCatalogue();
        textCalls();
        describeAndFallback();
        danger();
        gate();
        requestShaping();
        parseResults();
        streamToolCalls();
        historyRoundTrip();
        historyTrim();
        historyCompression();
        System.out.println("AiToolsTest: " + checks + " checks, "
                + failures + " failures");
        if (failures > 0) System.exit(1);
    }

    // ------------------------------------------------------------ catalogue

    private static void toolsCatalogue() {
        Object parsed = AiClient.Json.parse(AiTools.toolsJson());
        check(parsed instanceof List, "toolsJson is a JSON array");
        List<?> tools = (List<?>) parsed;
        eq(12, tools.size(), "toolsJson has 12 tools");
        List<String> names = new ArrayList<>();
        for (Object t : tools) {
            eq("function", AiClient.dig(t, "type"), "tool type function");
            Object fn = AiClient.dig(t, "function");
            String name = (String) AiClient.dig(fn, "name");
            names.add(name);
            String desc = (String) AiClient.dig(fn, "description");
            check(desc != null && desc.length() > 4, "tool desc " + name);
            Object params = AiClient.dig(fn, "parameters");
            eq("object", AiClient.dig(params, "type"), "params object " + name);
            check(AiClient.dig(params, "properties") instanceof Map,
                    "params properties " + name);
        }
        eq("[list_dir, file_info, pending_list, transfer_status, recent_log, "
                + "installed_apps, add_to_pending, remove_pending, switch_mode, "
                + "start_share, cancel_share, run_shell]",
                names.toString(), "tool names/order");

        for (String ro : new String[]{"list_dir", "file_info", "pending_list",
                "transfer_status", "recent_log", "installed_apps"}) {
            check(AiTools.isReadOnly(ro) && !AiTools.isAction(ro)
                    && AiTools.isKnown(ro), "read-only " + ro);
        }
        for (String ac : new String[]{"add_to_pending", "remove_pending",
                "switch_mode", "start_share", "cancel_share", "run_shell"}) {
            check(AiTools.isAction(ac) && !AiTools.isReadOnly(ac)
                    && AiTools.isKnown(ac), "action " + ac);
        }
        check(!AiTools.isKnown("delete_everything"), "unknown not known");
        check(!AiTools.isKnown(null) && !AiTools.isAction(null)
                && !AiTools.isReadOnly(null), "null not known");

        // Required fields in schemas.
        check(AiTools.toolsJson().contains("\"required\":[\"path\"]"),
                "path required somewhere");
        check(AiTools.toolsJson().contains("\"enum\":[\"normal\",\"adb\",\"root\"]"),
                "privilege enum");
        check(AiTools.toolsJson().contains("\"enum\":[\"lan\",\"direct\"]"),
                "transport enum");

        // arg helpers.
        eq("/sdcard", AiTools.argString("{\"path\":\"/sdcard\"}", "path"),
                "argString");
        eq(null, AiTools.argString("{}", "path"), "argString missing");
        eq(null, AiTools.argString("not json", "path"), "argString bad json");
        eq(3, AiTools.argInt("{\"index\":3}", "index", -1), "argInt");
        eq(2, AiTools.argInt("{\"index\":\"2\"}", "index", -1), "argInt string");
        eq(-1, AiTools.argInt("{}", "index", -1), "argInt fallback");

        // toolCallsJson round-trips through the mini parser.
        String tcj = AiTools.toolCallsJson(Arrays.asList(
                new AiTools.Call("c1", "list_dir", "{\"path\":\"/sdcard\"}"),
                new AiTools.Call("", "pending_list", "{}")));
        Object tc = AiClient.Json.parse(tcj);
        check(tc instanceof List && ((List<?>) tc).size() == 2,
                "toolCallsJson array");
        eq("call_1", AiClient.dig(((List<?>) tc).get(1), "id"),
                "toolCallsJson generated id");
    }

    // ------------------------------------------------------------ text calls

    private static void textCalls() {
        List<AiTools.Call> fence = AiTools.parseTextCalls(
                "我来看看。\n```tool\n{\"tool\":\"list_dir\","
                        + "\"args\":{\"path\":\"/sdcard/Download\"}}\n```");
        eq(1, fence.size(), "fence one call");
        eq("list_dir", fence.get(0).name, "fence name");
        eq("/sdcard/Download", AiTools.argString(fence.get(0).argsJson, "path"),
                "fence args");

        List<AiTools.Call> inline = AiTools.parseTextCalls(
                "```tool {\"tool\":\"pending_list\",\"args\":{}} ```");
        eq(1, inline.size(), "inline fence call");
        eq("pending_list", inline.get(0).name, "inline fence name");

        List<AiTools.Call> bare = AiTools.parseTextCalls(
                "{\"tool\":\"recent_log\",\"args\":{\"lines\":50}}");
        eq(1, bare.size(), "bare object call");
        eq(50, AiTools.argInt(bare.get(0).argsJson, "lines", 0), "bare args");

        List<AiTools.Call> array = AiTools.parseTextCalls(
                "[{\"tool\":\"pending_list\"},"
                        + "{\"tool\":\"transfer_status\",\"args\":{}}]");
        eq(2, array.size(), "array calls");
        eq("{}", array.get(0).argsJson, "array default args");

        List<AiTools.Call> prose = AiTools.parseTextCalls(
                "好的 {\"tool\":\"installed_apps\",\"args\":{\"query\":\"微信\"}} 马上");
        eq(1, prose.size(), "prose-embedded call");
        eq("微信", AiTools.argString(prose.get(0).argsJson, "query"),
                "prose args unicode");

        // arguments as JSON string / alternate key spellings.
        List<AiTools.Call> alt = AiTools.parseTextCalls(
                "{\"name\":\"run_shell\",\"arguments\":\"{\\\"command\\\":\\\"ls\\\"}\"}");
        eq(1, alt.size(), "alt spelling call");
        eq("ls", AiTools.argString(alt.get(0).argsJson, "command"),
                "alt spelling args");

        // Unknown tools and bad data yield nothing, never throw.
        check(AiTools.parseTextCalls(
                "{\"tool\":\"rm_everything\",\"args\":{}}").isEmpty(),
                "unknown tool rejected");
        check(AiTools.parseTextCalls("普通回答，没有工具").isEmpty(),
                "plain prose no calls");
        check(AiTools.parseTextCalls("```tool\n{bad json\n```").isEmpty(),
                "bad fence json empty");
        check(AiTools.parseTextCalls("").isEmpty(), "empty reply empty");
        check(AiTools.parseTextCalls(null).isEmpty(), "null reply empty");
        check(AiTools.parseTextCalls("{\"picks\":[1]}").isEmpty(),
                "non-tool json empty");
        // Mixed known + unknown in an array keeps only the known one.
        eq(1, AiTools.parseTextCalls(
                "[{\"tool\":\"nope\"},{\"tool\":\"pending_list\"}]").size(),
                "mixed array keeps known");
        // Nested braces inside args survive.
        List<AiTools.Call> nested = AiTools.parseTextCalls(
                "{\"tool\":\"run_shell\",\"args\":{\"command\":\"echo {a{b}c}\"}}");
        eq(1, nested.size(), "nested braces call");
        eq("echo {a{b}c}",
                AiTools.argString(nested.get(0).argsJson, "command"),
                "nested braces args");
    }

    private static void describeAndFallback() {
        check(AiTools.describe("list_dir", "{\"path\":\"/sdcard\"}")
                .contains("/sdcard"), "describe list_dir");
        check(AiTools.describe("add_to_pending", "{\"path\":\"/sdcard/a.mp4\"}")
                .contains("加入待发送"), "describe add");
        check(AiTools.describe("remove_pending", "{\"index\":0}")
                .contains("第 1 项"), "describe remove 1-based");
        String sw = AiTools.describe("switch_mode",
                "{\"privilege\":\"root\",\"transport\":\"direct\"}");
        check(sw.contains("Root") && sw.contains("Direct"), "describe switch");
        check(AiTools.describe("run_shell", "{\"command\":\"rm -rf /sdcard/x\"}")
                .contains("危险"), "describe dangerous shell");
        check(!AiTools.describe("run_shell", "{\"command\":\"ls /sdcard\"}")
                .contains("危险"), "describe safe shell");
        check(AiTools.describe("nope", "{}").contains("未知"), "describe unknown");
        check(AiTools.describe("list_dir", "{}").contains("未指定"),
                "describe missing path");

        String fb = AiTools.fallbackInstruction();
        check(fb.contains("```tool") && fb.contains("\"tool\"")
                && fb.contains("list_dir") && fb.contains("run_shell")
                && fb.contains("一次"), "fallback instruction shape");
    }

    // ---------------------------------------------------------------- danger

    private static void danger() {
        String[] bad = {
                "rm -rf /sdcard/tmp", "rm -fr /data/x", "rm -r /",
                "rm -rf /*", "mkfs.ext4 /dev/block/sda", "dd if=/dev/zero of=/dev/block/mmcblk0",
                "format /dev/block/by-name/userdata", "reboot", "svc power reboot",
                "shutdown -h now", "pm uninstall com.example.app",
                "settings put global adb_enabled 1", "chmod 777 /data/local/tmp",
                "chmod -R 777 /system", "echo x > /dev/block/sda",
                "wipe_data", "fastboot erase userdata", "ls; rm -rf /sdcard",
        };
        for (String cmd : bad) {
            check(AiTools.isDangerousCommand(cmd), "dangerous: " + cmd);
        }
        String[] ok = {
                "ls -la /sdcard", "rm /sdcard/tmp.txt", "rm -r /sdcard/tmp/dir",
                "pm list packages", "settings get global adb_enabled",
                "chmod 644 /sdcard/a.txt", "echo hi > /dev/null",
                "cat /proc/meminfo", "df -h", "getprop ro.build.version.release",
                "", null,
        };
        for (String cmd : ok) {
            check(!AiTools.isDangerousCommand(cmd), "safe: " + cmd);
        }
    }

    // ------------------------------------------------------------------ gate

    private static void gate() {
        // run_shell needs ADB+.
        check(AiTools.gateError("run_shell", 0, null) != null, "shell level0 blocked");
        eq(null, AiTools.gateError("run_shell", 1, null), "shell level1 ok");
        eq(null, AiTools.gateError("run_shell", 2, null), "shell level2 ok");

        // Level 0 blocked prefixes.
        for (String p : new String[]{"/data/data/com.x", "/data/user/0/com.x",
                "/data/app/com.x-1", "/system/build.prop", "/proc/1/cmdline",
                "/dev/block/sda", "/system", "/data/user"}) {
            check(AiTools.gateError("list_dir", 0, p) != null, "L0 blocked " + p);
            check(AiTools.gateError("add_to_pending", 0, p) != null,
                    "L0 add blocked " + p);
        }
        // Level 0 allowed.
        for (String p : new String[]{"/sdcard/Download", "/storage/emulated/0",
                "/systematic/notes", "/data/media/0/DCIM"}) {
            eq(null, AiTools.gateError("list_dir", 0, p), "L0 allowed " + p);
        }
        // Level 1: internal data still blocked, the rest opens up.
        check(AiTools.gateError("list_dir", 1, "/data/data/com.x") != null,
                "L1 data/data blocked");
        check(AiTools.gateError("file_info", 1, "/data/user/0/com.x") != null,
                "L1 data/user blocked");
        eq(null, AiTools.gateError("list_dir", 1, "/data/app"), "L1 data/app ok");
        eq(null, AiTools.gateError("list_dir", 1, "/system"), "L1 system ok");
        eq(null, AiTools.gateError("list_dir", 1, "/proc"), "L1 proc ok");
        // Level 2: everything allowed.
        eq(null, AiTools.gateError("list_dir", 2, "/data/data/com.x"),
                "L2 data/data ok");
        eq(null, AiTools.gateError("add_to_pending", 2, "/data/user/0/com.x"),
                "L2 add ok");

        // Path traversal / encoding cannot slip past.
        check(AiTools.gateError("list_dir", 0, "/sdcard/../data/data/com.x") != null,
                "dotdot bypass blocked");
        check(AiTools.gateError("list_dir", 0, "//data//user//0") != null,
                "double slash blocked");
        check(AiTools.gateError("list_dir", 0, "/data/./data/com.x") != null,
                "dot segment blocked");
        check(AiTools.gateError("list_dir", 1,
                "/sdcard/%2e%2e/data/user/0") != null, "encoded dotdot blocked");
        eq("/data/data/x", AiTools.normalizePath("/sdcard/../data/data/x"),
                "normalize dotdot");
        eq("/sdcard/Download", AiTools.normalizePath("/sdcard//Download/"),
                "normalize slashes");

        // Non-path tools and bad input.
        eq(null, AiTools.gateError("pending_list", 0, null), "pending no gate");
        eq(null, AiTools.gateError("start_share", 0, null), "start no gate");
        eq(null, AiTools.gateError("switch_mode", 0, null), "switch no gate");
        check(AiTools.gateError("list_dir", 0, null) != null, "missing path error");
        check(AiTools.gateError("list_dir", 0, "  ") != null, "blank path error");
        check(AiTools.gateError("nope", 2, null) != null, "unknown tool error");
    }

    // --------------------------------------------------------- request shape

    private static void requestShaping() {
        AiClient.Config cfg = new AiClient.Config();
        cfg.model = "gpt-4o-mini";
        List<AiClient.Msg> msgs = new ArrayList<>(Arrays.asList(
                new AiClient.Msg("system", "你是助手"),
                new AiClient.Msg("user", "看看下载目录")));
        String withTools = AiClient.buildRequestJson(cfg, msgs, true, true, true);
        Object root = AiClient.Json.parse(withTools);
        Object tools = AiClient.dig(root, "tools");
        check(tools instanceof List && ((List<?>) tools).size() == 12,
                "request carries tools");
        eq("auto", AiClient.dig(root, "tool_choice"), "request tool_choice");
        String noTools = AiClient.buildRequestJson(cfg, msgs, true, true, false);
        check(!noTools.contains("\"tools\""), "request without tools");
        check(!AiClient.buildRequestJson(cfg, msgs, true).contains("\"tools\""),
                "legacy overload without tools");

        // Assistant tool_calls + tool result serialization.
        List<AiTools.Call> calls = Arrays.asList(
                new AiTools.Call("call_9", "list_dir", "{\"path\":\"/sdcard\"}"));
        List<AiClient.Msg> round = Arrays.asList(
                new AiClient.Msg("user", "看看"),
                AiClient.Msg.assistantToolCalls("", calls),
                AiClient.Msg.toolResult("call_9", "list_dir", "a.txt\nb.mp4"));
        String req = AiClient.buildRequestJson(cfg, round, false, false, true);
        Object parsed = AiClient.Json.parse(req);
        List<?> outMsgs = (List<?>) AiClient.dig(parsed, "messages");
        Object assistant = outMsgs.get(1);
        Object tc = AiClient.dig(assistant, "tool_calls");
        check(tc instanceof List && ((List<?>) tc).size() == 1,
                "assistant tool_calls serialized");
        eq("list_dir", AiClient.dig(
                AiClient.dig(((List<?>) tc).get(0), "function"), "name"),
                "assistant tool_calls name");
        Object toolMsg = outMsgs.get(2);
        eq("tool", AiClient.dig(toolMsg, "role"), "tool role");
        eq("call_9", AiClient.dig(toolMsg, "tool_call_id"), "tool_call_id");
        eq("list_dir", AiClient.dig(toolMsg, "name"), "tool name");
        eq("a.txt\nb.mp4", AiClient.dig(toolMsg, "content"), "tool content");

        // Garbage toolCallsJson is dropped, not emitted raw.
        AiClient.Msg bad = new AiClient.Msg("assistant", "hi");
        bad.toolCallsJson = "not json";
        String badReq = AiClient.buildRequestJson(cfg,
                Arrays.asList(bad), false, false, false);
        check(!badReq.contains("tool_calls"), "bad toolCallsJson dropped");
        AiClient.Json.parse(badReq); // still valid JSON

        // Tools-unsupported detection.
        check(AiClient.isToolsUnsupportedError(400,
                "tools is not supported by this model"), "tools 400 detected");
        check(AiClient.isToolsUnsupportedError(400,
                "function calling not supported"), "function 400 detected");
        check(!AiClient.isToolsUnsupportedError(400, "model not found"),
                "model 400 not tools");
        check(!AiClient.isToolsUnsupportedError(500, "tools broken"),
                "500 not tools-unsupported");
        check(AiClient.TOOLS_UNSUPPORTED.equals("TOOLS_UNSUPPORTED"),
                "marker constant");
    }

    // ------------------------------------------------------------ parse side

    private static void parseResults() throws Exception {
        AiClient.ChatResult r = AiClient.parseChatResult(
                "{\"choices\":[{\"message\":{\"role\":\"assistant\","
                        + "\"content\":null,\"tool_calls\":[{\"id\":\"c1\","
                        + "\"type\":\"function\",\"function\":{\"name\":\"list_dir\","
                        + "\"arguments\":\"{\\\"path\\\":\\\"/sdcard\\\"}\"}}]}}]}");
        eq("", r.content, "tool-only content empty");
        eq(1, r.toolCalls.size(), "tool-only one call");
        eq("c1", r.toolCalls.get(0).id, "call id");
        eq("list_dir", r.toolCalls.get(0).name, "call name");
        eq("/sdcard", AiTools.argString(r.toolCalls.get(0).argsJson, "path"),
                "call args");

        // Arguments as object (some gateways), content alongside.
        AiClient.ChatResult r2 = AiClient.parseChatResult(
                "{\"choices\":[{\"message\":{\"content\":\"我看看\","
                        + "\"tool_calls\":[{\"function\":{\"name\":\"recent_log\","
                        + "\"arguments\":{\"lines\":20}}}]}}]}");
        eq("我看看", r2.content, "content with tools");
        eq(20, AiTools.argInt(r2.toolCalls.get(0).argsJson, "lines", 0),
                "object arguments");
        eq("call_0", r2.toolCalls.get(0).id, "generated call id");

        // Legacy function_call.
        AiClient.ChatResult r3 = AiClient.parseChatResult(
                "{\"choices\":[{\"message\":{\"content\":\"\","
                        + "\"function_call\":{\"name\":\"pending_list\","
                        + "\"arguments\":\"{}\"}}}] }");
        eq(1, r3.toolCalls.size(), "legacy function_call");
        eq("pending_list", r3.toolCalls.get(0).name, "legacy name");

        // Plain reply still works; empty still errors like parseReply.
        eq("你好", AiClient.parseChatResult(
                "{\"choices\":[{\"message\":{\"content\":\"你好\"}}]}").content,
                "plain chat result");
        boolean threw = false;
        try {
            AiClient.parseChatResult(
                    "{\"choices\":[{\"message\":{\"content\":\"\","
                            + "\"reasoning_content\":\"想\"}}]}");
        } catch (AiClient.AiException e) {
            threw = e.getMessage().contains("空回复");
        }
        check(threw, "reasoning-only chat result errors");
    }

    private static void streamToolCalls() throws Exception {
        String[] lines = {
                "data: {\"choices\":[{\"delta\":{\"role\":\"assistant\"}}]}",
                "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,"
                        + "\"id\":\"call_1\",\"type\":\"function\",\"function\":"
                        + "{\"name\":\"list_dir\",\"arguments\":\"{\\\"pa\"}}]}}]}",
                "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,"
                        + "\"function\":{\"arguments\":\"th\\\":\\\"/sdcard\\\"}\"}}]}}]}",
                "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":1,"
                        + "\"id\":\"call_2\",\"function\":{\"name\":\"pending_list\","
                        + "\"arguments\":\"{}\"}}]}}]}",
                "data: [DONE]",
        };
        List<AiClient.StreamDelta> deltas = new ArrayList<>();
        for (String line : lines) {
            AiClient.StreamDelta d = AiClient.parseStreamDelta(line);
            if (d != null) deltas.add(d);
        }
        List<AiTools.Call> calls = AiClient.accumulateToolCalls(deltas);
        eq(2, calls.size(), "stream two calls");
        eq("call_1", calls.get(0).id, "stream call id");
        eq("list_dir", calls.get(0).name, "stream call name");
        eq("/sdcard", AiTools.argString(calls.get(0).argsJson, "path"),
                "stream args stitched");
        eq("pending_list", calls.get(1).name, "stream second call");

        // Whole stream reader path, content + tool call together.
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"好\"}}]}\n"
                + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,"
                + "\"id\":\"x\",\"function\":{\"name\":\"transfer_status\","
                + "\"arguments\":\"{}\"}}]}}]}\n"
                + "data: [DONE]\n";
        AiClient.ChatResult r = AiClient.readStreamResultForTest(
                new ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)),
                null);
        eq("好", r.content, "stream reader content");
        eq(1, r.toolCalls.size(), "stream reader tool call");
        eq("transfer_status", r.toolCalls.get(0).name, "stream reader name");

        // Plain JSON body through the stream reader keeps tool calls.
        String body = "{\"choices\":[{\"message\":{\"content\":\"\","
                + "\"tool_calls\":[{\"id\":\"y\",\"function\":"
                + "{\"name\":\"pending_list\",\"arguments\":\"{}\"}}]}}]}";
        AiClient.ChatResult r2 = AiClient.readStreamResultForTest(
                new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)),
                null);
        eq(1, r2.toolCalls.size(), "plain body tool call via stream reader");
    }

    // --------------------------------------------------------------- history

    private static void historyRoundTrip() throws Exception {
        List<AiHistory.Msg> msgs = Arrays.asList(
                new AiHistory.Msg("user", "找 \"视频\"\n第二行 🎬", 1700000000000L),
                new AiHistory.Msg("assistant", "好的", 1700000001000L),
                new AiHistory.Msg("tool", "a.txt", 1700000002000L));
        String json = AiHistory.serialize(msgs, "旧摘要：用户在找视频");
        AiHistory.Loaded loaded = AiHistory.parse(json);
        eq("旧摘要：用户在找视频", loaded.summary, "history summary round-trip");
        eq(3, loaded.messages.size(), "history count round-trip");
        eq("找 \"视频\"\n第二行 🎬", loaded.messages.get(0).content,
                "history content escapes round-trip");
        eq(1700000000000L, loaded.messages.get(0).ts, "history ts round-trip");
        eq("tool", loaded.messages.get(2).role, "history role round-trip");

        check(AiHistory.parse(null).messages.isEmpty(), "parse null empty");
        check(AiHistory.parse("").messages.isEmpty(), "parse blank empty");
        check(AiHistory.parse("{corrupt").messages.isEmpty(),
                "parse corrupt empty");
        eq(1, AiHistory.parse("[{\"role\":\"user\",\"content\":\"hi\"}]")
                .messages.size(), "parse bare array");

        // File save/load, including parent creation and missing file.
        File dir = Files.createTempDirectory("aihistory").toFile();
        File file = new File(dir, "sub/history.json");
        AiHistory.save(file, msgs, "摘要S");
        AiHistory.Loaded fromFile = AiHistory.load(file);
        eq("摘要S", fromFile.summary, "file summary");
        eq(3, fromFile.messages.size(), "file messages");
        check(AiHistory.load(new File(dir, "missing.json")).messages.isEmpty(),
                "load missing empty");
        // Corrupt file degrades to empty.
        Files.write(file.toPath(), "garbage".getBytes(StandardCharsets.UTF_8));
        check(AiHistory.load(file).messages.isEmpty(), "load corrupt empty");

        // Converters.
        List<AiClient.Msg> ai = AiHistory.toAiMessages(msgs);
        eq("user", ai.get(0).role, "toAi role");
        eq(3, AiHistory.fromAiMessages(ai).size(), "fromAi count");
    }

    private static void historyTrim() throws Exception {
        List<AiHistory.Msg> many = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            many.add(new AiHistory.Msg("user", "消息" + i, i));
        }
        List<AiHistory.Msg> trimmed = AiHistory.trim(many, "摘要");
        eq(AiHistory.MAX_MESSAGES, trimmed.size(), "trim to MAX_MESSAGES");
        eq("消息100", trimmed.get(0).content, "trim drops oldest");
        eq("消息499", trimmed.get(trimmed.size() - 1).content,
                "trim keeps newest");

        // Byte cap: 10 x ~300KB of Chinese -> serialized must fit 2MB.
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 100000; i++) big.append('汉');
        List<AiHistory.Msg> fat = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            fat.add(new AiHistory.Msg("user", big.toString() + i, i));
        }
        List<AiHistory.Msg> fatTrimmed = AiHistory.trim(fat, "保留的摘要");
        int bytes = AiHistory.serialize(fatTrimmed, "保留的摘要")
                .getBytes(StandardCharsets.UTF_8).length;
        check(bytes <= AiHistory.MAX_BYTES,
                "trim to MAX_BYTES (bytes=" + bytes + ")");
        check(fatTrimmed.size() < 10, "byte trim dropped some");
        check(fatTrimmed.get(fatTrimmed.size() - 1).content.endsWith("9"),
                "byte trim keeps newest");

        // One oversized message is truncated, not dropped; summary kept.
        List<AiHistory.Msg> single = Arrays.asList(
                new AiHistory.Msg("user", big.toString()
                        + big.toString() + big.toString(), 1));
        List<AiHistory.Msg> singleTrimmed = AiHistory.trim(single, "S");
        eq(1, singleTrimmed.size(), "single oversized kept");
        check(AiHistory.serialize(singleTrimmed, "S")
                        .getBytes(StandardCharsets.UTF_8).length
                        <= AiHistory.MAX_BYTES,
                "single oversized truncated to cap");

        // save() applies the caps on disk.
        File dir = Files.createTempDirectory("aihistory-trim").toFile();
        File file = new File(dir, "h.json");
        AiHistory.save(file, many, "磁盘摘要");
        AiHistory.Loaded loaded = AiHistory.load(file);
        eq(AiHistory.MAX_MESSAGES, loaded.messages.size(), "save trims count");
        eq("磁盘摘要", loaded.summary, "save keeps summary");
    }

    private static void historyCompression() {
        eq(0, AiHistory.OFF, "tier OFF");
        eq(8000, AiHistory.LOW, "tier LOW");
        eq(16000, AiHistory.MID, "tier MID");
        eq(32000, AiHistory.HIGH, "tier HIGH");

        // Token estimate: Chinese ~1/char, English ~4 chars/token.
        StringBuilder zh = new StringBuilder();
        for (int i = 0; i < 100; i++) zh.append('汉');
        int zhTokens = AiHistory.estimateTokens(
                Arrays.asList(new AiHistory.Msg("user", zh.toString(), 0)), "");
        check(zhTokens >= 100 && zhTokens <= 110,
                "zh tokens ~100 (got " + zhTokens + ")");
        StringBuilder en = new StringBuilder();
        for (int i = 0; i < 400; i++) en.append('a');
        int enTokens = AiHistory.estimateTokens(
                Arrays.asList(new AiHistory.Msg("user", en.toString(), 0)), "");
        check(enTokens >= 100 && enTokens <= 110,
                "en tokens ~100 (got " + enTokens + ")");
        check(AiHistory.estimateTokens(null, zh.toString()) >= 100,
                "summary counted in tokens");
        eq(0, AiHistory.estimateTokens(null, ""), "empty tokens zero");

        check(!AiHistory.shouldCompress(100000, AiHistory.OFF),
                "OFF never compresses");
        check(!AiHistory.shouldCompress(7999, AiHistory.LOW), "below LOW");
        check(AiHistory.shouldCompress(8000, AiHistory.LOW), "at LOW");
        check(AiHistory.shouldCompress(20000, AiHistory.MID), "above MID");

        List<AiHistory.Msg> msgs = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            msgs.add(new AiHistory.Msg(i % 2 == 0 ? "user" : "assistant",
                    "m" + i, i));
        }
        AiHistory.Split split = AiHistory.splitForCompression(msgs, 4);
        eq(6, split.toSummarize.size(), "split summarize count");
        eq(4, split.keep.size(), "split keep count");
        eq("m6", split.keep.get(0).content, "split keep starts right");
        eq(10, AiHistory.splitForCompression(msgs, 99).keep.size(),
                "split keep clamped");
        eq(0, AiHistory.splitForCompression(msgs, 0).keep.size(),
                "split keep zero");
        check(AiHistory.splitForCompression(null, 4).keep.isEmpty(),
                "split null empty");

        // Boundary never orphans a tool result.
        List<AiHistory.Msg> withTool = Arrays.asList(
                new AiHistory.Msg("user", "看看", 0),
                new AiHistory.Msg("assistant", "", 1),
                new AiHistory.Msg("tool", "结果", 2),
                new AiHistory.Msg("assistant", "看到了", 3));
        AiHistory.Split toolSplit = AiHistory.splitForCompression(withTool, 2);
        eq("assistant", toolSplit.keep.get(0).role,
                "split boundary nudged off tool");

        String prompt = AiHistory.buildSummaryPrompt(
                split.toSummarize, "旧摘要内容");
        check(prompt.contains("旧摘要内容") && prompt.contains("m0")
                && prompt.contains("摘要"), "summary prompt assembly");
        check(!AiHistory.buildSummaryPrompt(split.toSummarize, "")
                .contains("旧摘要"), "summary prompt without old");
        eq(2, AiHistory.buildSummaryMessages(split.toSummarize, "x").size(),
                "summary messages system+user");

        eq("新", AiHistory.mergeSummary("", "新"), "merge old empty");
        eq("旧", AiHistory.mergeSummary("旧", ""), "merge new empty");
        eq("旧\n新部分", AiHistory.mergeSummary("旧", "旧\n新部分"),
                "merge containing wins");
        eq("旧\n新", AiHistory.mergeSummary("旧", "新"), "merge concatenates");
        eq("", AiHistory.mergeSummary(null, null), "merge nulls");
    }
}
