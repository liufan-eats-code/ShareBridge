import com.sharebridge.app.AiAssistant;
import com.sharebridge.app.AiClient;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Host tests for AI client pure logic with mock payloads. No network. */
public final class AiClientTest {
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

    private static AiAssistant.Candidate cand(String name, String type,
                                              String dir, long dateMs) {
        AiAssistant.Candidate c = new AiAssistant.Candidate();
        c.name = name;
        c.type = type;
        c.dir = dir;
        c.dateMs = dateMs;
        c.size = 1024;
        return c;
    }

    public static void main(String[] args) throws Exception {
        // Endpoint normalization.
        eq("https://api.openai.com/v1/chat/completions",
                AiClient.endpointFor("https://api.openai.com/v1"), "endpoint plain");
        eq("https://api.openai.com/v1/chat/completions",
                AiClient.endpointFor("https://api.openai.com/v1/"), "endpoint slash");
        eq("https://x.example/v1/chat/completions",
                AiClient.endpointFor("https://x.example/v1/chat/completions"),
                "endpoint full path kept");
        eq("https://api.duduplus.cv/chat/completions",
                AiClient.endpointFor("https://api.duduplus.cv"),
                "endpoint bare host");
        eq("https://susu.kzyun.fun/v1/chat/completions",
                AiClient.endpointFor("https://susu.kzyun.fun/v1/chat/completions/"),
                "endpoint full path trailing slash");
        eq("https://x.example/v1/chat/completions",
                AiClient.endpointFor("https://x.example/v1/models"),
                "endpoint models suffix stripped");
        eq("https://x.example/v1/models",
                AiClient.modelsEndpointFor("https://x.example/v1/chat/completions"),
                "models from full chat path");

        // Request construction + escaping round-trip through the mini parser.
        AiClient.Config cfg = new AiClient.Config();
        cfg.model = "gpt-4o-mini";
        cfg.temperature = 0.7;
        List<AiClient.Msg> msgs = Arrays.asList(
                new AiClient.Msg("system", "你是助手"),
                new AiClient.Msg("user", "找 \"视频\"\n第二行"));
        String req = AiClient.buildRequestJson(cfg, msgs, true);
        check(req.contains("\"model\":\"gpt-4o-mini\""), "req model");
        check(req.contains("\"temperature\":0.7"), "req temp");
        check(req.contains("\"stream\":true"), "req stream");
        check(req.contains("\\\"视频\\\""), "req quote escaped");
        check(req.contains("\\n第二行"), "req newline escaped");
        check(!req.contains("apiKey") && !req.contains("Authorization"),
                "req carries no key");

        // Temperature clamping/formatting.
        eq("0.0", AiClient.formatTemp(-1), "temp clamp low");
        eq("2.0", AiClient.formatTemp(9), "temp clamp high");
        eq("0.25", AiClient.formatTemp(0.25), "temp two decimals");

        // Non-streamed reply parsing.
        eq("你好", AiClient.parseReply(
                "{\"choices\":[{\"message\":{\"role\":\"assistant\","
                        + "\"content\":\"你好\"}}]}"), "parse reply");
        eq("纯文本", AiClient.parseReply(
                "{\"choices\":[{\"text\":\"纯文本\"}]}"), "parse text fallback");
        boolean threw = false;
        try {
            AiClient.parseReply("{\"error\":{\"message\":\"bad key\"}}");
        } catch (AiClient.AiException e) {
            threw = e.getMessage().contains("bad key");
        }
        check(threw, "parse error body surfaces message");
        threw = false;
        try {
            AiClient.parseReply("not json");
        } catch (AiClient.AiException e) {
            threw = true;
        }
        check(threw, "parse garbage throws");

        // SSE delta parsing.
        eq("你", AiClient.parseStreamLine(
                "data: {\"choices\":[{\"delta\":{\"content\":\"你\"}}]}"), "sse delta");
        eq(null, AiClient.parseStreamLine("data: [DONE]"), "sse done");
        eq(null, AiClient.parseStreamLine(""), "sse blank");
        eq(null, AiClient.parseStreamLine(
                "data: {\"choices\":[{\"delta\":{\"role\":\"assistant\"}}]}"),
                "sse role only");
        eq("好", AiClient.parseStreamLine(
                "data:{\"choices\":[{\"message\":{\"content\":\"好\"}}]}"),
                "sse message fallback");
        // Reasoning deltas are progress, not content and not an error.
        AiClient.StreamDelta rd = AiClient.parseStreamDelta(
                "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"想\"}}]}");
        check(rd != null && rd.reasoning && rd.content.isEmpty(),
                "sse reasoning progress");
        eq(null, AiClient.parseStreamLine(
                "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"想\"}}]}"),
                "sse reasoning not content");
        eq("答", AiClient.parseStreamLine(
                "data: {\"choices\":[{\"delta\":{\"content\":"
                        + "[{\"type\":\"text\",\"text\":\"答\"}]}}]}"),
                "sse content array");
        eq("直", AiClient.parseStreamLine(
                "data: {\"choices\":[{\"delta\":\"直\"}]}"),
                "sse delta string");
        eq(null, AiClient.parseStreamLine(": keep-alive"), "sse comment line");
        AiClient.StreamDelta ed = AiClient.parseStreamDelta(
                "data: {\"error\":{\"message\":\"model overloaded\"}}");
        check(ed != null && ed.error != null
                && ed.error.contains("overloaded"), "sse error surfaced");
        eq("组", AiClient.parseReply(
                "{\"choices\":[{\"message\":{\"content\":"
                        + "[{\"type\":\"text\",\"text\":\"组\"}]}}]}"),
                "reply content array");
        boolean emptyThrew = false;
        try {
            AiClient.parseReply("{\"choices\":[{\"message\":{\"content\":\"\","
                    + "\"reasoning_content\":\"想了很久\"}}]}");
        } catch (AiClient.AiException e) {
            emptyThrew = e.getMessage().contains("空回复");
        }
        check(emptyThrew, "reasoning-only reply is explicit empty");
        // Parameter downgrade decisions + request without temperature.
        check(AiClient.shouldRetryWithoutParams(
                "Unsupported value: 'temperature' does not support 0.7"),
                "retry on temperature 400");
        check(AiClient.shouldRetryWithoutParams("stream is not supported"),
                "retry on stream 400");
        check(!AiClient.shouldRetryWithoutParams("model not found"),
                "no retry on model 400");
        String noTemp = AiClient.buildRequestJson(cfg, msgs, false, false);
        check(!noTemp.contains("temperature")
                && noTemp.contains("\"stream\":false"), "req without temperature");

        // A stream that starts with stray non-SSE text then switches to SSE
        // must still deliver the reply (regression: the prefix used to swallow
        // every SSE line and surface as an empty reply).
        String mixed = "OK\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"你\"}}]}\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"好\"}}]}\n"
                + "data: [DONE]\n";
        eq("你好", AiClient.readStreamForTest(
                new java.io.ByteArrayInputStream(mixed.getBytes("UTF-8")), null),
                "mixed plain prefix then sse");
        eq("hi", AiClient.readStreamForTest(
                new java.io.ByteArrayInputStream(
                        ("data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n")
                                .getBytes("UTF-8")), null),
                "pure sse unaffected");
        eq("body", AiClient.readStreamForTest(
                new java.io.ByteArrayInputStream(
                        ("{\"choices\":[{\"message\":{\"content\":\"body\"}}]}")
                                .getBytes("UTF-8")), null),
                "plain json body unaffected");

        // Error text.
        check(AiClient.httpErrorText(401, "{\"error\":{\"message\":\"Incorrect API key\"}}")
                .contains("401"), "401 text");
        check(AiClient.httpErrorText(429, "").contains("429"), "429 text");
        eq("oops", AiClient.extractErrorMessage("{\"error\":\"oops\"}"), "error string");

        // Structured picks, incl. markdown fences, dupes and out-of-range.
        AiClient.Picks p = AiClient.parsePicks(
                "```json\n{\"picks\":[2,0,2,99,-1],\"note\":\"最近的视频\"}\n```", 5);
        eq("[2, 0]", p.indices.toString(), "picks dedup/range");
        eq("最近的视频", p.note, "picks note");
        AiClient.Picks p2 = AiClient.parsePicks("没有合适的", 5);
        check(p2.indices.isEmpty() && p2.note.contains("没有"), "picks prose fallback");
        AiClient.Picks p3 = AiClient.parsePicks(
                "结果如下 {\"picks\":[\"1\"],\"note\":\"x {嵌套}\"} 谢谢", 5);
        eq("[1]", p3.indices.toString(), "picks string index + nested braces");

        // Key masking.
        eq("未填写", AiClient.maskKey(""), "mask empty");
        eq("••••", AiClient.maskKey("short"), "mask short");
        eq("sk-…wxyz", AiClient.maskKey("sk-1234567890wxyz"), "mask long");

        // Log sanitizing: credentials stripped, tail kept.
        String dirty = "Authorization: Bearer abc.def\napi_key=sk-1234567890abcdef\n"
                + "token=zzz passphrase: hunter2 password=secret\nnormal line";
        String clean = AiClient.sanitizeForAi(dirty, 10000);
        check(!clean.contains("abc.def"), "sanitize bearer");
        check(!clean.contains("sk-1234567890abcdef"), "sanitize sk key");
        check(!clean.contains("hunter2") && !clean.contains("secret"),
                "sanitize passwords");
        check(clean.contains("normal line"), "sanitize keeps content");
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 5000; i++) big.append('x');
        big.append("TAIL");
        String cut = AiClient.sanitizeForAi(big.toString(), 100);
        check(cut.endsWith("TAIL") && cut.length() < 200, "sanitize truncates head");

