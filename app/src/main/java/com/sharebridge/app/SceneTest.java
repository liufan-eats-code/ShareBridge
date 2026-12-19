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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Pure logic for the 「Scene 测试」benchmark section, which mirrors the
 * Scene FastShare defaults so the user can A/B the two on real devices:
 * Direct hotspot, 5GHz, bandwidth Auto (resolves toward 80MHz), WPA2,
 * a 4-10 character passphrase （暗号）, 8 receiver workers pulling,
 * no compression, size + SHA-256 verification, diff-only transfer,
 * resumable chunks, landing in Downloads/ShareBridge.
 *
 * No Android types here: diff decisions, the resume bitmap, passphrase
 * derivation, parameter mapping and report formatting are host-testable.
 * The Android plumbing lives in MainActivity / DirectHotspot /
 * SceneTransferService; the data path lives in TransferEngine scene mode.
 */
public final class SceneTest {
    private SceneTest() {}

    // ------------------------------------------------------- Scene defaults

    /** Scene pull-start hard-codes workers:8 on the receiver. */
    public static final int WORKERS = 8;
    /** Scene share-start band:5. */
    public static final String BAND = "5";
    /** Scene securityType is effectively always wpa2 in the analysed build. */
    public static final boolean WPA3 = false;
    /** Bandwidth choices offered by Scene (0 = Auto). */
    public static final int[] BANDWIDTH_VALUES = {0, 20, 40, 80, 160};
    public static final String[] BANDWIDTH_LABELS = {"Auto", "20MHz", "40MHz", "80MHz", "160MHz"};
    /** Scene Auto bandwidth resolves/falls back to 80MHz. */
    public static final int AUTO_BANDWIDTH_MHZ = 80;
    /** Fixed scene chunk size: the resume-bitmap granularity. */
    public static final long CHUNK_BYTES = 4L << 20;
    public static final int PASSPHRASE_MIN = 4;
    public static final int PASSPHRASE_MAX = 10;

    public static int bandwidthIndex(int mhz) {
        for (int i = 0; i < BANDWIDTH_VALUES.length; i++) {
            if (BANDWIDTH_VALUES[i] == mhz) return i;
        }
        return 0;
    }

    public static int bandwidthFromIndex(int i) {
        return BANDWIDTH_VALUES[Math.max(0, Math.min(BANDWIDTH_VALUES.length - 1, i))];
    }

    /** Effective width we ask the radio for; Auto maps to Scene's 80MHz. */
    public static int effectiveBandwidthMhz(int prefMhz) {
        return prefMhz <= 0 ? AUTO_BANDWIDTH_MHZ : prefMhz;
    }

    public static String bandwidthLabel(int prefMhz) {
        return prefMhz <= 0 ? "Auto（对标解析 80MHz）" : prefMhz + "MHz";
    }

    /**
     * DFS channel centre frequencies (MHz) worth asking for first, widest
     * clean block first. {@code cmd wifi ... -f <freq>} can request a
     * channel frequency even though it has no width knob; the framework
     * still decides the actual width, which the report states honestly.
     * 5500/5580/5660 are DFS (UNII-2C), 5745 is UNII-3 non-DFS fallback.
     */
    public static int[] dfsFreqCandidates(int prefMhz) {
        int w = effectiveBandwidthMhz(prefMhz);
        if (w >= 160) return new int[]{5500, 5580, 5745};
        if (w >= 80) return new int[]{5500, 5580, 5660, 5745};
        if (w >= 40) return new int[]{5510, 5590, 5670, 5755};
        return new int[]{5500, 5600, 5745};
    }

    /** True for 5GHz DFS frequencies (UNII-2A/2C), where radar scan applies. */
    public static boolean isDfsFreq(int freqMhz) {
        return (freqMhz >= 5260 && freqMhz <= 5320)
                || (freqMhz >= 5500 && freqMhz <= 5720);
    }

    /** Channel number for a 5GHz centre frequency, or -1 when unknown. */
    public static int channelOfFreq(int freqMhz) {
        if (freqMhz >= 5000 && freqMhz < 5900 && (freqMhz - 5000) % 5 == 0) {
            return (freqMhz - 5000) / 5;
        }
        if (freqMhz >= 2412 && freqMhz <= 2472 && (freqMhz - 2412) % 5 == 0) {
            return (freqMhz - 2412) / 5 + 1;
        }
        return -1;
    }

