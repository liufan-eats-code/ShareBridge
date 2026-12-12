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

import android.Manifest;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.Map;

public class MainActivity extends Activity {
    /** Guards concurrent self-tests; a finished run can be started again. */
    private boolean selfTestRunning = false;
    private static final int REQ_PICK = 41;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private FrameLayout root;
    private LinearLayout content;
    private ScrollView scroller;
    private DialView dial;
    private SegmentBar segBar;
    private TextView speedText, etaText, phaseText;
    // Live progress panel shared by LAN transfer and self-test.
    private TextView fileNowText, fileCountText, byteNowText, filePctText;
    private SegmentBar fileBar;
    private WifiManager.MulticastLock mcastLock;

    private TransferEngine.Share share;
    private TransferEngine.Pull pull;
    private Thread shareThread, pullThread;
    private final List<Source> picked = new ArrayList<>();
    private final List<TransferEngine.Item> activeItems = new ArrayList<>();

    private final Map<String, Discovered> discovered = new LinkedHashMap<>();
    private DatagramSocket beaconSocket;
    private boolean discovering;

    private String deviceName;
    private String saveRoot;
    /** User-visible destination for the current receive (may differ from the writable temp dir). */
    private File lastLogicalSaveDir;
    /** Folder picked on the confirm screen for this one transfer. */
    private String perTransferDir;
    private static final int REQ_SAVE_GLOBAL = 42;
    private static final int REQ_SAVE_ONCE = 43;
    private String lastResult;

    // --- settings (persisted in SharedPreferences) ---
    /** 0 = auto, otherwise the fixed per-file connection count. */
    private int connSetting = 0;
    private boolean selfTestEnabled = false;
    /** Self-test payload size in MB; 64-bit so multi-GB sizes are allowed. */
    private long selfTestMb = 8;
    private android.content.SharedPreferences prefs;
    private static final String PREF = "sharebridge";

    private static final class Discovered {
        String code, name;
        int port;
        String host;
        long seenAt;
        int count;
        Discovered(String code, String name, int port, String host, int count) {
            this.code = code; this.name = name; this.port = port; this.host = host; this.count = count;
            this.seenAt = System.currentTimeMillis();
        }
    }