        // Coarse file ranking: type + time + dir words win.
        long now = System.currentTimeMillis();
        List<AiAssistant.Candidate> entries = new ArrayList<>(Arrays.asList(
                cand("IMG_0001.jpg", "照片", "DCIM", now - 86400000L),
                cand("VID_2024.mp4", "视频", "DCIM", now - 5 * 86400000L),
                cand("report.pdf", "文档", "Download", now - 86400000L),
                cand("weixin_video.mp4", "视频", "MicroMsg", now - 3600000L)));
        List<AiAssistant.Candidate> top =
                AiAssistant.coarseFilter(entries, "上周拍的视频", 2);
        eq("VID_2024.mp4", top.get(0).name, "coarse last-week video first");
        List<AiAssistant.Candidate> top2 =
                AiAssistant.coarseFilter(entries, "微信下载的那个 PDF", 2);
        eq("report.pdf", top2.get(0).name, "coarse pdf first");
        check(AiAssistant.looksLikeFind("帮我找上周的视频"), "find intent");
        check(!AiAssistant.looksLikeFind("Direct 和局域网哪个好"), "chat intent");

        // Models endpoint joining: every common Base URL tail.
        eq("https://api.openai.com/v1/models",
                AiClient.modelsEndpointFor("https://api.openai.com/v1"), "models plain v1");
        eq("https://api.openai.com/v1/models",
                AiClient.modelsEndpointFor("https://api.openai.com/v1/"), "models slash");
        eq("https://api.openai.com/v1/models",
                AiClient.modelsEndpointFor("https://api.openai.com/v1//"), "models double slash");
        eq("https://api.openai.com/v1/models",
                AiClient.modelsEndpointFor("https://api.openai.com/v1/chat/completions"),
                "models from full chat path");
        eq("https://api.openai.com/v1/models",
                AiClient.modelsEndpointFor("https://api.openai.com/v1/models"),
                "models already models");
        eq("http://192.168.1.5:11434/v1/models",
                AiClient.modelsEndpointFor("http://192.168.1.5:11434/v1"), "models local gateway");
        eq("https://x.example/models",
                AiClient.modelsEndpointFor("https://x.example"), "models host root");
        eq("https://x.example/models",
                AiClient.modelsEndpointFor("  https://x.example/  "), "models trimmed");