    // ------------------------------------------------------------- stages

    /** Scene state-machine stages, with Scene's own Chinese copy. */
    public enum Stage {
        IDLE("idle", "待开始"),
        PREPARING("preparing", "准备中…"),
        STARTING_AP("starting_ap", "DFS 信道扫描中…"),
        STANDBY("standby", "等待连接…"),
        CONFIRMING("confirming", "等待对方确认…"),
        VERIFYING("verifying", "正在校验文件差异…"),
        TRANSFERRING("transferring", "传输中…"),
        INSTALLING("installing", "正在安装应用…"),
        RESTORING("restoring", "正在还原应用数据…"),
        VERIFY_DONE("verifying_done", "校验完成"),
        DONE("done", "完成"),
        STOPPED("stopped", "已停止");

        public final String id;
        public final String label;
        Stage(String id, String label) { this.id = id; this.label = label; }
    }

    /** Maps a TransferEngine phase string onto the Scene stage copy. */
    public static Stage stageForPhase(String phase) {
        if (phase == null) return Stage.PREPARING;
        if ("waiting".equals(phase) || "connecting".equals(phase)) return Stage.STANDBY;
        if ("peer-request".equals(phase) || "confirm".equals(phase)) return Stage.CONFIRMING;
        if ("verifying".equals(phase)) return Stage.VERIFYING;
        if ("sending".equals(phase) || "transferring".equals(phase)) return Stage.TRANSFERRING;
        if ("installing".equals(phase)) return Stage.INSTALLING;
        if ("restoring".equals(phase)) return Stage.RESTORING;
        if ("preparing".equals(phase)) return Stage.PREPARING;
        return Stage.PREPARING;
    }

    // ---------------------------------------------------------- passphrase

    /** Scene passphrase rule: 4-10 characters, same on both ends. */
    public static String passphraseError(String pass) {
        if (pass == null || pass.length() < PASSPHRASE_MIN
                || pass.length() > PASSPHRASE_MAX) {
            return "暗号需 4–10 个字符（当前 "
                    + (pass == null ? 0 : pass.length()) + " 个），两端须相同";
        }
        for (int i = 0; i < pass.length(); i++) {
            char c = pass.charAt(i);
            if (c < 0x21 || c > 0x7E) {
                return "暗号只能用可打印 ASCII 且不能有空格（字母、数字、符号）";
            }
        }
        return null;
    }