    // ------------------------------------------------------------- lifecycle

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Window w = getWindow();
        w.setStatusBarColor(Theme.BG);
        w.setNavigationBarColor(Theme.BG);
        if (Build.VERSION.SDK_INT >= 30) {
            w.setNavigationBarContrastEnforced(false);
        }
        w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 23) {
            w.getDecorView().setSystemUiVisibility(0);
        }
        deviceName = Build.MANUFACTURER + " " + Build.MODEL;
        prefs = getSharedPreferences(PREF, MODE_PRIVATE);
        connSetting = readInt("conns", 0);
        selfTestEnabled = prefs.getBoolean("selftest_on", false);
        selfTestMb = readLong("selftest_mb", 8L);
        // Old builds wrote multi-GB self-test payloads into internal cache,
        // which some systems count as app data; clear it on every cold start.
        new Thread(new Runnable() {
            @Override public void run() {
                File stale = new File(getCacheDir(), "selftest");
                if (stale.exists()) SelfTest.cleanup(stale);
            }
        }, "stale-clean").start();
        File ext = getExternalFilesDir(null);
        saveRoot = new File(ext == null ? getFilesDir() : ext, "received").getAbsolutePath();
        refreshSaveRoot();
        buildShell();
        showHome();
        startDiscovery();

        // Fully automated verification path: am start ... --ez selftest true
        Intent it = getIntent();
        if (it != null) {
            boolean want = it.getBooleanExtra("selftest", false) || selfTestEnabled;
            if (want) {
                final long mb = Math.max(1, it.getIntExtra("selftest_mb", (int) Math.min(Integer.MAX_VALUE, selfTestMb)));
                ui.postDelayed(new Runnable() {
                    @Override public void run() { runSelfTest(mb); }
                }, 500);
            }
        }
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        stopDiscovery();
        if (share != null) share.cancel();
        if (pull != null) pull.cancel();
    }

    private void buildShell() {
        root = new FrameLayout(this);
        root.addView(new Backdrop(this), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        scroller = new ScrollView(this);
        scroller.setFillViewport(true);
        scroller.setClipToPadding(false);
        content = Ui.column(this);
        int pad = Theme.dp(this, 22);
        content.setPadding(pad, Theme.dp(this, 26), pad, Theme.dp(this, 40));
        scroller.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroller, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
    }

    private void clear() {
        content.removeAllViews();
        dial = null; segBar = null; speedText = null; etaText = null; phaseText = null;
        fileNowText = null; fileCountText = null; byteNowText = null; filePctText = null; fileBar = null;
    }

    private void swap(View v) {
        content.removeAllViews();
        content.addView(v);
        v.setAlpha(0f);
        v.setTranslationY(Theme.dp(this, 14));
        v.animate().alpha(1f).translationY(0).setDuration(260).start();
    }

    // ----------------------------------------------------------------- header

    private View header(String subtitle, final Runnable onBack) {
        LinearLayout h = Ui.row(this);
        h.setGravity(Gravity.CENTER_VERTICAL);

        if (onBack != null) {
            TextView back = Ui.text(this, "←", 22, Theme.TEXT_DIM, Theme.body());
            int s = Theme.dp(this, 20);
            back.setPadding(0, 0, Theme.dp(this, 8), 0);
            back.setClickable(true);
            back.setOnClickListener(v -> onBack.run());
            h.addView(back);
        }

        LinearLayout col = Ui.column(this);
        TextView brand = Ui.text(this, "ShareBridge", 15, Theme.TEXT, Theme.display());
        brand.setLetterSpacing(0.02f);
        brand.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) { runSelfTest(selfTestMb); return true; }
        });
        col.addView(brand);
        if (subtitle != null) {
            TextView s = Ui.text(this, subtitle, 11, Theme.TEXT_MUTE, Theme.mono());
            s.setLetterSpacing(0.08f);
            col.addView(s);
        }
        h.addView(col);

        h.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));

        String ip = Fmt.localIpv4();
        TextView chip = Ui.chip(this, ip == null ? "离线" : ip, ip == null ? Theme.AMBER : Theme.TEXT_DIM);
        h.addView(chip);
        return h;
    }

    /** Self-test work dir on external app storage: big payloads don't fill /data cache. */
    private File selfTestDir() {
        File ext = getExternalFilesDir(null);
        return new File(ext == null ? getFilesDir() : ext, "selftest");
    }

    /** Hidden diagnostics: long-press the header title to run the loopback self test. */
    private void runSelfTest(final long mb) {
        if (selfTestRunning) {
            toast("自检正在运行，请稍候…");
            return;
        }
        // Only the device's own free space bounds the payload; no arbitrary cap.
        long bytes = mb * 1024L * 1024L;
        File dir = selfTestDir();
        long usable = dir.getUsableSpace();
        long need = bytes + (64L * 1024 * 1024); // payload + receiver copy
        if (usable > 0 && need > usable) {
            toast("空间不足：" + sizeText(mb) + " 需要约 " + Fmt.bytes(need)
                    + "，当前可用 " + Fmt.bytes(usable));
            return;
        }
        selfTestRunning = true;
        SelfTest.progress = "";
        toast("开始自检：" + sizeText(mb) + " 回环传输…");
        lastResult = "自检进行中：" + sizeText(mb);
        // Never stack payloads: drop leftovers from a previous crashed/killed run
        // before the new run creates its file.
        SelfTest.cleanup(new File(getCacheDir(), "selftest"), dir);
        showSelfTestProgress(mb);
        final CountDownLatch latch = new CountDownLatch(1);
        new Thread(new Runnable() {
            @Override public void run() {
                SelfTest.run(dir, mb, connSetting, latch);
            }
        }, "selftest-run").start();
        // Surface live progress on the home screen so a big run never looks hung.
        final Runnable poll = new Runnable() {
            @Override public void run() {
                if (!selfTestRunning) return;
                if (!lastResult.startsWith("自检进行中")) {
                    // keep the status card text in sync while hashing/transferring
                    lastResult = "自检进行中：" + sizeText(mb) + "\n" + SelfTest.progress;
                }
                ui.postDelayed(this, 1000);
            }
        };
        ui.postDelayed(poll, 1000);
        new Thread(new Runnable() {
            @Override public void run() {
                try { latch.await(2, TimeUnit.HOURS); } catch (InterruptedException ignored) { }
                ui.post(new Runnable() {
                    @Override public void run() {
                        selfTestRunning = false;
                        stopTicker();
                        lastResult = SelfTest.lastReport;
                        showResult(SelfTest.lastReport.contains("MATCH=true"), "自检完成，详情见首页结果卡", false);
                    }
                });
            }
        }, "selftest-wait").start();
    }

    /** Self-test run screen: same live panel as a real LAN transfer. */
    private void showSelfTestProgress(final long mb) {
        stopTicker();
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header("自检 · " + sizeText(mb), this::showHome));
        v.addView(Ui.spacer(this, 16));

        dial = new DialView(this);
        dial.setLayoutParams(Ui.lpMatch(Theme.dp(this, 240)));
        dial.setState(0f, "0%", "回环自检");
        v.addView(dial);

        LinearLayout meta = Ui.row(this);
        meta.setGravity(Gravity.CENTER);
        speedText = Ui.mono(this, "—", 14, Theme.TEXT);
        meta.addView(speedText);
        meta.addView(Ui.hspacer(this, 14));
        meta.addView(Ui.text(this, "·", 14, Theme.TEXT_MUTE, Theme.body()));
        meta.addView(Ui.hspacer(this, 14));
        etaText = Ui.mono(this, "—", 14, Theme.TEXT_DIM);
        meta.addView(etaText);
        v.addView(meta);

        v.addView(Ui.spacer(this, 18));
        segBar = new SegmentBar(this);
        segBar.setLayoutParams(Ui.lpMatch(Theme.dp(this, 8)));
        v.addView(segBar);

        v.addView(Ui.spacer(this, 16));
        phaseText = Ui.text(this, "准备测试文件…", 12, Theme.TEXT_MUTE, Theme.mono());
        phaseText.setGravity(Gravity.CENTER);
        v.addView(phaseText);

        v.addView(Ui.spacer(this, 20));
        LinearLayout live = Ui.card(this);
        LinearLayout liveHead = Ui.row(this);
        liveHead.addView(Ui.label(this, "当前文件"));
        liveHead.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        fileCountText = Ui.mono(this, "自检", 11, Theme.TEXT_MUTE);
        liveHead.addView(fileCountText);
        live.addView(liveHead);
        live.addView(Ui.spacer(this, 10));
        fileNowText = Ui.text(this, "准备中…", 14, Theme.TEXT, Theme.display());
        fileNowText.setMaxLines(2);
        fileNowText.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        live.addView(fileNowText);
        live.addView(Ui.spacer(this, 12));
        fileBar = new SegmentBar(this);
        fileBar.setSegments(32);
        fileBar.setLayoutParams(Ui.lpMatch(Theme.dp(this, 6)));
        live.addView(fileBar);
        live.addView(Ui.spacer(this, 10));
        LinearLayout byteRow = Ui.row(this);
        byteNowText = Ui.mono(this, "0 B / 0 B", 12, Theme.TEXT_DIM);
        byteRow.addView(byteNowText);
        byteRow.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        filePctText = Ui.mono(this, "0%", 13, Theme.ACCENT);
        byteRow.addView(filePctText);
        live.addView(byteRow);
        v.addView(live);

        v.addView(Ui.spacer(this, 20));
        TextView cancel = Ui.ghost(this, "关闭");
        cancel.setOnClickListener(x -> { stopTicker(); showHome(); });
        v.addView(cancel);

        swap(v);
        startSelfTestTicker();
    }

    private void startSelfTestTicker() {
        stopTicker();
        ticker = new Runnable() {
            @Override public void run() {
                if (dial == null) return;
                long done = SelfTest.liveDone;
                long total = SelfTest.liveTotal;
                float p = total <= 0 ? 0f : (float) ((double) done / total);
                dial.setState(p, Fmt.pct(done, total), done > 0 ? Fmt.bytes(done) + " / " + Fmt.bytes(total) : sizeText(SelfTest.liveTotal > 0 ? SelfTest.liveTotal / 1048576L : 0) + " 自检");
                dial.pushSpeed(SelfTest.liveBps);
                if (speedText != null) speedText.setText(SelfTest.liveBps > 0 ? Fmt.speed(SelfTest.liveBps) : "—");
                if (phaseText != null && SelfTest.livePhase != null && !SelfTest.livePhase.isEmpty()) {
                    phaseText.setText(SelfTest.livePhase);
                }
                if (fileNowText != null) {
                    String f = SelfTest.liveFile;
                    fileNowText.setText(f == null || f.isEmpty() ? "准备测试文件…" : f);
                }
                if (byteNowText != null) {
                    byteNowText.setText(Fmt.bytes(done) + " / " + Fmt.bytes(total));
                    if (filePctText != null) filePctText.setText(Fmt.pct(done, total));
                }
                if (segBar != null) {
                    segBar.setProgress(p);
                    segBar.setComplete(total > 0 && done >= total);
                }
                if (fileBar != null) {
                    fileBar.setProgress(p);
                    fileBar.setComplete(total > 0 && done >= total);
                }
                if (etaText != null && SelfTest.liveBps > 50_000 && total > done) {
                    etaText.setText("剩余 " + Fmt.duration((long) ((total - done) / SelfTest.liveBps * 1000)));
                }
                ui.postDelayed(this, 300);
            }
        };
        ui.postDelayed(ticker, 300);
    }

    // ------------------------------------------------------------------- home

    private void showHome() {
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header(null, null));
        v.addView(Ui.spacer(this, 46));

        TextView kicker = Ui.label(this, "局域网直传 · 多连接并行");
        v.addView(kicker);
        v.addView(Ui.spacer(this, 12));

        TextView h1 = Ui.text(this, "传文件，", 38, Theme.TEXT, Theme.display());
        h1.setLetterSpacing(-0.025f);
        v.addView(h1);
        TextView h2 = Ui.text(this, "比蓝牙快得多.", 38, Theme.ACCENT, Theme.display());
        h2.setLetterSpacing(-0.025f);
        v.addView(h2);

        v.addView(Ui.spacer(this, 14));
        TextView sub = Ui.text(this,
                "同一 Wi-Fi 下直连对端，TCP + 内核零拷贝 + 并行分片。无需流量，不经云端。",
                14, Theme.TEXT_DIM, Theme.body());
        sub.setLineSpacing(Theme.dp(this, 5), 1f);
        v.addView(sub);

        v.addView(Ui.spacer(this, 34));

        LinearLayout tiles = Ui.row(this);
        tiles.setGravity(Gravity.TOP);
        tiles.addView(tile("发送", "选择文件并开出热点或局域网会话",
                Theme.ACCENT, 0xFF0A1424, () -> showSend()));
        tiles.addView(Ui.hspacer(this, 12));
        tiles.addView(tile("接收", "自动发现附近的分享，或输入配对码",
                Theme.GREEN, 0xFF0A1A15, () -> showReceive()));
        v.addView(tiles);

        v.addView(Ui.spacer(this, 26));

        LinearLayout spec = Ui.card(this);
        spec.addView(Ui.label(this, "工作方式"));
        spec.addView(Ui.spacer(this, 10));
        spec.addView(specRow("传输", "TCP · sendfile 零拷贝"));
        spec.addView(specRow("并行", connLabel()));
        spec.addView(specRow("校验", "SHA-256 完成后比对"));
        spec.addView(specRow("压缩", "不压缩，保留原始字节"));
        v.addView(spec);

        v.addView(Ui.spacer(this, 14));
        TextView settingsBtn = Ui.ghost(this, "设置 · 连接数 / 自检");
        settingsBtn.setOnClickListener(x -> showSettings());
        Ui.press(settingsBtn);
        v.addView(settingsBtn);

        if (lastResult != null) {
            v.addView(Ui.spacer(this, 16));
            LinearLayout last = Ui.card(this);
            last.addView(Ui.label(this, "上次结果"));
            last.addView(Ui.spacer(this, 8));
            last.addView(Ui.text(this, lastResult, 13, Theme.TEXT_DIM, Theme.body()));
            v.addView(last);
        }

        v.addView(Ui.spacer(this, 26));
        TextView foot = Ui.text(this, "开着屏幕传输更稳 · 建议两台设备靠近", 11, Theme.TEXT_MUTE, Theme.mono());
        foot.setGravity(Gravity.CENTER);
        v.addView(foot);

        swap(v);
    }

    private View specRow(String k, String v) {
        LinearLayout r = Ui.row(this);
        TextView key = Ui.text(this, k, 12, Theme.TEXT_MUTE, Theme.mono());
        key.setLayoutParams(new LinearLayout.LayoutParams(Theme.dp(this, 64), ViewGroup.LayoutParams.WRAP_CONTENT));
        r.addView(key);
        r.addView(Ui.text(this, v, 12, Theme.TEXT_DIM, Theme.body()));
        r.setPadding(0, Theme.dp(this, 5), 0, Theme.dp(this, 5));
        return r;
    }

    // ---------------------------------------------------------------- settings

    /** Typesafe SharedPreferences readers: a type flip must never crash startup. */
    private int readInt(String key, int def) {
        Object v = prefs.getAll().get(key);
        if (v instanceof Number) return ((Number) v).intValue();
        return def;
    }

    private long readLong(String key, long def) {
        Object v = prefs.getAll().get(key);
        if (v instanceof Number) return ((Number) v).longValue();
        return def;
    }

    private String connLabel() {
        if (connSetting <= 0) return "自动（按文件大小）";
        return connSetting + " 条连接 / 文件";
    }

    /** Human form for self-test sizes; shows GB/TB as soon as it is exact. */
    private String sizeText(long mb) {
        if (mb >= 1024L * 1024L && mb % (1024L * 1024L) == 0) return (mb / (1024L * 1024L)) + " TB";
        if (mb >= 1024 && mb % 1024 == 0) return (mb / 1024) + " GB";
        return mb + " MB";
    }

    /** A dark pill switch that matches the app instead of a stock Switch. */
    private View toggleRow(final String title, final String sub, final boolean initial,
                           final java.util.concurrent.atomic.AtomicBoolean holder,
                           final Runnable onChanged) {
        LinearLayout card = Ui.card(this);
        LinearLayout row = Ui.row(this);
        LinearLayout col = Ui.column(this);
        col.addView(Ui.text(this, title, 15, Theme.TEXT, Theme.display()));
        if (sub != null && !sub.isEmpty()) {
            col.addView(Ui.spacer(this, 4));
            col.addView(Ui.text(this, sub, 11, Theme.TEXT_MUTE, Theme.body()));
        }
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView track = new TextView(this);
        track.setLayoutParams(new LinearLayout.LayoutParams(Theme.dp(this, 48), Theme.dp(this, 28)));
        track.setClickable(true);
        final boolean[] on = {initial};
        final Runnable paint = new Runnable() {
            @Override public void run() {
                GradientDrawable d = Theme.round(MainActivity.this, on[0] ? Theme.ACCENT : 0xFF2A3546, 100);
                d.setStroke(Theme.dp(MainActivity.this, 1), on[0] ? 0xFF6FA8FF : Theme.LINE);
                track.setBackground(d);
                track.setText(on[0] ? "●" : "○");
                track.setTextColor(on[0] ? 0xFFFFFFFF : Theme.TEXT_MUTE);
                track.setTextSize(11);
                track.setGravity(Gravity.CENTER);
            }
        };
        paint.run();
        track.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                on[0] = !on[0];
                holder.set(on[0]);
                paint.run();
                if (onChanged != null) onChanged.run();
            }
        });
        row.addView(track);
        card.addView(row);
        return card;
    }

    private void showSettings() {
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header("设置", this::showHome));
        v.addView(Ui.spacer(this, 26));
        v.addView(Ui.text(this, "保存位置", 26, Theme.TEXT, Theme.display()));
        v.addView(Ui.spacer(this, 6));
        v.addView(Ui.text(this, "接收到的文件默认进入 Download/ShareBridge；设了全局目录就用全局目录，接收时还能单独改一次。",
                12, Theme.TEXT_DIM, Theme.body()));
        v.addView(Ui.spacer(this, 16));

        LinearLayout saveCard = Ui.card(this);
        saveCard.addView(Ui.text(this, "默认保存目录", 15, Theme.TEXT, Theme.display()));
        saveCard.addView(Ui.spacer(this, 8));
        File gc = Storage.globalCustom(this);
        String current = gc == null ? Storage.defaultDir().getAbsolutePath() : gc.getAbsolutePath();
        TextView pathText = Ui.mono(this, current, 11, Theme.TEXT_DIM);
        pathText.setTextIsSelectable(true);
        saveCard.addView(pathText);
        saveCard.addView(Ui.spacer(this, 6));
        saveCard.addView(Ui.text(this, gc == null ? "当前使用默认目录（Download/ShareBridge）" : "当前使用自定义全局目录",
                11, gc == null ? Theme.TEXT_MUTE : Theme.GREEN, Theme.body()));
        saveCard.addView(Ui.spacer(this, 12));
        LinearLayout saveBtns = Ui.row(this);
        TextView choose = Ui.ghost(this, "选择目录");
        choose.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View x) { pickFolder(REQ_SAVE_GLOBAL); }
        });
        saveBtns.addView(choose);
        if (gc != null) {
            saveBtns.addView(Ui.hspacer(this, 10));
            TextView reset = Ui.ghost(this, "恢复默认");
            reset.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View x) {
                    Storage.setGlobalCustom(MainActivity.this, null);
                    refreshSaveRoot();
                    showSettings();
                }
            });
            saveBtns.addView(reset);
        }
        saveCard.addView(saveBtns);
        if (!Storage.hasAllFilesAccess(this)) {
            saveCard.addView(Ui.spacer(this, 10));
            saveCard.addView(Ui.text(this, "提示：未授予「所有文件访问」时，文件会先缓存再自动导出到 Download。",
                    10, Theme.TEXT_MUTE, Theme.body()));
        }
        v.addView(saveCard);

        if (!Storage.hasAllFilesAccess(this) && Build.VERSION.SDK_INT >= 30) {
            v.addView(Ui.spacer(this, 10));
            TextView grant = Ui.ghost(this, "授予「所有文件访问」以便直接写入 Download");
            grant.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View x) {
                    try {
                        Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                        i.setData(Uri.parse("package:" + getPackageName()));
                        startActivity(i);
                    } catch (Exception e) {
                        try {
                            startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                        } catch (Exception ignored) {
                            toast("请到系统设置中授予文件访问权限");
                        }
                    }
                }
            });
            v.addView(grant);
        }

        v.addView(Ui.spacer(this, 26));
        v.addView(Ui.text(this, "传输", 26, Theme.TEXT, Theme.display()));
        v.addView(Ui.spacer(this, 6));
        v.addView(Ui.text(this, "并行连接数越多，大文件越能吃满带宽；小文件或弱设备用自动更稳。",
                12, Theme.TEXT_DIM, Theme.body()));
        v.addView(Ui.spacer(this, 16));

        LinearLayout connCard = Ui.card(this);
        LinearLayout head = Ui.row(this);
        head.addView(Ui.text(this, "并行连接", 15, Theme.TEXT, Theme.display()));
        head.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        head.addView(Ui.mono(this, connLabel(), 11, Theme.TEXT_MUTE));
        connCard.addView(head);
        connCard.addView(Ui.spacer(this, 12));

        final String[] opts = {"自动", "2", "4", "6", "8", "12"};
        int init = 0;
        if (connSetting > 0) {
            for (int i = 1; i < opts.length; i++) {
                if (opts[i].equals(String.valueOf(connSetting))) { init = i; break; }
            }
        }
        final ChoiceRow picker = new ChoiceRow(this, opts, init);
        picker.setOnPick(new ChoiceRow.OnPick() {
            @Override public void onPick(int index, String label) {
                if (index == 0) connSetting = 0;
                else connSetting = Integer.parseInt(label);
                prefs.edit().putInt("conns", connSetting).apply();
                // refresh the header value on this card
                picker.setSelected(index, false);
                toast("并行连接：" + connLabel());
            }
        });
        connCard.addView(picker);
        connCard.addView(Ui.spacer(this, 8));
        connCard.addView(Ui.text(this,
                "自动策略：2 MB 以下 2 条，16 MB 以下 4 条，256 MB 以下 6 条，更大 8 条（不超过 CPU 核数，最多 12）。",
                11, Theme.TEXT_MUTE, Theme.body()));
        v.addView(connCard);

        v.addView(Ui.spacer(this, 26));
        v.addView(Ui.text(this, "自检", 26, Theme.TEXT, Theme.display()));
        v.addView(Ui.spacer(this, 6));
        v.addView(Ui.text(this, "本机回环跑一遍完整发送/接收链路，验证并行分片与 SHA-256。",
                12, Theme.TEXT_DIM, Theme.body()));
        v.addView(Ui.spacer(this, 16));

        final java.util.concurrent.atomic.AtomicBoolean stOn =
                new java.util.concurrent.atomic.AtomicBoolean(selfTestEnabled);
        v.addView(toggleRow("启动时自动自检", "打开 App 后自动跑一次，结果出现在首页「上次结果」",
                selfTestEnabled, stOn, new Runnable() {
                    @Override public void run() {
                        selfTestEnabled = stOn.get();
                        prefs.edit().putBoolean("selftest_on", selfTestEnabled).apply();
                    }
                }));

        v.addView(Ui.spacer(this, 12));

        LinearLayout sizeCard = Ui.card(this);
        sizeCard.addView(Ui.text(this, "测试文件大小", 15, Theme.TEXT, Theme.display()));
        sizeCard.addView(Ui.spacer(this, 12));

        final String[] sizes = {"8 MB", "32 MB", "64 MB", "128 MB", "256 MB", "1024 MB", "自定义"};
        final long[] mbValues = {8, 32, 64, 128, 256, 1024, -1};
        int sInit = 0;
        boolean custom = true;
        for (int i = 0; i < mbValues.length - 1; i++) {
            if (mbValues[i] == selfTestMb) { sInit = i; custom = false; }
        }
        if (custom) sInit = mbValues.length - 1;

        // Custom size input stays hidden unless "自定义" is selected.
        final LinearLayout customRow = Ui.row(this);
        customRow.setPadding(0, Theme.dp(this, 10), 0, 0);
        final EditText amount = new EditText(this);
        amount.setInputType(InputType.TYPE_CLASS_NUMBER);
        amount.setText(String.valueOf(Math.max(1, selfTestMb)));
        amount.setTextSize(15);
        amount.setTextColor(Theme.TEXT);
        amount.setHintTextColor(Theme.TEXT_MUTE);
        amount.setHint("输入 MB 数");
        amount.setSingleLine(true);
        amount.setBackground(Theme.roundStroke(this, 0xFF101721, 12, Theme.LINE, 1));
        int pad = Theme.dp(this, 12);
        amount.setPadding(pad, pad, pad, pad);
        customRow.addView(amount, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        customRow.addView(Ui.hspacer(this, 8));

        final TextView unitLabel = Ui.text(this, "MB", 13, Theme.TEXT_DIM, Theme.mono());
        unitLabel.setGravity(Gravity.CENTER);
        unitLabel.setPadding(pad, pad, pad, pad);
        unitLabel.setBackground(Theme.roundStroke(this, 0xFF1A2330, 12, Theme.LINE, 1));
        customRow.addView(unitLabel);
        customRow.setVisibility(custom ? View.VISIBLE : View.GONE);

        final ChoiceRow sizePicker = new ChoiceRow(this, sizes, sInit);
        // Single place that refreshes the CTA label, used by both the fixed
        // presets and the free-form input. Previously only the TextWatcher
        // updated it, so tapping 8/32/64... left a stale size on the button.
        final TextView runNow = Ui.button(this, "立即运行自检（" + sizeText(selfTestMb) + "）", Theme.SURFACE_HI, Theme.TEXT);
        final Runnable syncLabel = new Runnable() {
            @Override public void run() {
                runNow.setText("立即运行自检（" + sizeText(selfTestMb) + "）");
            }
        };

        final Runnable commitSize = new Runnable() {
            @Override public void run() {
                // Always MB: one unit, no hidden multiplier to get wrong.
                try {
                    long v = Long.parseLong(amount.getText().toString().trim());
                    selfTestMb = Math.max(1, v);
                } catch (NumberFormatException ignored) { }
                prefs.edit().putLong("selftest_mb", selfTestMb).apply();
                syncLabel.run();
            }
        };
        sizePicker.setOnPick(new ChoiceRow.OnPick() {
            @Override public void onPick(int index, String label) {
                if (mbValues[index] < 0) {
                    // Seed the input with the value that was active, so switching
                    // to custom never silently falls back to an old number.
                    amount.setText(String.valueOf(selfTestMb));
                    amount.setSelection(amount.getText().length());
                    customRow.setVisibility(View.VISIBLE);
                    amount.requestFocus();
                    commitSize.run();
                } else {
                    customRow.setVisibility(View.GONE);
                    selfTestMb = mbValues[index];
                    prefs.edit().putLong("selftest_mb", selfTestMb).apply();
                    syncLabel.run();
                }
            }
        });
        sizeCard.addView(sizePicker);
        sizeCard.addView(customRow);
        sizeCard.addView(Ui.spacer(this, 8));
        sizeCard.addView(Ui.text(this, "单位统一为 MB（1 GB = 1024 MB）。不限上限，只受设备可用空间约束。",
                11, Theme.TEXT_MUTE, Theme.body()));
        v.addView(sizeCard);

        v.addView(Ui.spacer(this, 16));
        // Live echo while typing, so the button never shows a stale size.
        amount.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                try {
                    long v = Long.parseLong(s.toString().trim());
                    if (v > 0) runNow.setText("立即运行自检（" + sizeText(v) + "）");
                } catch (NumberFormatException ignored) { }
            }
            @Override public void afterTextChanged(android.text.Editable s) { }
        });
        runNow.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View x) {
                if (customRow.getVisibility() == View.VISIBLE) commitSize.run();
                runSelfTest(selfTestMb);
            }
        });
        Ui.press(runNow);
        v.addView(runNow);

        v.addView(Ui.spacer(this, 10));
        TextView clean = Ui.ghost(this, "清理自检数据");
        clean.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View x) {
                new Thread(new Runnable() {
                    @Override public void run() {
                        // Cover every historical location: old versions wrote to
                        // internal cache, current ones to external app files.
                        long freed = SelfTest.cleanup(
                                new File(getCacheDir(), "selftest"),
                                selfTestDir());
                        ui.post(new Runnable() {
                            @Override public void run() {
                                if (freed > 0) toast("已清理 " + Fmt.bytes(freed));
                                else toast("没有需要清理的自检数据");
                            }
                        });
                    }
                }, "selftest-clean").start();
            }
        });
        Ui.press(clean);
        v.addView(clean);

        v.addView(Ui.spacer(this, 26));
        LinearLayout about = Ui.card(this);
        about.addView(Ui.label(this, "关于"));
        about.addView(Ui.spacer(this, 8));
        about.addView(Ui.text(this, "ShareBridge 0.1.0 · 独立局域网传输", 12, Theme.TEXT_DIM, Theme.body()));
        about.addView(Ui.spacer(this, 4));
        about.addView(Ui.text(this, "TCP + sendfile 零拷贝 · 并行分片 · SHA-256", 11, Theme.TEXT_MUTE, Theme.mono()));
        v.addView(about);

        swap(v);
    }

    private View tile(String title, String sub, int accent, int bgTint, Runnable onClick) {
        LinearLayout t = Ui.column(this);
        GradientDrawable d = Theme.round(this, bgTint, 22);
        d.setStroke(Theme.dp(this, 1), Ui.sat(accent, 0.34f));
        t.setBackground(d);
        int p = Theme.dp(this, 18);
        t.setPadding(p, p, p, p);
        t.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView glyph = Ui.text(this, title.equals("发送") ? "↗" : "↙", 26, accent, Theme.display());
        t.addView(glyph);
        t.addView(Ui.spacer(this, 16));
        TextView name = Ui.text(this, title, 18, Theme.TEXT, Theme.display());
        t.addView(name);
        t.addView(Ui.spacer(this, 6));
        TextView s = Ui.text(this, sub, 12, Theme.TEXT_MUTE, Theme.body());
        s.setLineSpacing(Theme.dp(this, 3), 1f);
        t.addView(s);

        t.setClickable(true);
        Ui.press(t);
        t.setOnClickListener(v -> {
            v.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP);
            onClick.run();
        });
        return t;
    }

    // ------------------------------------------------------------------- send

    private void showSend() {
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header("发送", this::showHome));
        v.addView(Ui.spacer(this, 26));

        v.addView(Ui.text(this, "选择文件", 28, Theme.TEXT, Theme.display()));
        v.addView(Ui.spacer(this, 8));
        v.addView(Ui.text(this, "可多选；文件夹请在系统选择器内长按选择。",
                13, Theme.TEXT_DIM, Theme.body()));
        v.addView(Ui.spacer(this, 20));

        TextView pick = Ui.button(this, picked.isEmpty() ? "打开文件选择器" : "重新选择文件",
                Theme.SURFACE_HI, Theme.TEXT);
        pick.setOnClickListener(x -> openPicker());
        Ui.press(pick);
        v.addView(pick);

        if (!picked.isEmpty()) {
            v.addView(Ui.spacer(this, 18));
            v.addView(pickedList());
            v.addView(Ui.spacer(this, 18));

            long total = 0;
            for (Source s : picked) total += s.size();
            LinearLayout sum = Ui.row(this);
            sum.addView(Ui.label(this, "待发送"));
            sum.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
            sum.addView(Ui.mono(this, picked.size() + " 个 · " + Fmt.bytes(total), 13, Theme.TEXT_DIM));
            v.addView(sum);
            v.addView(Ui.spacer(this, 22));

            TextView go = Ui.button(this, "开始分享", Theme.ACCENT, 0xFFFFFFFF);
            go.setOnClickListener(x -> startShare());
            Ui.press(go);
            v.addView(go);
        }

        v.addView(Ui.spacer(this, 22));
        LinearLayout hint = Ui.card(this);
        hint.addView(Ui.label(this, "提示"));
        hint.addView(Ui.spacer(this, 8));
        hint.addView(Ui.text(this,
                "接收端在同一 Wi-Fi 会自动看到这个会话。若无自动发现，让对方手动输入显示出的 6 位配对码。",
                12, Theme.TEXT_DIM, Theme.body()));
        v.addView(hint);

        swap(v);
    }

    private View pickedList() {
        LinearLayout card = Ui.card(this);
        LinearLayout head = Ui.row(this);
        head.addView(Ui.label(this, "文件"));
        head.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        head.addView(Ui.mono(this, String.valueOf(picked.size()), 12, Theme.TEXT_MUTE));
        card.addView(head);
        card.addView(Ui.spacer(this, 10));

        int shown = Math.min(picked.size(), 40);
        for (int i = 0; i < shown; i++) {
            final int idx = i;
            Source s = picked.get(i);
            LinearLayout r = Ui.row(this);
            r.setPadding(0, Theme.dp(this, 7), 0, Theme.dp(this, 7));

            TextView dot = Ui.text(this, "▪", 10, Theme.ACCENT, Theme.body());
            dot.setPadding(0, 0, Theme.dp(this, 9), 0);
            r.addView(dot);

            LinearLayout col = Ui.column(this);
            TextView n = Ui.text(this, s.name(), 13, Theme.TEXT, Theme.body());
            n.setMaxLines(1);
            n.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            col.addView(n);
            col.addView(Ui.mono(this, Fmt.bytes(s.size()), 11, Theme.TEXT_MUTE));
            r.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView rm = Ui.text(this, "✕", 14, Theme.TEXT_MUTE, Theme.body());
            rm.setPadding(Theme.dp(this, 12), Theme.dp(this, 8), 0, Theme.dp(this, 8));
            rm.setClickable(true);
            rm.setOnClickListener(x -> {
                int at = idx < picked.size() ? idx : -1;
                if (at >= 0) picked.remove(at);
                if (share == null) showSend(); else refreshFilesInline();
            });
            r.addView(rm);
            card.addView(r);
            if (i < shown - 1) card.addView(Ui.hairline(this, Theme.LINE_SOFT));
        }
        if (picked.size() > shown) {
            card.addView(Ui.spacer(this, 8));
            card.addView(Ui.mono(this, "还有 " + (picked.size() - shown) + " 个未展开", 11, Theme.TEXT_MUTE));
        }
        return card;
    }

    private void refreshFilesInline() {
        if (share == null) showSend();
    }

    private void openPicker() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(i, REQ_PICK);
        } catch (Exception e) {
            toast("没有可用的文件选择器");
        }
    }

    /** Human path for the confirm screen: logical destination, not the temp staging dir. */
    private String displaySavePath(TransferEngine.Pull p) {
        if (perTransferDir != null) return perTransferDir;
        File g = Storage.globalCustom(this);
        if (g != null) return g.getAbsolutePath();
        return Storage.defaultDir().getAbsolutePath();
    }

    private void pickFolder(int req) {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(i, req);
        } catch (Exception e) {
            toast("系统不支持选择文件夹");
        }
    }

    private void applyPickedFolder(int req, Intent data) {
        Uri uri = data.getData();
        String path = Storage.pathFromTree(uri);
        if (path == null) {
            // Non-primary volumes (SD card) are not exposed as a plain path in
            // app space; keep it usable by staging then exporting on completion.
            toast("该位置暂不支持，请选择主存储内的文件夹");
            return;
        }
        if (req == REQ_SAVE_GLOBAL) {
            Storage.setGlobalCustom(this, path);
            refreshSaveRoot();
            toast("默认保存位置已设为 " + path);
            showSettings();
        } else {
            perTransferDir = path;
            TransferEngine.Pull p = pull;
            if (p != null) {
                File[] logical = new File[1];
                p.saveDir = Storage.resolve(this, perTransferDir, logical);
                lastLogicalSaveDir = logical[0];
            }
            showConfirm();
        }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if ((req == REQ_SAVE_GLOBAL || req == REQ_SAVE_ONCE) && res == RESULT_OK && data != null) {
            applyPickedFolder(req, data);
            return;
        }
        if (req != REQ_PICK || res != RESULT_OK || data == null) return;
        picked.clear();
        try {
            if (data.getClipData() != null) {
                int n = data.getClipData().getItemCount();
                for (int i = 0; i < n; i++) {
                    Uri u = data.getClipData().getItemAt(i).getUri();
                    picked.add(new Source.FromUri(getContentResolver(), u));
                }
            } else if (data.getData() != null) {
                picked.add(new Source.FromUri(getContentResolver(), data.getData()));
            }
        } catch (Exception e) {
            toast("无法读取所选文件");
        }
        if (picked.isEmpty()) toast("没有选中任何文件");
        showSend();
    }

    private void startShare() {
        if (picked.isEmpty()) return;
        String code = Fmt.randomCode();
        TransferEngine.Share s;
        try {
            s = new TransferEngine.Share(new ArrayList<>(picked), deviceName, code,
                    TransferEngine.PORT, new ShareUi());
        } catch (Exception e) {
            toast("无法建立会话: " + e.getMessage());
            return;
        }
        share = s;
        shareThread = new Thread(s, "share");
        shareThread.setDaemon(true);
        shareThread.start();
        showShareWaiting(s);
    }

    private final class ShareUi implements TransferEngine.Listener {
        @Override public void onState(String phase, String detail) {
            ui.post(() -> {
                if (phaseText != null) phaseText.setText(detail);
                if (share != null && ("sending".equals(phase) || "waiting".equals(phase))) {
                    // the waiting screen already shows code; swap to live once accepted
                    if ("sending".equals(phase) && dial == null) showTransfer(false);
                }
            });
        }
        @Override public void onItems(List<TransferEngine.Item> items) {
            ui.post(() -> {
                activeItems.clear();
                activeItems.addAll(items);
            });
        }
        @Override public void onProgress(long done, long total, double bps, int conns) {
            ui.post(() -> paintProgress(done, total, bps, conns));
        }
        @Override public void onItemDone(TransferEngine.Item item) { }
        @Override public void onFinished(boolean ok, String msg) {
            ui.post(() -> {
                lastResult = msg;
                showResult(ok, msg, false);
            });
        }
    }

    private void showShareWaiting(TransferEngine.Share s) {
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header("发送 · 等待连接", () -> { if (s != null) s.cancel(); showHome(); }));
        v.addView(Ui.spacer(this, 34));

        LinearLayout card = Ui.card(this);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.addView(Ui.label(this, "配对码"));
        card.addView(Ui.spacer(this, 10));

        final String[] code = {null};
        // code is captured from the share object via reflection-free accessor
        TextView big = Ui.text(this, s.code(), 44, Theme.ACCENT, Theme.mono());
        big.setLetterSpacing(0.22f);
        big.setGravity(Gravity.CENTER);
        card.addView(big);

        card.addView(Ui.spacer(this, 12));
        String ip = Fmt.localIpv4();
        TextView addr = Ui.text(this, (ip == null ? "无局域网地址" : ip + " : " + s.port),
                13, Theme.TEXT_DIM, Theme.mono());
        addr.setGravity(Gravity.CENTER);
        card.addView(addr);
        v.addView(card);

        v.addView(Ui.spacer(this, 22));

        LinearLayout pulse = Ui.row(this);
        View dot = new View(this);
        GradientDrawable dd = Theme.round(this, Theme.GREEN, 100);
        dot.setBackground(dd);
        dot.setLayoutParams(new LinearLayout.LayoutParams(Theme.dp(this, 8), Theme.dp(this, 8)));
        pulse.addView(dot);
        pulse.addView(Ui.hspacer(this, 10));
        phaseText = Ui.text(this, "正在局域网广播，等待接收端…", 13, Theme.TEXT_DIM, Theme.body());
        pulse.addView(phaseText);
        pulse.setGravity(Gravity.CENTER);
        v.addView(pulse);

        dot.animate().alpha(0.25f).setDuration(700).setStartDelay(0).withEndAction(
                new Runnable() { @Override public void run() { dot.animate().alpha(1f).setDuration(700).withEndAction(this).start(); } }
        ).start();

        v.addView(Ui.spacer(this, 26));
        v.addView(Ui.text(this,
                "接收端打开 ShareBridge → 接收，通常会自动出现这个会话；也可以输入上面的配对码。",
                12, Theme.TEXT_MUTE, Theme.body()));

        v.addView(Ui.spacer(this, 26));
        TextView stop = Ui.ghost(this, "取消分享");
        stop.setOnClickListener(x -> { s.cancel(); showHome(); });
        v.addView(stop);

        swap(v);
    }

    // ---------------------------------------------------------------- receive

    private void showReceive() {
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header("接收", this::showHome));
        v.addView(Ui.spacer(this, 26));

        v.addView(Ui.text(this, "接收文件", 28, Theme.TEXT, Theme.display()));
        v.addView(Ui.spacer(this, 8));
        v.addView(Ui.text(this, "选择附近的分享，或输入发送端显示的配对码。",
                13, Theme.TEXT_DIM, Theme.body()));
        v.addView(Ui.spacer(this, 22));

        LinearLayout near = Ui.card(this);
        LinearLayout head = Ui.row(this);
        head.addView(Ui.label(this, "附近的分享"));
        head.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        TextView rescan = Ui.mono(this, "刷新", 11, Theme.ACCENT);
        rescan.setClickable(true);
        rescan.setOnClickListener(x -> { discovered.clear(); showReceive(); });
        head.addView(rescan);
        near.addView(head);
        near.addView(Ui.spacer(this, 12));

        long now = System.currentTimeMillis();
        List<Discovered> live = new ArrayList<>();
        for (Discovered d : discovered.values()) {
            if (now - d.seenAt < 12_000) live.add(d);
        }
        if (live.isEmpty()) {
            near.addView(Ui.text(this, "正在搜索…", 13, Theme.TEXT_MUTE, Theme.body()));
            near.addView(Ui.spacer(this, 6));
            near.addView(Ui.mono(this, "保持两台设备在同一 Wi-Fi", 11, Theme.TEXT_MUTE));
        } else {
            for (int i = 0; i < live.size(); i++) {
                final Discovered d = live.get(i);
                LinearLayout r = Ui.row(this);
                r.setPadding(0, Theme.dp(this, 10), 0, Theme.dp(this, 10));
                LinearLayout col = Ui.column(this);
                col.addView(Ui.text(this, d.name, 14, Theme.TEXT, Theme.display()));
                col.addView(Ui.mono(this, d.code + " · " + d.count + " 个文件 · " + d.host,
                        11, Theme.TEXT_MUTE));
                r.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                TextView go = Ui.chip(this, "连接", Theme.ACCENT);
                go.setClickable(true);
                go.setOnClickListener(x -> connect(d.host, d.port, d.code, d.name));
                r.addView(go);
                near.addView(r);
                if (i < live.size() - 1) near.addView(Ui.hairline(this, Theme.LINE_SOFT));
            }
        }
        v.addView(near);

        v.addView(Ui.spacer(this, 22));

        LinearLayout manual = Ui.card(this);
        manual.addView(Ui.label(this, "手动配对"));
        manual.addView(Ui.spacer(this, 10));

        EditText code = new EditText(this);
        code.setHint("6 位配对码");
        code.setHintTextColor(Theme.TEXT_MUTE);
        code.setTextColor(Theme.TEXT);
        code.setTextSize(18);
        code.setTypeface(Theme.mono());
        code.setInputType(InputType.TYPE_CLASS_NUMBER);
        code.setBackground(Theme.roundStroke(this, Theme.BG_ELEV, 12, Theme.LINE, 1));
        int p = Theme.dp(this, 14);
        code.setPadding(p, p, p, p);
        code.setLetterSpacing(0.18f);
        manual.addView(code);

        manual.addView(Ui.spacer(this, 10));
        EditText hostBox = new EditText(this);
        String localIp = Fmt.localIpv4();
        hostBox.setHint("发送端 IP（如 192.168.43.128）");
        hostBox.setHintTextColor(Theme.TEXT_MUTE);
        hostBox.setTextColor(Theme.TEXT);
        hostBox.setTextSize(14);
        hostBox.setTypeface(Theme.mono());
        hostBox.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        hostBox.setBackground(Theme.roundStroke(this, Theme.BG_ELEV, 12, Theme.LINE, 1));
        hostBox.setPadding(p, p, p, p);
        manual.addView(hostBox);

        manual.addView(Ui.spacer(this, 14));
        TextView connect = Ui.button(this, "连接", Theme.SURFACE_HI, Theme.TEXT);
        connect.setOnClickListener(x -> {
            String c = code.getText().toString().trim();
            String h = hostBox.getText().toString().trim();
            if (c.length() < 4) { toast("请输入配对码"); return; }
            if (h.isEmpty()) { toast("请输入发送端 IP"); return; }
            connect(h, TransferEngine.PORT, c, "对端设备");
        });
        Ui.press(connect);
        manual.addView(connect);
        v.addView(manual);

        v.addView(Ui.spacer(this, 26));
        LinearLayout where = Ui.card(this);
        where.addView(Ui.label(this, "保存位置"));
        where.addView(Ui.spacer(this, 8));
        where.addView(Ui.mono(this, saveRoot, 11, Theme.TEXT_DIM));
        where.addView(Ui.spacer(this, 6));
        where.addView(Ui.text(this, "可在设置里改为自定义目录；接收确认时还能单独指定一次。",
                11, Theme.TEXT_MUTE, Theme.body()));
        v.addView(where);

        swap(v);
    }

    private void connect(String host, int port, String code, String senderName) {
        perTransferDir = null;
        File dest = resolveReceiveDir(null);
        TransferEngine.Pull p = new TransferEngine.Pull(host, port, code, dest, deviceName, connSetting, new PullUi());
        pull = p;
        pullThread = new Thread(p, "pull");
        pullThread.setDaemon(true);
        pullThread.start();
        showPullConnecting(host, code, senderName);
    }

    /** Refreshes the global save root shown on the receive screen. */
    private void refreshSaveRoot() {
        File[] logical = new File[1];
        Storage.resolve(this, null, logical);
        saveRoot = logical[0].getAbsolutePath();
    }

    /** Resolves the actual writable dir for one receive (per-transfer > global > Download). */
    private File resolveReceiveDir(String perTransfer) {
        File[] logical = new File[1];
        File actual = Storage.resolve(this, perTransfer, logical);
        lastLogicalSaveDir = logical[0];
        return actual;
    }

    private final class PullUi implements TransferEngine.Listener {
        @Override public void onState(String phase, String detail) {
            ui.post(() -> {
                if ("confirm".equals(phase)) showConfirm();
                else if ("transferring".equals(phase)) showTransfer(true);
                else if (phaseText != null) phaseText.setText(detail);
                else if ("connecting".equals(phase) && dial == null && pull != null
                        && !pull.manifestReady()) { /* keep connecting screen */ }
            });
        }
        @Override public void onItems(List<TransferEngine.Item> items) {
            ui.post(() -> {
                activeItems.clear();
                activeItems.addAll(items);
            });
        }
        @Override public void onProgress(long done, long total, double bps, int conns) {
            ui.post(() -> paintProgress(done, total, bps, conns));
        }
        @Override public void onItemDone(TransferEngine.Item item) { }
        @Override public void onFinished(boolean ok, String msg) {
            ui.post(() -> {
                lastResult = msg;
                if (ok) exportReceived();
                showResult(ok, msg, true);
            });
        }
    }

    private void showPullConnecting(String host, String code, String senderName) {
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header("接收 · 连接中", () -> { if (pull != null) pull.cancel(); showReceive(); }));
        v.addView(Ui.spacer(this, 40));

        LinearLayout card = Ui.card(this);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.addView(Ui.label(this, "正在握手"));
        card.addView(Ui.spacer(this, 14));
        card.addView(Ui.text(this, senderName, 18, Theme.TEXT, Theme.display()));
        card.addView(Ui.spacer(this, 6));
        card.addView(Ui.mono(this, host + " : " + code, 12, Theme.TEXT_MUTE));
        v.addView(card);

        v.addView(Ui.spacer(this, 24));
        phaseText = Ui.text(this, "读取分享清单…", 13, Theme.TEXT_DIM, Theme.body());
        phaseText.setGravity(Gravity.CENTER);
        v.addView(phaseText);

        v.addView(Ui.spacer(this, 26));
        TextView cancel = Ui.ghost(this, "取消");
        cancel.setOnClickListener(x -> { if (pull != null) pull.cancel(); showReceive(); });
        v.addView(cancel);

        swap(v);
    }

    private void showConfirm() {
        clear();
        final TransferEngine.Pull p = pull;
        if (p == null) { showReceive(); return; }
        LinearLayout v = Ui.column(this);
        v.addView(header("接收 · 确认", () -> { p.reject(); showReceive(); }));
        v.addView(Ui.spacer(this, 26));

        v.addView(Ui.text(this, p.senderName, 24, Theme.TEXT, Theme.display()));
        v.addView(Ui.spacer(this, 6));
        v.addView(Ui.mono(this, "想要发送 " + p.items.size() + " 个文件 · " + Fmt.bytes(p.total()),
                13, Theme.TEXT_DIM));
        v.addView(Ui.spacer(this, 20));

        LinearLayout list = Ui.card(this);
        int shown = Math.min(p.items.size(), 12);
        for (int i = 0; i < shown; i++) {
            TransferEngine.Item it = p.items.get(i);
            LinearLayout r = Ui.row(this);
            r.setPadding(0, Theme.dp(this, 6), 0, Theme.dp(this, 6));
            TextView n = Ui.text(this, it.name(), 13, Theme.TEXT, Theme.body());
            n.setMaxLines(1);
            n.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            r.addView(n, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            r.addView(Ui.mono(this, Fmt.bytes(it.size), 11, Theme.TEXT_MUTE));
            list.addView(r);
            if (i < shown - 1) list.addView(Ui.hairline(this, Theme.LINE_SOFT));
        }
        if (p.items.size() > shown) {
            list.addView(Ui.spacer(this, 8));
            list.addView(Ui.mono(this, "还有 " + (p.items.size() - shown) + " 个文件", 11, Theme.TEXT_MUTE));
        }
        v.addView(list);

        v.addView(Ui.spacer(this, 16));
        LinearLayout where = Ui.card(this);
        where.addView(Ui.label(this, "将保存到"));
        where.addView(Ui.spacer(this, 8));
        final TextView whereText = Ui.mono(this, displaySavePath(p), 11, Theme.TEXT_DIM);
        whereText.setTextIsSelectable(true);
        where.addView(whereText);
        where.addView(Ui.spacer(this, 10));
        TextView change = Ui.ghost(this, perTransferDir == null ? "本次更改保存位置" : "已选本次目录 · 点击更改");
        change.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View x) {
                pickFolder(REQ_SAVE_ONCE);
            }
        });
        where.addView(change);
        if (!Storage.hasAllFilesAccess(this)) {
            where.addView(Ui.spacer(this, 8));
            where.addView(Ui.text(this,
                    "未授予「所有文件访问」，文件先存到应用目录，完成后自动导出到 Download/ShareBridge。",
                    10, Theme.TEXT_MUTE, Theme.body()));
        }
        v.addView(where);

        v.addView(Ui.spacer(this, 26));
        TextView ok = Ui.button(this, "接收", Theme.ACCENT, 0xFFFFFFFF);
        ok.setOnClickListener(x -> {
            ok.setEnabled(false);
            ok.setAlpha(0.6f);
            p.accept();
            showTransfer(true);
        });
        Ui.press(ok);
        v.addView(ok);
        v.addView(Ui.spacer(this, 10));
        TextView no = Ui.ghost(this, "拒绝");
        no.setOnClickListener(x -> { p.reject(); showReceive(); });
        v.addView(no);

        swap(v);
    }

    // --------------------------------------------------------------- transfer

    private void showTransfer(boolean receiving) {
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header(receiving ? "接收中" : "发送中", () -> {
            if (receiving && pull != null) pull.cancel();
            if (!receiving && share != null) share.cancel();
            showHome();
        }));
        v.addView(Ui.spacer(this, 16));

        dial = new DialView(this);
        dial.setLayoutParams(Ui.lpMatch(Theme.dp(this, 260)));
        dial.setState(0f, "0%", receiving ? "接收" : "发送");
        v.addView(dial);

        LinearLayout meta = Ui.row(this);
        meta.setGravity(Gravity.CENTER);
        speedText = Ui.mono(this, "—", 14, Theme.TEXT);
        meta.addView(speedText);
        meta.addView(Ui.hspacer(this, 14));
        TextView sep = Ui.text(this, "·", 14, Theme.TEXT_MUTE, Theme.body());
        meta.addView(sep);
        meta.addView(Ui.hspacer(this, 14));
        etaText = Ui.mono(this, "—", 14, Theme.TEXT_DIM);
        meta.addView(etaText);
        v.addView(meta);

        v.addView(Ui.spacer(this, 18));
        segBar = new SegmentBar(this);
        segBar.setLayoutParams(Ui.lpMatch(Theme.dp(this, 8)));
        v.addView(segBar);

        v.addView(Ui.spacer(this, 18));
        phaseText = Ui.text(this, "准备中…", 12, Theme.TEXT_MUTE, Theme.mono());
        phaseText.setGravity(Gravity.CENTER);
        v.addView(phaseText);

        // --- live file panel: what is moving right now and how far ---
        v.addView(Ui.spacer(this, 20));
        LinearLayout live = Ui.card(this);
        LinearLayout liveHead = Ui.row(this);
        liveHead.addView(Ui.label(this, "当前文件"));
        liveHead.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        fileCountText = Ui.mono(this, "", 11, Theme.TEXT_MUTE);
        liveHead.addView(fileCountText);
        live.addView(liveHead);

        live.addView(Ui.spacer(this, 10));
        fileNowText = Ui.text(this, "等待开始…", 14, Theme.TEXT, Theme.display());
        fileNowText.setMaxLines(2);
        fileNowText.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        live.addView(fileNowText);

        live.addView(Ui.spacer(this, 12));
        fileBar = new SegmentBar(this);
        fileBar.setSegments(32);
        fileBar.setLayoutParams(Ui.lpMatch(Theme.dp(this, 6)));
        live.addView(fileBar);

        live.addView(Ui.spacer(this, 10));
        LinearLayout byteRow = Ui.row(this);
        byteNowText = Ui.mono(this, "0 B / 0 B", 12, Theme.TEXT_DIM);
        byteRow.addView(byteNowText);
        byteRow.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        filePctText = Ui.mono(this, "0%", 13, Theme.ACCENT);
        byteRow.addView(filePctText);
        live.addView(byteRow);

        v.addView(live);

        v.addView(Ui.spacer(this, 28));
        LinearLayout files = Ui.card(this);
        files.addView(Ui.label(this, "队列"));
        files.addView(Ui.spacer(this, 10));
        int shown = Math.min(activeItems.size(), 8);
        for (int i = 0; i < shown; i++) {
            TransferEngine.Item it = activeItems.get(i);
            LinearLayout r = Ui.row(this);
            r.setPadding(0, Theme.dp(this, 7), 0, Theme.dp(this, 7));
            TextView n = Ui.text(this, it.name(), 12, Theme.TEXT_DIM, Theme.body());
            n.setMaxLines(1);
            n.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            r.addView(n, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView st = Ui.mono(this, it.verified ? "✓" : Fmt.bytes(it.done.get()),
                    11, it.verified ? Theme.GREEN : Theme.TEXT_MUTE);
            r.addView(st);
            files.addView(r);
        }
        if (activeItems.isEmpty()) {
            files.addView(Ui.mono(this, "等待清单…", 11, Theme.TEXT_MUTE));
        }
        v.addView(files);

        v.addView(Ui.spacer(this, 26));
        TextView cancel = Ui.ghost(this, receiving ? "取消接收" : "取消发送");
        cancel.setOnClickListener(x -> {
            if (receiving && pull != null) pull.cancel();
            if (!receiving && share != null) share.cancel();
            showHome();
        });
        v.addView(cancel);

        swap(v);
        startTicker(receiving);
    }

    private Runnable ticker;

    private void startTicker(final boolean receiving) {
        stopTicker();
        ticker = new Runnable() {
            @Override public void run() {
                if (dial == null) return;
                TransferEngine.Stats st = receiving
                        ? (pull == null ? null : pull.stats())
                        : (share == null ? null : share.stats());
                if (st != null) {
                    double sp = st.tick();
                    dial.pushSpeed(sp);
                    if (speedText != null) speedText.setText(Fmt.speed(sp));
                    if (fileNowText != null) {
                        String name = st.currentFile;
                        fileNowText.setText(name == null || name.isEmpty() ? "等待开始…" : name);
                    }
                    if (fileCountText != null && st.currentCount > 0) {
                        fileCountText.setText(st.currentIndex + " / " + st.currentCount + " 个文件");
                    }
                    if (byteNowText != null) {
                        long cd = st.currentDone.get();
                        long cs = st.currentSize;
                        byteNowText.setText(Fmt.bytes(cd) + " / " + Fmt.bytes(cs));
                        if (filePctText != null) filePctText.setText(Fmt.pct(cd, cs));
                        if (fileBar != null) {
                            fileBar.setProgress(cs <= 0 ? 0f : (float) ((double) cd / cs));
                            fileBar.setComplete(cs > 0 && cd >= cs);
                        }
                    }
                    if (etaText != null) {
                        long total = receiving ? (pull == null ? 0 : pull.total())
                                : (share == null ? 0 : share.total());
                        long done = st.bytes.get();
                        long remain = Math.max(0, total - done);
                        if (sp > 50_000) {
                            etaText.setText("剩余 " + Fmt.duration((long) (remain / sp * 1000)));
                        } else {
                            etaText.setText("剩余 —");
                        }
                    }
                    if (phaseText != null && activeItems.size() > 1) {
                        int done = 0;
                        for (TransferEngine.Item it : activeItems) if (it.verified) done++;
                        if (done > 0) phaseText.setText(done + " / " + activeItems.size() + " 个已完成");
                    }
                }
                ui.postDelayed(this, 220);
            }
        };
        ui.postDelayed(ticker, 220);
    }

    private void stopTicker() {
        if (ticker != null) ui.removeCallbacks(ticker);
        ticker = null;
    }

    private void paintProgress(long done, long total, double bps, int conns) {
        if (dial == null) return;
        float p = total <= 0 ? 0f : (float) ((double) done / total);
        dial.setState(p, Fmt.pct(done, total), Fmt.bytes(done) + " / " + Fmt.bytes(total));
        if (segBar != null) {
            segBar.setProgress(p);
            segBar.setComplete(done >= total && total > 0);
        }
        if (phaseText != null && conns > 0) {
            phaseText.setText(conns + " 条连接并行传输");
        }
    }

    // ----------------------------------------------------------------- result

    private void showResult(boolean ok, String msg, boolean receiving) {
        stopTicker();
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header(ok ? "完成" : "已结束", this::showHome));
        v.addView(Ui.spacer(this, 40));

        TextView mark = Ui.text(this, ok ? "✓" : "!", 46, ok ? Theme.GREEN : Theme.AMBER, Theme.display());
        mark.setGravity(Gravity.CENTER);
        v.addView(mark);

        v.addView(Ui.spacer(this, 14));
        TextView t = Ui.text(this, ok ? (receiving ? "文件已接收" : "文件已送达") : "传输未完成",
                22, Theme.TEXT, Theme.display());
        t.setGravity(Gravity.CENTER);
        v.addView(t);

        v.addView(Ui.spacer(this, 10));
        TextView d = Ui.text(this, msg == null ? "" : msg, 13, Theme.TEXT_DIM, Theme.body());
        d.setGravity(Gravity.CENTER);
        d.setLineSpacing(Theme.dp(this, 4), 1f);
        v.addView(d);

        if (ok && receiving) {
            v.addView(Ui.spacer(this, 18));
            LinearLayout where = Ui.card(this);
            where.addView(Ui.label(this, "保存目录"));
            where.addView(Ui.spacer(this, 8));
            final String dir = pull == null ? saveRoot : pull.saveDir.getAbsolutePath();
            where.addView(Ui.mono(this, dir, 11, Theme.TEXT_DIM));
            where.addView(Ui.spacer(this, 12));
            TextView open = Ui.ghost(this, "打开目录");
            open.setOnClickListener(x -> openPath(dir));
            where.addView(open);
            v.addView(where);
        }

        v.addView(Ui.spacer(this, 30));
        TextView again = Ui.button(this, "返回首页", Theme.SURFACE_HI, Theme.TEXT);
        again.setOnClickListener(x -> showHome());
        Ui.press(again);
        v.addView(again);

        share = null;
        pull = null;
        swap(v);
    }

    private void openPath(String path) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(Uri.parse("file://" + path), "resource/folder");
            startActivity(i);
        } catch (Exception e) {
            try {
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                startActivity(i);
            } catch (Exception ignored) {
                toast("请用系统文件管理器打开: " + path);
            }
        }
    }

    /** Copies received files into the shared Downloads collection (API 29+). */
    private void exportReceived() {
        TransferEngine.Pull p = pull;
        if (p == null || Build.VERSION.SDK_INT < 29) return;
        final File root = p.saveDir;
        final File logical = lastLogicalSaveDir;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    // Only export when the files actually landed outside the
                    // public tree (permission fallback). Otherwise they are
                    // already at the user's chosen destination.
                    if (logical != null && root.getAbsolutePath().startsWith(logical.getAbsolutePath())) return;
                    String rel = "Download/" + Storage.DEFAULT_SUBDIR;
                    if (logical != null && logical.getAbsolutePath().contains("/Download/")) {
                        String lp = logical.getAbsolutePath();
                        int idx = lp.indexOf("/Download/");
                        rel = "Download/" + lp.substring(idx + "/Download/".length());
                    }
                    File[] files = root.listFiles();
                    if (files == null) return;
                    for (File f : files) {
                        if (!f.isFile() || f.getName().endsWith(".part")) continue;
                        ContentValues cv = new ContentValues();
                        cv.put(MediaStore.Downloads.DISPLAY_NAME, f.getName());
                        cv.put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream");
                        cv.put(MediaStore.Downloads.RELATIVE_PATH, rel);
                        cv.put(MediaStore.Downloads.IS_PENDING, 1);
                        Uri out = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                        if (out == null) continue;
                        OutputStream os = getContentResolver().openOutputStream(out);
                        InputStream is = new FileInputStream(f);
                        byte[] buf = new byte[128 * 1024];
                        int n;
                        while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
                        is.close();
                        if (os != null) os.close();
                        cv.clear();
                        cv.put(MediaStore.Downloads.IS_PENDING, 0);
                        getContentResolver().update(out, cv, null, null);
                    }
                } catch (Exception ignored) {
                }
            }
        }, "export").start();
    }

    // -------------------------------------------------------------- discovery

    private void startDiscovery() {
        if (discovering) return;
        discovering = true;
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                mcastLock = wm.createMulticastLock("sharebridge");
                mcastLock.setReferenceCounted(false);
                mcastLock.acquire();
            }
        } catch (Exception ignored) { }
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    DatagramSocket ds = new DatagramSocket(null);
                    ds.setReuseAddress(true);
                    ds.setBroadcast(true);
                    ds.bind(new InetSocketAddress(TransferEngine.PORT));
                    beaconSocket = ds;
                    byte[] buf = new byte[1024];
                    while (discovering) {
                        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                        ds.receive(pkt);
                        String s = new String(pkt.getData(), 0, pkt.getLength(), "UTF-8");
                        handleBeacon(s, pkt.getAddress().getHostAddress());
                    }
                } catch (Exception ignored) {
                }
            }
        }, "discovery");
        t.setDaemon(true);
        t.start();
    }

    private void handleBeacon(String s, String host) {
        if (!s.startsWith(TransferEngine.BEACON + "|")) return;
        String[] p = s.split("\\|");
        if (p.length < 5) return;
        try {
            Discovered d = new Discovered(p[1], Fmt.unescape(p[3]), Integer.parseInt(p[2]), host,
                    Integer.parseInt(p[4]));
            boolean changed;
            Discovered old = discovered.get(d.code);
            changed = old == null || old.name.equals(d.name) == false || old.count != d.count;
            discovered.put(d.code, d);
            if (changed) {
                ui.post(new Runnable() {
                    @Override public void run() {
                        // refresh only when the receive screen is visible
                        if (content.getChildCount() == 1) {
                            // cheap guard: rebuild if we are on the receive screen
                            TextView probe = findText(content, "附近的分享");
                            if (probe != null) showReceive();
                        }
                    }
                });
            }
        } catch (Exception ignored) { }
    }

    private TextView findText(View v, String needle) {
        if (v instanceof TextView) {
            CharSequence c = ((TextView) v).getText();
            if (c != null && needle.contentEquals(c)) return (TextView) v;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                TextView r = findText(g.getChildAt(i), needle);
                if (r != null) return r;
            }
        }
        return null;
    }

    private void stopDiscovery() {
        discovering = false;
        if (beaconSocket != null) {
            try { beaconSocket.close(); } catch (Exception ignored) { }
            beaconSocket = null;
        }
        if (mcastLock != null) {
            try { mcastLock.release(); } catch (Exception ignored) { }
            mcastLock = null;
        }
    }

    // ---------------------------------------------------------------- helpers

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    /** Subtle radial backdrop: two dim glows so the dark canvas is not flat. */
    private static final class Backdrop extends View {
        private final Paint paint = new Paint();
        Backdrop(Context c) { super(c); }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            c.drawColor(Theme.BG);
            paint.setShader(new RadialGradient(w * 0.15f, h * 0.06f, h * 0.55f,
                    0x1F3D6FB0, 0x00000000, Shader.TileMode.CLAMP));
            c.drawRect(0, 0, w, h, paint);
            paint.setShader(new RadialGradient(w * 0.95f, h * 0.42f, h * 0.45f,
                    0x1425C08A, 0x00000000, Shader.TileMode.CLAMP));
            c.drawRect(0, 0, w, h, paint);
            paint.setShader(null);
        }
    }
}