        // Models parsing: standard OpenAI shape, dedup, junk entries dropped.
        List<String> models = AiClient.parseModels(
                "{\"object\":\"list\",\"data\":["
                        + "{\"id\":\"gpt-4o\",\"object\":\"model\"},"
                        + "{\"id\":\"gpt-4o-mini\"},{\"id\":\"gpt-4o\"},"
                        + "{\"object\":\"model\"},{\"id\":\"\"},{\"id\":123},"
                        + "{\"name\":\"llama3.1\"},\"qwen2.5\"]}");
        eq("[gpt-4o, gpt-4o-mini, llama3.1, qwen2.5]", models.toString(),
                "models parse standard");
        check(AiClient.parseModels("{\"data\":[]}").isEmpty(), "models empty list");
        check(AiClient.parseModels("").isEmpty(), "models empty body");
        eq("[a, b]", AiClient.parseModels("{\"models\":[{\"id\":\"a\"},{\"id\":\"b\"}]}")
                .toString(), "models fallback field");
        threw = false;
        try { AiClient.parseModels("<html>not json</html>"); }
        catch (AiClient.AiException e) { threw = e.getMessage().contains("JSON"); }
        check(threw, "models non-json errors");
        threw = false;
        try { AiClient.parseModels("{\"error\":{\"message\":\"bad key\"}}"); }
        catch (AiClient.AiException e) { threw = e.getMessage().contains("bad key"); }
        check(threw, "models error payload surfaces");
        threw = false;
        try { AiClient.parseModels("{\"object\":\"list\"}"); }
        catch (AiClient.AiException e) { threw = e.getMessage().contains("data"); }
        check(threw, "models missing data errors");

        // Models HTTP error text + picker search filter.
        check(AiClient.modelsHttpErrorText(404, "", false).contains("不支持"),
                "models 404 unsupported");
        check(AiClient.modelsHttpErrorText(401, "", true).contains("先填写 Key"),
                "models 401 keyless hints key");
        check(AiClient.modelsHttpErrorText(401, "", false).contains("检查 API Key"),
                "models 401 with key");
        eq("[gpt-4o, gpt-4o-mini]",
                AiClient.filterModels(models, "GPT-4O").toString(), "models filter case");
        eq(4, AiClient.filterModels(models, " ").size(), "models filter blank all");
        check(AiClient.filterModels(models, "zzz").isEmpty(), "models filter none");

        // Total + idle deadline: keepalive bytes cannot extend total cap.
        check(!AiClient.deadlineExpired(0L, 180000L, 170000L, 60000L, 179999L),
                "deadline before total");
        check(AiClient.deadlineExpired(0L, 180000L, 179000L, 60000L, 180000L),
                "deadline total despite recent bytes");
        check(AiClient.deadlineExpired(0L, 180000L, 0L, 60000L, 60000L),
                "deadline idle no bytes");
        check(AiClient.remainingMs(1000L, 400L) == 600L, "deadline remaining");
        check(AiClient.remainingMs(1000L, 1400L) == 0L, "deadline remaining floor");

        System.out.println("AiClientTest: " + checks + " checks, "
                + failures + " failures");
        if (failures > 0) System.exit(1);
    }
}
