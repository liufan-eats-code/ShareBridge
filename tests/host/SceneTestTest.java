import com.sharebridge.app.SceneTest;

import java.util.List;

/** Host checks for Scene-test pure logic (diff, resume bitmap, report). */
public final class SceneTestTest {
    private static int checks;

    private static void eq(long want, long got, String what) {
        checks++;
        if (want != got) throw new AssertionError(what + ": want " + want + " got " + got);
    }

    private static void ok(boolean cond, String what) {
        checks++;
        if (!cond) throw new AssertionError(what);
    }

    private static void eqStr(String want, String got, String what) {
        checks++;
        if (want == null ? got != null : !want.equals(got)) {
            throw new AssertionError(what + ": want " + want + " got " + got);
        }
    }

    public static void main(String[] args) {
        // Scene defaults.
        eq(8, SceneTest.WORKERS, "workers 8");
        eqStr("5", SceneTest.BAND, "band 5GHz");
        ok(!SceneTest.WPA3, "WPA2 default");
        eq(80, SceneTest.effectiveBandwidthMhz(0), "auto bandwidth -> 80");
        eq(160, SceneTest.effectiveBandwidthMhz(160), "160 kept");
        eq(0, SceneTest.bandwidthIndex(0), "auto index");
        eq(160, SceneTest.bandwidthFromIndex(4), "160 from index");
        ok(SceneTest.isDfsFreq(5500), "5500 is DFS");
        ok(!SceneTest.isDfsFreq(5745), "5745 not DFS");
        eq(100, SceneTest.channelOfFreq(5500), "5500 = ch100");
        ok(SceneTest.dfsFreqCandidates(0).length >= 3, "dfs candidates");

        // Stage copy mirrors Scene.
        eqStr("DFS 信道扫描中…", SceneTest.Stage.STARTING_AP.label, "starting_ap copy");
        eqStr("正在校验文件差异…", SceneTest.Stage.VERIFYING.label, "verifying copy");
        ok(SceneTest.stageForPhase("verifying") == SceneTest.Stage.VERIFYING,
                "phase verifying");
        ok(SceneTest.stageForPhase("transferring") == SceneTest.Stage.TRANSFERRING,
                "phase transferring");

        // Passphrase 4-10 + derivation.
        ok(SceneTest.passphraseError("ab12") == null, "4 chars ok");
        ok(SceneTest.passphraseError("abcdefghij") == null, "10 chars ok");
        ok(SceneTest.passphraseError("abc") != null, "3 chars rejected");
        ok(SceneTest.passphraseError("abcdefghijk") != null, "11 chars rejected");
        ok(SceneTest.passphraseError("ab 12") != null, "space rejected");
        String derived = SceneTest.hotspotPassword("ab12");
        ok(derived.length() >= 8, "derived password >= 8");
        eqStr(derived, SceneTest.hotspotPassword("ab12"), "derivation deterministic");
        ok(!derived.equals(SceneTest.hotspotPassword("ab13")),
                "derivation depends on passphrase");
        eqStr("abcdefgh", SceneTest.hotspotPassword("abcdefgh"),
                "8-char passphrase used as-is");
        ok(SceneTest.passwordWasDerived("ab12"), "derived flag short");
        ok(!SceneTest.passwordWasDerived("abcdefgh"), "derived flag long");
        String ssid = SceneTest.ssidFor("ab12");
        ok(ssid.startsWith("DIRECT-"), "ssid DIRECT- prefixed");
        ok(ssid.length() <= 32, "ssid within limit");
        eqStr(ssid, SceneTest.ssidFor("ab12"), "ssid deterministic");
        // Live status under the input: count + derived preview, so a
        // filled box never reads as 0 characters.
        ok(SceneTest.passphraseStatus("").contains("当前 0 个"),
                "status empty count");
        ok(SceneTest.passphraseStatus("hhh").contains("当前 3 个"),
                "status short count");
        String status = SceneTest.passphraseStatus("hhhh");
        ok(status.contains("已填 4 个字符"), "status valid count");
        ok(status.contains(SceneTest.ssidFor("hhhh")),
                "status shows derived ssid");
        ok(status.contains(SceneTest.hotspotPassword("hhhh")),
                "status shows derived password");
        ok(SceneTest.passphraseStatus("  hhhh  ").contains("已填 4 个字符"),
                "status trims");
        ok(!ssid.equals(SceneTest.ssidFor("zz99")), "ssid depends on passphrase");

        // Diff decisions: only size+hash may skip.
        String sha = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        String other = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        ok(SceneTest.decide(100, sha, true, 100, sha, false, 0)
                == SceneTest.Diff.SKIP_IDENTICAL, "identical skips");
        ok(SceneTest.decide(100, sha, true, 100, other, false, 0)
                == SceneTest.Diff.TRANSFER, "same size diff hash transfers");
        ok(SceneTest.decide(100, null, true, 100, sha, false, 0)
                == SceneTest.Diff.TRANSFER, "no manifest hash cannot skip");
        ok(SceneTest.decide(100, sha, false, 0, null, true, 40)
                == SceneTest.Diff.RESUME_PARTIAL, "bitmap resumes");
        ok(SceneTest.decide(100, sha, false, 0, null, false, 0)
                == SceneTest.Diff.TRANSFER, "missing transfers");

        // Resume bitmap round-trip + accounting.
        long chunk = SceneTest.CHUNK_BYTES;
        SceneTest.ResumeBitmap bm = new SceneTest.ResumeBitmap(
                chunk * 3 + 10, chunk, sha);
        eq(4, bm.chunkCount(), "chunk count");
        bm.markDone(0);
        bm.markDone(2);
        eq(chunk * 2, bm.doneBytes(), "done bytes");
        eq(chunk, bm.contiguousPrefixBytes(), "contiguous prefix stops at gap");
        List<Integer> missing = bm.missingChunks();
        eq(2, missing.size(), "missing count");
        eq(1, missing.get(0), "missing first");
        eq(3, missing.get(1), "missing last");
        ok(!bm.complete(), "not complete");
        SceneTest.ResumeBitmap back = SceneTest.ResumeBitmap.decode(bm.encode());
        ok(back != null, "bitmap decodes");
        eq(bm.doneBytes(), back.doneBytes(), "bitmap round-trip bytes");
        ok(back.isDone(0) && back.isDone(2) && !back.isDone(1),
                "bitmap round-trip bits");
        ok(back.matches(chunk * 3 + 10, sha), "bitmap matches item");
        ok(!back.matches(chunk * 3 + 10, other), "bitmap rejects other hash");
        ok(!back.matches(123, sha), "bitmap rejects other size");
        ok(SceneTest.ResumeBitmap.decode("garbage") == null, "garbage rejected");
        ok(SceneTest.ResumeBitmap.decode(null) == null, "null rejected");
        bm.markDone(1);
        bm.markDone(3);
        ok(bm.complete(), "complete after all chunks");
        eq(chunk * 3 + 10, bm.contiguousPrefixBytes(), "full prefix");

        // Speed curve: peak + cumulative averages at marks.
        SceneTest.SpeedCurve curve = new SceneTest.SpeedCurve();
        long t0 = 1_000_000_000L;
        curve.sample(t0, 0);
        curve.sample(t0 + 1_000_000_000L, 10_000_000);   // 10 MB in 1s
        curve.sample(t0 + 2_000_000_000L, 50_000_000);   // +40 MB in 1s
        curve.sample(t0 + 4_000_000_000L, 90_000_000);   // +40 MB in 2s
        curve.sample(t0 + 5_000_000_000L, 100_000_000);
        ok(curve.peakBps() >= 39_000_000, "peak speed");
        double a10 = curve.avgBpsAtFraction(100_000_000, 0.10);
        ok(a10 > 9_000_000 && a10 < 11_000_000, "avg at 10%");
        double a50 = curve.avgBpsAtFraction(100_000_000, 0.50);
        ok(a50 > 24_000_000 && a50 < 26_000_000, "avg at 50%");
        double a90 = curve.avgBpsAtFraction(100_000_000, 0.90);
        ok(a90 > 22_000_000 && a90 < 23_000_000, "avg at 90%");
        ok(curve.avgBpsAtFraction(200_000_000, 0.90) < 0,
                "unreached mark is -1");

        // Report formatting carries every required field.
        SceneTest.Report r = new SceneTest.Report();
        r.sending = false;
        r.ok = true;
        r.message = "完成";
        r.totalBytes = 100_000_000;
        r.movedBytes = 90_000_000;
        r.skippedBytes = 10_000_000;
        r.resumedBytes = 5_000_000;
        r.fileCount = 3;
        r.seconds = 5;
        r.peakBps = 40_000_000;
        r.avg10Bps = a10;
        r.avg50Bps = a50;
        r.avg90Bps = a90;
        r.bandwidthPrefMhz = 0;
        r.linkActual = "实际 5GHz（5500MHz）· ch100";
        r.bandwidthNote = "已请求 DFS 信道，宽度由系统决定";
        r.destDir = "/storage/emulated/0/Download/ShareBridge";
        String text = SceneTest.formatReport(r);
        ok(text.contains("Scene 测试报告"), "report title");
        ok(text.contains("平均速度"), "report avg");
        ok(text.contains("峰值速度"), "report peak");
        ok(text.contains("10%") && text.contains("50%") && text.contains("90%"),
                "report curve points");
        ok(text.contains("workers 8"), "report workers");
        ok(text.contains("跳过"), "report skipped");
        ok(text.contains("续传复用"), "report resumed");
        ok(text.contains("5500MHz"), "report link actual");
        ok(text.contains("Downloads/ShareBridge")
                || text.contains("Download/ShareBridge"), "report dest");
        ok(text.contains("关闭 Wi-Fi 和蓝牙"), "report full-speed hint");

        // Unknown link facts are stated, not invented.
        r.linkActual = "";
        ok(SceneTest.formatReport(r).contains("读不到实际频段"),
                "report admits unknown link");

        ok(SceneTest.parameterRows().length >= 10, "parameter rows");

        // One-tap app diff decisions.
        ok(SceneTest.decideApp(false, 0, 10, true, false)
                == SceneTest.AppDiff.TRANSFER_INSTALL, "not installed installs");
        ok(SceneTest.decideApp(true, 9, 10, true, false)
                == SceneTest.AppDiff.TRANSFER_UPDATE, "older updates");
        ok(SceneTest.decideApp(true, 10, 10, true, false)
                == SceneTest.AppDiff.TRANSFER_DATA_DIFF,
                "same version + data diffs at file level");
        ok(SceneTest.decideApp(true, 10, 10, false, false)
                == SceneTest.AppDiff.SKIP_IDENTICAL,
                "same version no data skips");
        ok(SceneTest.decideApp(true, 10, 10, true, true)
                == SceneTest.AppDiff.SKIP_SAME_VERSION,
                "opt-in same-version skip");
        ok(SceneTest.decideApp(true, 11, 10, true, false)
                == SceneTest.AppDiff.TRANSFER_DOWNGRADE, "newer warns downgrade");
        ok(SceneTest.decideApp(true, 10, 0, true, false)
                == SceneTest.AppDiff.TRANSFER_UNKNOWN, "unknown version transfers");
        ok(SceneTest.appSkipsTransfer(SceneTest.AppDiff.SKIP_IDENTICAL),
                "skip identical skips bytes");
        ok(!SceneTest.appSkipsTransfer(SceneTest.AppDiff.TRANSFER_DATA_DIFF),
                "data diff moves bytes");
        ok(SceneTest.appDiffLabel(SceneTest.AppDiff.SKIP_SAME_VERSION)
                .contains("跳过"), "skip label");
        ok(SceneTest.stageForPhase("installing") == SceneTest.Stage.INSTALLING,
                "installing stage");
        ok(SceneTest.stageForPhase("restoring") == SceneTest.Stage.RESTORING,
                "restoring stage");

        // App outcome folds into the report.
        r.appCount = 3;
        r.appInstallOk = 2;
        r.appInstallFail = 0;
        r.appRestoreOk = 1;
        r.appRestorePartial = 1;
        r.appRestoreFail = 0;
        r.appSkipped = 1;
        r.appLines = "示例应用：安装成功";
        String appText = SceneTest.formatReport(r);
        ok(appText.contains("一键传输应用：3 个"), "report app count");
        ok(appText.contains("安装成功 2"), "report install ok");
        ok(appText.contains("部分还原 1"), "report restore partial");
        ok(appText.contains("跳过 1"), "report app skipped");
        ok(appText.contains("示例应用：安装成功"), "report app lines");
        System.out.println("SceneTestTest OK (" + checks + " checks)");
    }
}