    private static String sha256Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return Fmt.hex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            // SHA-256 is guaranteed on Android/JVM; fall back to a stable mix.
            int h = s.hashCode();
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < 16; i++) {
                h = h * 31 + i;
                b.append(String.format(Locale.US, "%02x", h & 0xFF));
            }
            return b.toString();
        }
    }

    /**
     * Hotspot password derived from the passphrase. WPA needs at least 8
     * characters, so a 4-7 char 暗号 is padded with a deterministic suffix
     * both ends can compute; an 8-10 char 暗号 is used as-is. The derived
     * value is shown on screen, never silently substituted.
     */
    /** Live hint under the 暗号 input: character count plus, once valid,
     *  the derived hotspot name/password preview, so the user can see the
     *  box they typed in is the one being read. */
    public static String passphraseStatus(String pass) {
        String p = pass == null ? "" : pass.trim();
        String err = passphraseError(p);
        if (err != null) return err;
        return "已填 " + p.length() + " 个字符 · 热点名 " + ssidFor(p)
                + " · 热点密码 " + hotspotPassword(p)
                + (passwordWasDerived(p)
                        ? "（暗号不足 8 位，已派生补齐，两端自动一致）"
                        : "（暗号即热点密码）")
                + " · 配对码即暗号";
    }

    public static String hotspotPassword(String passphrase) {
        String p = passphrase == null ? "" : passphrase;
        if (p.length() >= 8) return p;
        String suffix = sha256Hex("sharebridge/scene/pass|" + p).substring(0, 8);
        String out = p + "-" + suffix;
        return out.length() > 63 ? out.substring(0, 63) : out;
    }

    /** True when the hotspot password differs from the raw 暗号. */
    public static boolean passwordWasDerived(String passphrase) {
        return passphrase == null || passphrase.length() < 8;
    }

    /**
     * Deterministic hotspot SSID for a passphrase, so the receiver only
     * needs the 暗号. DIRECT- prefixed so the normal-tier P2P group name
     * and the privileged cmd-wifi SSID are the very same string.
     */
    public static String ssidFor(String passphrase) {
        String tag = sha256Hex("sharebridge/scene/ssid|"
                + (passphrase == null ? "" : passphrase)).substring(0, 6)
                .toUpperCase(Locale.US);
        return "DIRECT-SB-SCENE-" + tag;
    }

    // ------------------------------------------------------------ diff rule

    public enum Diff {
        /** Same name + size + SHA-256 already on disk: skip entirely. */
        SKIP_IDENTICAL,
        /** A resumable .part bitmap covers part of the file. */
        RESUME_PARTIAL,
        /** Must transfer (missing, different, or unverifiable). */
        TRANSFER
    }

    /**
     * Diff decision for one manifest item. Only a matching SHA-256 may
     * skip an existing file; same size alone proves nothing. A resume
     * bitmap is only honoured when it was recorded for the same size and
     * chunking (checked by {@link ResumeBitmap#matches}).
     */
    public static Diff decide(long size, String manifestSha,
                              boolean destExists, long destSize, String destSha,
                              boolean resumeUsable, long resumedBytes) {
        if (destExists && destSize == size && manifestSha != null
                && destSha != null && manifestSha.equalsIgnoreCase(destSha)) {
            return Diff.SKIP_IDENTICAL;
        }
        if (resumeUsable && resumedBytes > 0 && resumedBytes < size) {
            return Diff.RESUME_PARTIAL;
        }
        if (resumeUsable && size > 0 && resumedBytes >= size) {
            // Bitmap says every chunk landed but the file was never
            // renamed (crash before verify): still needs the SHA check,
            // which the caller runs without moving bytes.
            return Diff.RESUME_PARTIAL;
        }
        return Diff.TRANSFER;
    }

    // ------------------------------------------------------- app diff rule

    /** Per-app decision at manifest time (Scene one-tap app transfer). */
    public enum AppDiff {
        /** Not installed locally: transfer, install, restore data. */
        TRANSFER_INSTALL,
        /** Installed older version: transfer, update-install, restore. */
        TRANSFER_UPDATE,
        /** Same version but bundle carries data: file-level diff decides
         *  which bytes move; install + restore still run. */
        TRANSFER_DATA_DIFF,
        /** Same version, no data dirs: nothing to move or restore. */
        SKIP_IDENTICAL,
        /** Same version + data, user opted to skip same-version apps. */
        SKIP_SAME_VERSION,
        /** Local version is newer: transfer, but install may be refused
         *  as a downgrade (privileged tiers pass -d). */
        TRANSFER_DOWNGRADE,
        /** Sender version unknown (older peer, no APP line): transfer. */
        TRANSFER_UNKNOWN
    }

    /**
     * App-level diff. Version equality alone never proves data equality,
     * so a same-version app carrying data dirs still transfers at
     * file-level diff granularity (identical files skipped by hash in
     * the stable staging dir) unless the user explicitly opted to skip
     * same-version apps. Only a same-version, data-less bundle is
     * skipped automatically.
     */
    public static AppDiff decideApp(boolean installed, long localVersionCode,
                                    long incomingVersionCode,
                                    boolean hasDataDirs,
                                    boolean skipSameVersion) {
        if (incomingVersionCode <= 0) return AppDiff.TRANSFER_UNKNOWN;
        if (!installed) return AppDiff.TRANSFER_INSTALL;
        if (localVersionCode < incomingVersionCode) return AppDiff.TRANSFER_UPDATE;
        if (localVersionCode > incomingVersionCode) return AppDiff.TRANSFER_DOWNGRADE;
        if (!hasDataDirs) return AppDiff.SKIP_IDENTICAL;
        return skipSameVersion ? AppDiff.SKIP_SAME_VERSION
                : AppDiff.TRANSFER_DATA_DIFF;
    }

    public static boolean appSkipsTransfer(AppDiff d) {
        return d == AppDiff.SKIP_IDENTICAL || d == AppDiff.SKIP_SAME_VERSION;
    }

    /** One-line manifest-stage explanation shown per app. */
    public static String appDiffLabel(AppDiff d) {
        switch (d) {
            case TRANSFER_INSTALL: return "将传输 · 本机未安装，传完安装并还原数据";
            case TRANSFER_UPDATE: return "将传输 · 本机版本较旧，传完更新安装并还原数据";
            case TRANSFER_DATA_DIFF:
                return "将传输差异 · 同版本已安装，相同文件按哈希跳过，"
                        + "只传变化文件，传完安装并还原数据";
            case SKIP_IDENTICAL: return "跳过 · 同版本已安装且无数据目录，无需传输";
            case SKIP_SAME_VERSION:
                return "跳过 · 同版本已安装（你已开启同版本跳过，数据差异不传输）";
            case TRANSFER_DOWNGRADE:
                return "将传输 · 本机版本更新，降级安装可能被系统拒绝"
                        + "（ADB/Root 带 -d，普通档大概率失败）";
            default: return "将传输 · 对方未提供版本信息，无法预判差异";
        }
    }

    // --------------------------------------------------------- resume bitmap

    /**
     * Chunk bitmap for one resumable file, persisted as a small text
     * sidecar next to the .part file:
     * {@code SBSCENE1 <size> <chunkBytes> <sha256|-> <hexBitmap>}.
     * Bit i set = chunk i fully written. Pure value object; the caller
     * owns file IO so this stays host-testable.
     */
    public static final class ResumeBitmap {
        public final long size;
        public final long chunkBytes;
        public final String sha256;
        private final byte[] bits;

        public ResumeBitmap(long size, long chunkBytes, String sha256) {
            this.size = Math.max(0, size);
            this.chunkBytes = chunkBytes > 0 ? chunkBytes : CHUNK_BYTES;
            this.sha256 = sha256;
            this.bits = new byte[(chunkCount() + 7) / 8];
        }

        private ResumeBitmap(long size, long chunkBytes, String sha256, byte[] bits) {
            this.size = size;
            this.chunkBytes = chunkBytes;
            this.sha256 = sha256;
            this.bits = bits;
        }

        public int chunkCount() {
            if (size <= 0) return 0;
            long n = (size + chunkBytes - 1) / chunkBytes;
            return n > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) n;
        }

        public long chunkStart(int i) { return i * chunkBytes; }

        public long chunkLength(int i) {
            long start = chunkStart(i);
            return Math.max(0, Math.min(chunkBytes, size - start));
        }

        public synchronized boolean isDone(int i) {
            if (i < 0 || i >= chunkCount()) return false;
            return (bits[i >> 3] & (1 << (i & 7))) != 0;
        }

        public synchronized void markDone(int i) {
            if (i < 0 || i >= chunkCount()) return;
            bits[i >> 3] |= (byte) (1 << (i & 7));
        }

        /** Bytes already on disk according to the bitmap. */
        public synchronized long doneBytes() {
            long total = 0;
            int n = chunkCount();
            for (int i = 0; i < n; i++) if (isDone(i)) total += chunkLength(i);
            return total;
        }

        public synchronized boolean complete() {
            int n = chunkCount();
            for (int i = 0; i < n; i++) if (!isDone(i)) return false;
            return true;
        }

        /** Indices of chunks still missing, in order. */
        public synchronized List<Integer> missingChunks() {
            List<Integer> out = new ArrayList<>();
            int n = chunkCount();
            for (int i = 0; i < n; i++) if (!isDone(i)) out.add(i);
            return out;
        }

        /**
         * Length of the contiguous completed prefix in bytes. The
         * receiver's streaming SHA-256 can digest exactly this much of
         * the .part file while later chunks are still in flight.
         */
        public synchronized long contiguousPrefixBytes() {
            long total = 0;
            int n = chunkCount();
            for (int i = 0; i < n; i++) {
                if (!isDone(i)) break;
                total += chunkLength(i);
            }
            return total;
        }

        /** Whether this bitmap may resume a manifest item. */
        public boolean matches(long itemSize, String itemSha) {
            if (size != itemSize) return false;
            if (sha256 != null && itemSha != null
                    && !sha256.equalsIgnoreCase(itemSha)) return false;
            return true;
        }

        public synchronized String encode() {
            return "SBSCENE1 " + size + " " + chunkBytes + " "
                    + (sha256 == null ? "-" : sha256) + " " + Fmt.hex(bits);
        }

        /** Parses a sidecar line; null when malformed or inconsistent. */
        public static ResumeBitmap decode(String line) {
            if (line == null) return null;
            String[] p = line.trim().split(" ");
            if (p.length != 5 || !"SBSCENE1".equals(p[0])) return null;
            try {
                long size = Long.parseLong(p[1]);
                long chunk = Long.parseLong(p[2]);
                if (size < 0 || chunk <= 0) return null;
                String sha = "-".equals(p[3]) ? null : p[3];
                if (sha != null && sha.length() != 64) return null;
                byte[] bits = unhex(p[4]);
                if (bits == null) return null;
                ResumeBitmap bm = new ResumeBitmap(size, chunk, sha, bits);
                if (bits.length != (bm.chunkCount() + 7) / 8) return null;
                // Mask stray bits past the last chunk so doneBytes and
                // complete() cannot be fooled by a hand-edited sidecar.
                int extra = bits.length * 8 - bm.chunkCount();
                if (extra > 0 && bits.length > 0) {
                    bits[bits.length - 1] &= (byte) (0xFF >>> extra);
                }
                return bm;
            } catch (NumberFormatException e) {
                return null;
            }
        }

        private static byte[] unhex(String s) {
            if (s.length() % 2 != 0) return null;
            byte[] out = new byte[s.length() / 2];
            for (int i = 0; i < out.length; i++) {
                int hi = Character.digit(s.charAt(i * 2), 16);
                int lo = Character.digit(s.charAt(i * 2 + 1), 16);
                if (hi < 0 || lo < 0) return null;
                out[i] = (byte) ((hi << 4) | lo);
            }
            return out;
        }
    }

    // ----------------------------------------------------------- speed curve

    /**
     * Timestamped byte samples for the test report: peak instantaneous
     * speed plus average speed up to the 10% / 50% / 90% marks, which is
     * where a "gets slower over time" curve shows up.
     */
    public static final class SpeedCurve {
        private final List<long[]> samples = new ArrayList<>(); // {nanos, bytes}
        private double peakBps;

        public synchronized void sample(long nanos, long bytes) {
            if (!samples.isEmpty()) {
                long[] last = samples.get(samples.size() - 1);
                if (nanos <= last[0]) return;
                double dt = (nanos - last[0]) / 1e9;
                if (dt >= 0.2 && bytes > last[1]) {
                    double inst = (bytes - last[1]) / dt;
                    if (inst > peakBps) peakBps = inst;
                }
                if (bytes < last[1]) return;
            }
            samples.add(new long[]{nanos, bytes});
        }

        public synchronized double peakBps() { return peakBps; }

        public synchronized int sampleCount() { return samples.size(); }

        /**
         * Average bytes/sec from the first sample until {@code total*fraction}
         * bytes had moved, or -1 when that mark was never reached.
         */
        public synchronized double avgBpsAtFraction(long total, double fraction) {
            if (samples.size() < 2 || total <= 0) return -1;
            long target = (long) (total * fraction);
            long t0 = samples.get(0)[0];
            long b0 = samples.get(0)[1];
            for (long[] s : samples) {
                if (s[1] >= target) {
                    double dt = (s[0] - t0) / 1e9;
                    if (dt <= 0) return -1;
                    return (s[1] - b0) / dt;
                }
            }
            return -1;
        }
    }

    // ---------------------------------------------------------------- report

    /** Everything the result page / copied report needs, pre-formatted. */
    public static final class Report {
        public boolean sending;
        public boolean ok;
        public String message = "";
        public long totalBytes;
        public long movedBytes;
        public long skippedBytes;
        public long resumedBytes;
        public int fileCount;
        public int workers = WORKERS;
        public double seconds;
        public double peakBps;
        public double avg10Bps = -1;
        public double avg50Bps = -1;
        public double avg90Bps = -1;
        public int bandwidthPrefMhz;
        /** Actual radio facts when readable; empty = 明示读不到. */
        public String linkActual = "";
        public String bandwidthNote = "";
        public String degradedNote = "";
        public String destDir = "";
        // One-tap app transfer outcome (appCount 0 = not an app session).
        public int appCount;
        public int appInstallOk;
        public int appInstallFail;
        public int appRestoreOk;
        public int appRestorePartial;
        public int appRestoreFail;
        public int appSkipped;
        /** Per-app detail lines, appended verbatim when present. */
        public String appLines = "";

        public double avgBps() {
            return seconds > 0 ? movedBytes / seconds : 0;
        }
    }

    private static String speedOrDash(double bps) {
        return bps > 0 ? Fmt.speed(bps) : "—（未达到该进度点）";
    }

    /** Plain-text test report, suitable for one-tap copy/paste. */
    public static String formatReport(Report r) {
        StringBuilder b = new StringBuilder();
        b.append("ShareBridge Scene 测试报告（对标 Scene FastShare）\n");
        b.append("方向：").append(r.sending ? "发送" : "接收")
                .append(" · 结果：").append(r.ok ? "成功" : "未完成");
        if (r.message != null && !r.message.isEmpty()) {
            b.append(" · ").append(r.message);
        }
        b.append('\n');
        b.append("文件：").append(r.fileCount).append(" 个 · 总大小 ")
                .append(Fmt.bytes(r.totalBytes))
                .append(" · 实际传输 ").append(Fmt.bytes(r.movedBytes)).append('\n');
        b.append("用时：").append(String.format(Locale.US, "%.1f", r.seconds))
                .append(" 秒 · 平均速度 ").append(Fmt.speed(r.avgBps()))
                .append(" · 峰值速度 ").append(speedOrDash(r.peakBps)).append('\n');
        b.append("速度曲线（累计均速）：10% ").append(speedOrDash(r.avg10Bps))
                .append(" · 50% ").append(speedOrDash(r.avg50Bps))
                .append(" · 90% ").append(speedOrDash(r.avg90Bps)).append('\n');
        b.append("参数：Direct 热点 · 5GHz · 带宽 ").append(bandwidthLabel(r.bandwidthPrefMhz))
                .append(" · WPA2 · workers ").append(r.workers)
                .append(" · 无压缩直写 · 大小+SHA-256 校验\n");
        b.append("实际链路：").append(r.linkActual == null || r.linkActual.isEmpty()
                ? "读不到实际频段/信道/带宽（系统未提供）" : r.linkActual).append('\n');
        if (r.bandwidthNote != null && !r.bandwidthNote.isEmpty()) {
            b.append("带宽下发：").append(r.bandwidthNote).append('\n');
        }
        b.append("只传差异：跳过 ").append(Fmt.bytes(r.skippedBytes))
                .append(" · 续传复用 ").append(Fmt.bytes(r.resumedBytes)).append('\n');
        if (r.destDir != null && !r.destDir.isEmpty()) {
            b.append("落盘目录：").append(r.destDir).append('\n');
        }
        if (r.appCount > 0) {
            b.append("一键传输应用：").append(r.appCount).append(" 个 · 安装成功 ")
                    .append(r.appInstallOk).append(" · 安装失败 ")
                    .append(r.appInstallFail).append(" · 数据还原成功 ")
                    .append(r.appRestoreOk).append(" · 部分还原 ")
                    .append(r.appRestorePartial).append(" · 还原失败 ")
                    .append(r.appRestoreFail).append(" · 跳过 ")
                    .append(r.appSkipped).append('\n');
            if (r.appLines != null && !r.appLines.isEmpty()) {
                b.append(r.appLines).append('\n');
            }
        }
        if (r.degradedNote != null && !r.degradedNote.isEmpty()) {
            b.append("降级说明：").append(r.degradedNote).append('\n');
        }
        b.append("提示：发送端关闭 Wi-Fi 和蓝牙、两台靠近，热点才能全速。");
        return b.toString();
    }

    /** Parameter table shown on the section page, one row per Scene value. */
    public static String[][] parameterRows() {
        return new String[][]{
            {"模式", "Direct 热点（默认）"},
            {"频段", "5GHz（特权档 cmd wifi -b 5；普通档 P2P 请求 5GHz）"},
            {"带宽", "Auto / 20 / 40 / 80 / 160MHz，尽力真下发，失败明示回退"},
            {"加密", "WPA2"},
            {"暗号", "4–10 字，两端相同；热点密码不足 8 位时派生补齐并明示"},
            {"并发", "接收端 8 workers 拉取，长连接复用"},
            {"数据", "无压缩直写，预分配，大缓冲，去中途 fsync"},
            {"校验", "大小 + SHA-256，边传边算，完成后只比对"},
            {"差异", "只传差异：同名同大小同哈希跳过"},
            {"续传", ".part 位图续传，断开重连只补缺失 chunk"},
            {"落盘", "Downloads/ShareBridge"},
            {"应用", "一键传输应用：差异跳过、装好立刻还原数据与软链"},
            {"保活", "前台服务 + WakeLock + Wi-Fi 低延迟锁，离开界面继续传"},
        };
    }
}
