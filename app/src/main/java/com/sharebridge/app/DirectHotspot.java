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

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSpecifier;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pInfo;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.net.InetAddress;
import java.security.SecureRandom;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Direct-mode hotspot plumbing.
 *
 * <p>Sender side, by privilege tier:
 * <ul>
 *   <li>Root/ADB: {@code cmd wifi start-lohs/start-softap} through the
 *       privileged shell, walking the {@link DirectConfig} degradation
 *       ladder (band/security are controllable; channel width is not
 *       exposed by the shell command and stays system-chosen).</li>
 *   <li>Normal: Wi-Fi Direct group first (API 29+ requests the 5GHz
 *       group-owner band via {@code WifiP2pConfig.Builder}; API 26-28
 *       creates a system-named group), falling back to the public
 *       {@code startLocalOnlyHotspot} (API 26+) where the system picks
 *       SSID/passphrase/band. The actual group frequency is read back
 *       and reported, never assumed.</li>
 * </ul>
 *
 * <p>Receiver side (API 29+): a {@code DIRECT-} SSID is joined as a
 * Wi-Fi Direct group first ({@code WifiP2pManager.connect}), falling
 * back to {@link WifiNetworkSpecifier} + {@code requestNetwork} +
 * {@code bindProcessToNetwork}; other SSIDs use the specifier directly.
 *
 * Credentials are generated locally (or user-customized), shown on
 * screen, and never logged; custom values are persisted by the UI layer
 * only, and the passphrase itself is never written to the log.
 */
public final class DirectHotspot {
    private DirectHotspot() {}

    public enum Method { CMD_LOCAL_ONLY, CMD_TETHERED, PUBLIC_LOCAL_ONLY, WIFI_P2P }

    /** A running sender hotspot. Stop it when the share ends. */
    public static final class Session {
        public final String ssid;
        public final String passphrase;
        public final Method method;
        /** Human description, e.g. "本地热点 · WPA3（兼容模式） · 5GHz". */
        public final String description;
        /** Requested bandwidth preference (MHz, 0=auto); system may differ. */
        public final int bandwidthPref;
        /** Hotspot interface IPv4 if it appeared, else null. */
        public volatile String ip;
        /** Actual P2P group frequency in MHz, 0 when unknown/not P2P. */
        public volatile int frequencyMhz;
        /** Why a preferred path fell back, shown to the user; may be null. */
        public volatile String fallbackNote;
        /** Whether the running SSID/passphrase are the user's custom values. */
        public volatile boolean customName;
        public volatile boolean customPass;
        /** Scene mode: bandwidth/channel attempt outcome, shown verbatim. */
        public volatile String sceneNote;
        /** Scene mode: requested channel frequency MHz, 0 = none requested. */
        public volatile int requestedFreqMhz;

        private final PrivShell shell;
        private WifiManager.LocalOnlyHotspotReservation reservation;
        private WifiP2pManager p2pManager;
        private WifiP2pManager.Channel p2pChannel;
        private volatile boolean stopped;

        Session(String ssid, String passphrase, Method method, String description,
                int bandwidthPref, PrivShell shell) {
            this.ssid = ssid;
            this.passphrase = passphrase;
            this.method = method;
            this.description = description;
            this.bandwidthPref = bandwidthPref;
            this.shell = shell;
        }

        public String linkLabel() {
            StringBuilder b = new StringBuilder("Direct · ").append(ssid);
            if (description != null && !description.isEmpty()) {
                b.append(" · ").append(description);
            }
            if (bandwidthPref > 0) {
                b.append(" · 带宽偏好 ").append(bandwidthPref).append("MHz（系统决定）");
            }
            if (ip != null) b.append(" · ").append(ip);
            if (fallbackNote != null && !fallbackNote.isEmpty()) {
                b.append("\n").append(fallbackNote);
            }
            return b.toString();
        }

        /** Best-effort stop; safe to call twice. Blocking: call off-UI. */
        public void stop() {
            if (stopped) return;
            stopped = true;
            AppLog.i("direct", "关闭发送端热点（" + method + "）");
            if (p2pManager != null && p2pChannel != null) {
                removeP2pGroup(p2pManager, p2pChannel);
                p2pManager = null;
                p2pChannel = null;
            }
            if (reservation != null) {
                try { reservation.close(); } catch (Exception ignored) { }
                reservation = null;
            }
            if (shell != null) {
                // Stop both flavours: harmless if only one was running.
                try { shell.exec(DirectConfig.stopCommand(true), 10); }
                catch (Exception ignored) { }
                try { shell.exec(DirectConfig.stopCommand(false), 10); }
                catch (Exception ignored) { }
            }
        }
    }

    // ------------------------------------------------------------- sender

    /**
     * Starts the sender hotspot. Blocking (shell ladder + IP poll + local
     * hotspot latch): call from a background thread.
     *
     * @param shell privileged shell for Root/ADB tiers, or null for normal
     * @throws Exception with a user-readable message when every path fails
     */
    public static Session startSender(Context ctx, PrivShell shell,
                                      String band, int bandwidthPref, boolean wpa3,
                                      String customSsid, String customPassphrase)
            throws Exception {
        SecureRandom rnd = new SecureRandom();
        boolean customName = DirectConfig.hasCustom(customSsid);
        boolean customPass = DirectConfig.hasCustom(customPassphrase);
        String ssid = customName ? customSsid : DirectConfig.randomSsid(rnd);
        String passphrase = customPass ? customPassphrase
                : DirectConfig.randomPassphrase(rnd);
        AppLog.i("direct", "热点凭据：名称" + (customName ? "自定义" : "随机")
                + "，密码" + (customPass ? "自定义" : "随机"));
        StringBuilder errors = new StringBuilder();

        if (shell != null) {
            List<DirectConfig.Attempt> ladder =
                    DirectConfig.attempts(ssid, passphrase, band, wpa3);
            for (DirectConfig.Attempt a : ladder) {
                PrivShell.Result r;
                try {
                    r = shell.exec(a.command, 20);
                } catch (Exception e) {
                    errors.append(a.description).append(": ").append(e.getMessage()).append('\n');
                    continue;
                }
                if (!DirectConfig.startLooksSuccessful(r.exit, r.stdout)) {
                    errors.append(a.description).append(": ").append(r.describe()).append('\n');
                    continue;
                }
                String ip = waitHotspotIp(5000);
                if (ip == null) {
                    // Command claimed success but no AP interface showed up:
                    // treat as failed rung and keep degrading.
                    errors.append(a.description).append(": 热点接口未出现\n");
                    try { shell.exec(DirectConfig.stopCommand(a.localOnly), 10); }
                    catch (Exception ignored) { }
                    continue;
                }
                Session s = new Session(ssid, passphrase,
                        a.localOnly ? Method.CMD_LOCAL_ONLY : Method.CMD_TETHERED,
                        a.description, bandwidthPref, shell);
                s.ip = ip;
                // Every rung of the ladder passes the same ssid/passphrase,
                // so these describe the running AP accurately.
                s.customName = customName;
                s.customPass = customPass;
                AppLog.i("direct", "热点已开启 · " + s.method + " · "
                        + a.description + " · " + ip);
                return s;
            }
        }

        // Normal tier: Wi-Fi Direct group first (5GHz requested on
        // API 29+), public local-only hotspot as fallback. Privileged
        // tiers keep the cmd-wifi ladder above and only fall back to
        // the public API, unchanged.
        String p2pError = null;
        if (shell == null) {
            DirectConfig.SenderPlan plan =
                    DirectConfig.senderPlan(Build.VERSION.SDK_INT, false);
            if (plan == DirectConfig.SenderPlan.P2P_THEN_LOCAL
                    || plan == DirectConfig.SenderPlan.P2P_LEGACY_THEN_LOCAL) {
                try {
                    Session s = startP2pGroup(ctx, bandwidthPref,
                            plan == DirectConfig.SenderPlan.P2P_LEGACY_THEN_LOCAL,
                            customSsid, customPassphrase);
                    // startP2pGroup already set these from what actually ran.
                    AppLog.i("direct", "Wi-Fi Direct 组已建立 · "
                            + DirectConfig.frequencyLabel(s.frequencyMhz)
                            + (s.ip != null ? " · " + s.ip : ""));
                    return s;
                } catch (Exception e) {
                    p2pError = e.getMessage();
                    AppLog.w("direct", "Wi-Fi Direct 建组失败，回退本地热点: "
                            + p2pError);
                }
            }
        }
        try {
            Session s = startPublicLocalOnly(ctx, bandwidthPref);
            // The system local-only hotspot names itself; the custom values
            // were NOT applied, so the flags must not claim otherwise (the UI
            // derives "本次使用自定义…" from them).
            s.customName = false;
            s.customPass = false;
            AppLog.i("direct", "本地热点已开启（频段由系统选择）"
                    + (s.ip != null ? " · " + s.ip : ""));
            if (p2pError != null) {
                s.fallbackNote = "Wi-Fi Direct 建组失败（" + p2pError
                        + "），已回退系统本地热点（频段由系统选择）";
            }
            if (customName || customPass) {
                String note = "系统本地热点由系统生成名称与密码，"
                        + "本次未使用自定义" + (customName && customPass
                                ? "名称和密码" : customName ? "名称" : "密码")
                        + "，请按上方实际显示连接";
                s.fallbackNote = s.fallbackNote == null ? note
                        : s.fallbackNote + "\n" + note;
            }
            return s;
        } catch (Exception e) {
            String msg = e.getMessage();
            if (p2pError != null) {
                msg = "Wi-Fi Direct 建组失败（" + p2pError
                        + "），回退系统本地热点也失败：" + msg;
            } else if (errors.length() > 0) {
                msg = "特权热点失败后回退系统本地热点也失败：" + msg
                        + "\n（若系统热点已开，请先关闭再重试）";
            }
            AppLog.e("direct", "热点开启失败: " + msg);
            throw new Exception(msg);
        }
    }


    // ------------------------------------------------- sender: Scene test

    /**
     * Scene-test sender hotspot: Direct + 5GHz + WPA2 with the bandwidth
     * preference pushed as far as the platform honestly allows.
     *
     * <p>Privileged tiers first try the hidden SoftApConfiguration path
     * (explicit channel + width) by reflection, then {@code cmd wifi}
     * with {@code -b 5 -f <DFS freq>} channel requests, then the normal
     * ladder. {@code cmd wifi} has no width knob, so even a successful
     * DFS request leaves the actual width to the framework/driver; the
     * session's {@code sceneNote} says exactly what happened instead of
     * pretending the width was forced. Normal tier requests the 5GHz P2P
     * group (existing behaviour) and likewise reports the limit.
     * Blocking: call off-UI.
     */
    public static Session startSenderScene(Context ctx, PrivShell shell,
                                           int bandwidthPref,
                                           String ssid, String passphrase)
            throws Exception {
        int width = SceneTest.effectiveBandwidthMhz(bandwidthPref);
        StringBuilder note = new StringBuilder();
        if (shell != null) {
            String softAp = tryHiddenSoftAp(ctx, ssid, passphrase, width);
            if (softAp == null) {
                String ip = waitHotspotIp(6000);
                if (ip != null) {
                    Session s = new Session(ssid, passphrase,
                            Method.CMD_TETHERED,
                            "隐藏 SoftApConfiguration · WPA2 · 5GHz · "
                                    + width + "MHz", bandwidthPref, shell);
                    s.ip = ip;
                    s.customName = true;
                    s.customPass = true;
                    s.requestedFreqMhz = SceneTest.dfsFreqCandidates(bandwidthPref)[0];
                    s.sceneNote = "已通过隐藏 SoftApConfiguration 下发信道 "
                            + s.requestedFreqMhz + "MHz / 带宽 " + width
                            + "MHz（实际生效以系统为准，报告会读实际链路）";
                    AppLog.i("scene", "隐藏 SoftAp 热点已开启 · " + ip);
                    return s;
                }
                softAp = "隐藏 SoftApConfiguration 调用未报错但热点接口未出现";
                try { shell.exec(DirectConfig.stopCommand(false), 10); }
                catch (Exception ignored) { }
                try { shell.exec(DirectConfig.stopCommand(true), 10); }
                catch (Exception ignored) { }
            }
            note.append("带宽真下发尝试：").append(softAp).append("；");
            // cmd wifi channel-frequency requests, DFS first.
            for (int freq : SceneTest.dfsFreqCandidates(bandwidthPref)) {
                String cmd = "cmd wifi start-lohs " + PrivShell.quote(ssid)
                        + " wpa2 " + PrivShell.quote(passphrase)
                        + " -b 5 -f " + freq;
                PrivShell.Result r;
                try {
                    r = shell.exec(cmd, 20);
                } catch (Exception e) {
                    continue;
                }
                if (!DirectConfig.startLooksSuccessful(r.exit, r.stdout)) {
                    try { shell.exec(DirectConfig.stopCommand(true), 10); }
                    catch (Exception ignored) { }
                    continue;
                }
                String ip = waitHotspotIp(5000);
                if (ip == null) {
                    try { shell.exec(DirectConfig.stopCommand(true), 10); }
                    catch (Exception ignored) { }
                    continue;
                }
                Session s = new Session(ssid, passphrase,
                        Method.CMD_LOCAL_ONLY,
                        "本地热点 · WPA2 · 5GHz · 请求信道 " + freq + "MHz",
                        bandwidthPref, shell);
                s.ip = ip;
                s.customName = true;
                s.customPass = true;
                s.requestedFreqMhz = freq;
                s.sceneNote = note + "已用 cmd wifi -b 5 -f " + freq
                        + " 请求" + (SceneTest.isDfsFreq(freq) ? " DFS" : "")
                        + "信道（ch" + SceneTest.channelOfFreq(freq)
                        + "）；cmd wifi 无带宽参数，" + width
                        + "MHz 宽度由系统/驱动决定，未假装已强制";
                AppLog.i("scene", "Scene 热点已开启 · " + s.sceneNote);
                return s;
            }
            note.append("DFS 信道请求未成功，回退普通特权阶梯（-b 5 · WPA2），"
                    + "带宽由系统决定");
            Session s = startSender(ctx, shell, SceneTest.BAND, bandwidthPref,
                    SceneTest.WPA3, ssid, passphrase);
            s.sceneNote = note.toString();
            return s;
        }
        Session s = startSender(ctx, null, SceneTest.BAND, bandwidthPref,
                SceneTest.WPA3, ssid, passphrase);
        s.sceneNote = "普通档无法指定信道/带宽：已请求 5GHz Wi-Fi Direct 组，"
                + "实际频段/带宽由系统决定（" + width + "MHz 仅为对标偏好）";
        return s;
    }

    /**
     * Attempts the hidden SoftApConfiguration start (explicit DFS channel
     * + channel width). Returns null when the call was accepted, else a
     * short failure reason. Non-system apps are normally refused; that
     * refusal is reported, not hidden.
     */
    private static String tryHiddenSoftAp(Context ctx, String ssid,
                                          String passphrase, int widthMhz) {
        try {
            if (Build.VERSION.SDK_INT < 30) {
                return "Android 11 以下无 SoftApConfiguration";
            }
            WifiManager wm = (WifiManager) ctx.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return "无 WifiManager";
            Class<?> builderCls = Class.forName(
                    "android.net.wifi.SoftApConfiguration$Builder");
            Object builder = builderCls.getDeclaredConstructor().newInstance();
            builderCls.getMethod("setSsid", String.class).invoke(builder, ssid);
            // SECURITY_TYPE_WPA2_PSK = 1
            builderCls.getMethod("setPassphrase", String.class, int.class)
                    .invoke(builder, passphrase, 1);
            // BAND_5GHZ = 2
            try {
                builderCls.getMethod("setBand", int.class).invoke(builder, 2);
            } catch (Exception ignored) { }
            int freq = SceneTest.dfsFreqCandidates(
                    widthMhz == SceneTest.AUTO_BANDWIDTH_MHZ ? 0 : widthMhz)[0];
            // CHANNEL_WIDTH_20/40/80/160MHZ = 0/1/2/3 in SoftApConfiguration.
            int widthConst = widthMhz >= 160 ? 3 : widthMhz >= 80 ? 2
                    : widthMhz >= 40 ? 1 : 0;
            try {
                builderCls.getMethod("setChannel", int.class, int.class)
                        .invoke(builder, freq, widthConst);
            } catch (Exception ignored) { }
            Object config = builderCls.getMethod("build").invoke(builder);
            // Hidden startTetheredHotspot(config, executor, callback).
            java.lang.reflect.Method start = null;
            for (java.lang.reflect.Method m : WifiManager.class.getDeclaredMethods()) {
                if (m.getName().equals("startTetheredHotspot")
                        && m.getParameterTypes().length >= 1
                        && m.getParameterTypes()[0].getName()
                                .endsWith("SoftApConfiguration")) {
                    start = m;
                    break;
                }
            }
            if (start == null) return "系统无隐藏 startTetheredHotspot 入口";
            start.setAccessible(true);
            Class<?>[] types = start.getParameterTypes();
            Object[] args = new Object[types.length];
            args[0] = config;
            for (int i = 1; i < types.length; i++) {
                if (types[i] == java.util.concurrent.Executor.class) {
                    args[i] = new java.util.concurrent.Executor() {
                        @Override public void execute(Runnable r) { r.run(); }
                    };
                } else {
                    args[i] = null;
                }
            }
            start.invoke(wm, args);
            return null;
        } catch (Exception e) {
            Throwable cause = e;
            if (e instanceof java.lang.reflect.InvocationTargetException
                    && ((java.lang.reflect.InvocationTargetException) e)
                            .getTargetException() != null) {
                cause = ((java.lang.reflect.InvocationTargetException) e)
                        .getTargetException();
            }
            String msg = cause.getClass().getSimpleName()
                    + (cause.getMessage() == null ? "" : ": " + cause.getMessage());
            if (msg.length() > 120) msg = msg.substring(0, 120) + "…";
            AppLog.w("scene", "隐藏 SoftApConfiguration 下发失败: " + msg);
            return "隐藏 SoftApConfiguration 被系统拒绝（" + msg + "）";
        }
    }

    // ------------------------------------------------- sender: Wi-Fi Direct

    /**
     * Creates a Wi-Fi Direct group as group owner. API 29+ names the
     * group {@code DIRECT-SB-XXXX} and requests the 5GHz band; the
     * system may still pick 2.4GHz, so the actual frequency is read
     * back from the group info and reported in the description.
     * API 26-28 creates a system-named group (band system-chosen).
     * Blocking: call off-UI.
     */
    private static Session startP2pGroup(Context ctx, int bandwidthPref,
                                         boolean legacy, String customSsid,
                                         String customPassphrase) throws Exception {
        WifiManager wm = (WifiManager) ctx.getApplicationContext()
                .getSystemService(Context.WIFI_SERVICE);
        if (wm != null && !wm.isWifiEnabled()) {
            throw new Exception("Wi-Fi 未开启，请先打开 Wi-Fi");
        }
        WifiP2pManager manager = (WifiP2pManager) ctx.getApplicationContext()
                .getSystemService(Context.WIFI_P2P_SERVICE);
        if (manager == null) throw new Exception("无法获取 Wi-Fi Direct 服务");
        WifiP2pManager.Channel channel = manager.initialize(
                ctx.getApplicationContext(), Looper.getMainLooper(), null);
        if (channel == null) throw new Exception("Wi-Fi Direct 初始化失败");

        SecureRandom rnd = new SecureRandom();
        String customGroup = DirectConfig.p2pSsidFor(customSsid);
        final String wantSsid = customGroup != null ? customGroup
                : DirectConfig.randomP2pSsid(rnd);
        final String wantPass = DirectConfig.hasCustom(customPassphrase)
                ? customPassphrase : DirectConfig.randomPassphrase(rnd);

        String lastError = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            final CountDownLatch latch = new CountDownLatch(1);
            final int[] failReason = {-1};
            WifiP2pManager.ActionListener listener =
                    new WifiP2pManager.ActionListener() {
                        @Override public void onSuccess() { latch.countDown(); }
                        @Override public void onFailure(int reason) {
                            failReason[0] = reason;
                            latch.countDown();
                        }
                    };
            try {
                if (legacy) {
                    manager.createGroup(channel, listener);
                } else {
                    WifiP2pConfig config = new WifiP2pConfig.Builder()
                            .setNetworkName(wantSsid)
                            .setPassphrase(wantPass)
                            .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
                            .build();
                    manager.createGroup(channel, config, listener);
                }
            } catch (SecurityException e) {
                throw new Exception("缺少附近设备/定位权限");
            }
            if (!latch.await(15, TimeUnit.SECONDS)) {
                lastError = "Wi-Fi Direct 建组超时";
            } else if (failReason[0] < 0) {
                // Request accepted; group formation is async, poll info.
                WifiP2pGroup group = pollGroupInfo(manager, channel, 8000);
                if (group != null && group.isGroupOwner()
                        && group.getNetworkName() != null
                        && !group.getNetworkName().isEmpty()) {
                    String ssid = group.getNetworkName();
                    String pass = group.getPassphrase();
                    if (pass == null || pass.isEmpty()) pass = legacy ? "" : wantPass;
                    if (!pass.isEmpty()) {
                        String ip = waitHotspotIp(6000);
                        if (ip != null) {
                            int freq = groupFrequency(group);
                            Session s = new Session(ssid, pass, Method.WIFI_P2P,
                                    p2pDescription(legacy, freq),
                                    bandwidthPref, null);
                            s.p2pManager = manager;
                            s.p2pChannel = channel;
                            s.frequencyMhz = freq;
                            s.ip = ip;
                            // A system-named group does not carry the custom
                            // values; report what actually runs.
                            s.customName = !legacy && customGroup != null;
                            s.customPass = !legacy && DirectConfig.hasCustom(customPassphrase);
                            if (legacy && (DirectConfig.hasCustom(customSsid)
                                    || DirectConfig.hasCustom(customPassphrase))) {
                                s.fallbackNote = "Android 8-9 为系统命名组，"
                                        + "本次未使用自定义名称/密码，"
                                        + "请按上方实际显示连接";
                            }
                            return s;
                        }
                        lastError = "Wi-Fi Direct 组已建但接口 IP 未出现";
                    } else {
                        lastError = "Wi-Fi Direct 组密码不可读";
                    }
                } else {
                    lastError = "Wi-Fi Direct 组信息未就绪";
                }
            } else {
                lastError = DirectConfig.p2pFailureText(failReason[0]);
            }
            // Clear any half-formed / residual group, then retry once.
            removeP2pGroup(manager, channel);
        }
        throw new Exception(lastError == null ? "Wi-Fi Direct 建组失败" : lastError);
    }

    private static String p2pDescription(boolean legacy, int freqMhz) {
        String freq = DirectConfig.frequencyLabel(freqMhz);
        if (freq != null) return "Wi-Fi Direct · 实际 " + freq;
        if (legacy) return "Wi-Fi Direct · 频段由系统选择";
        return "Wi-Fi Direct · 已请求 5GHz（实际频段未知）";
    }

    /** WifiP2pGroup.getFrequency() exists from API 30; 0 before that. */
    private static int groupFrequency(WifiP2pGroup group) {
        if (Build.VERSION.SDK_INT < 30) return 0;
        try {
            return group.getFrequency();
        } catch (Exception e) {
            return 0;
        }
    }

    private static WifiP2pGroup pollGroupInfo(WifiP2pManager manager,
                                              WifiP2pManager.Channel channel,
                                              long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            final CountDownLatch latch = new CountDownLatch(1);
            final WifiP2pGroup[] out = new WifiP2pGroup[1];
            try {
                manager.requestGroupInfo(channel,
                        new WifiP2pManager.GroupInfoListener() {
                            @Override public void onGroupInfoAvailable(
                                    WifiP2pGroup group) {
                                out[0] = group;
                                latch.countDown();
                            }
                        });
            } catch (SecurityException e) {
                return null;
            }
            try {
                if (!latch.await(2, TimeUnit.SECONDS)) return null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
            if (out[0] != null) return out[0];
            try { Thread.sleep(400); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    /** Best-effort removeGroup with a short wait. Blocking: call off-UI. */
    static void removeP2pGroup(WifiP2pManager manager,
                               WifiP2pManager.Channel channel) {
        if (manager == null || channel == null) return;
        final CountDownLatch latch = new CountDownLatch(1);
        try {
            manager.removeGroup(channel, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() { latch.countDown(); }
                @Override public void onFailure(int reason) { latch.countDown(); }
            });
            latch.await(3, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }
    }

    private static String waitHotspotIp(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            String ip = Fmt.hotspotIpv4();
            if (ip != null) return ip;
            try { Thread.sleep(250); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return Fmt.hotspotIpv4();
    }

    private static Session startPublicLocalOnly(Context ctx, int bandwidthPref)
            throws Exception {
        if (Build.VERSION.SDK_INT < 26) {
            throw new Exception("Direct 模式需要 Android 8.0 以上（系统本地热点 API）");
        }
        WifiManager wm = (WifiManager) ctx.getApplicationContext()
                .getSystemService(Context.WIFI_SERVICE);
        if (wm == null) throw new Exception("无法获取 Wi-Fi 服务");
        if (!wm.isWifiEnabled()) {
            throw new Exception("Wi-Fi 未开启，请先打开 Wi-Fi 再开 Direct 热点");
        }
        if (!locationServicesOn(ctx)) {
            throw new Exception("系统定位服务未开启，本地热点需要它；请开启定位后重试");
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final Session[] out = new Session[1];
        final String[] failure = new String[1];
        final WifiManager.LocalOnlyHotspotReservation[] reservation =
                new WifiManager.LocalOnlyHotspotReservation[1];
        Handler handler = new Handler(Looper.getMainLooper());
        try {
            wm.startLocalOnlyHotspot(new WifiManager.LocalOnlyHotspotCallback() {
                @Override public void onStarted(
                        WifiManager.LocalOnlyHotspotReservation res) {
                    reservation[0] = res;
                    String[] cred = readReservationCredentials(res);
                    Session s = new Session(cred[0], cred[1],
                            Method.PUBLIC_LOCAL_ONLY,
                            "系统本地热点（频段/带宽由系统选择）", bandwidthPref, null);
                    s.reservation = res;
                    out[0] = s;
                    latch.countDown();
                }

                @Override public void onFailed(int reason) {
                    failure[0] = localOnlyFailureText(reason);
                    latch.countDown();
                }

                @Override public void onStopped() {
                    if (out[0] == null && failure[0] == null) {
                        failure[0] = "系统本地热点已停止";
                        latch.countDown();
                    }
                }
            }, handler);
        } catch (SecurityException e) {
            throw new Exception("缺少热点权限（附近设备/定位），请授权后重试");
        }
        if (!latch.await(20, TimeUnit.SECONDS)) {
            throw new Exception("系统本地热点启动超时");
        }
        if (out[0] == null) {
            throw new Exception(failure[0] == null ? "系统本地热点启动失败" : failure[0]);
        }
        out[0].ip = waitHotspotIp(5000);
        return out[0];
    }

    private static String[] readReservationCredentials(
            WifiManager.LocalOnlyHotspotReservation res) {
        String ssid = "";
        String pass = "";
        try {
            if (Build.VERSION.SDK_INT >= 30 && res.getSoftApConfiguration() != null) {
                ssid = res.getSoftApConfiguration().getSsid();
                pass = res.getSoftApConfiguration().getPassphrase();
            }
        } catch (Exception ignored) {
        }
        if (ssid == null || ssid.isEmpty()) {
            try {
                WifiConfiguration cfg = res.getWifiConfiguration();
                if (cfg != null) {
                    ssid = stripQuotes(cfg.SSID);
                    pass = stripQuotes(cfg.preSharedKey);
                }
            } catch (Exception ignored) {
            }
        }
        return new String[]{ssid == null ? "" : ssid, pass == null ? "" : pass};
    }

    private static String stripQuotes(String s) {
        if (s == null) return "";
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    static String localOnlyFailureText(int reason) {
        switch (reason) {
            case WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE:
                return "与当前模式不兼容（可能系统热点/Wi-Fi 直连正在使用），请先关闭后重试";
            case WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL:
                return "没有可用信道，请关闭蓝牙或换个环境重试";
            case WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED:
                return "系统不允许开热点（运营商/策略限制）";
            default:
                return "系统本地热点启动失败（代码 " + reason + "）";
        }
    }

    public static boolean locationServicesOn(Context ctx) {
        try {
            LocationManager lm = (LocationManager) ctx.getSystemService(
                    Context.LOCATION_SERVICE);
            if (lm == null) return true;
            if (Build.VERSION.SDK_INT >= 28) return lm.isLocationEnabled();
            return lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
                    || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
        } catch (Exception e) {
            return true;
        }
    }

    // --------------------------------------------------- residual hotspot

    private static final Pattern RESIDUAL_SSID =
            Pattern.compile("ShareBridge-[A-Z0-9]{4}");

    /**
     * Best-effort residual check: a previous process may have died with
     * its cmd-wifi hotspot still up. Returns the SSID if {@code cmd wifi
     * status} mentions one of ours. Blocking: call off-UI.
     */
    public static String findResidualSsid(PrivShell shell, String customSsid) {
        if (shell == null) return null;
        try {
            PrivShell.Result r = shell.exec("cmd wifi status", 10);
            if (r.stdout != null) {
                if (DirectConfig.hasCustom(customSsid)
                        && r.stdout.contains(customSsid)) {
                    return customSsid;
                }
                Matcher m = RESIDUAL_SSID.matcher(r.stdout);
                if (m.find()) return m.group();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** Stops any cmd-wifi hotspot (residual cleanup). Blocking. */
    public static void stopAnyCmdHotspot(PrivShell shell) {
        if (shell == null) return;
        try { shell.exec(DirectConfig.stopCommand(true), 10); }
        catch (Exception ignored) { }
        try { shell.exec(DirectConfig.stopCommand(false), 10); }
        catch (Exception ignored) { }
    }

    // ----------------------------------------------------------- receiver

    public interface JoinListener {
        /** Bound to the hotspot; gatewayGuess may be null. */
        void onJoined(Network network, String gatewayGuess);
        void onJoinFailed(String message);
        void onLost();
    }

    /**
     * Joins the sender hotspot via WifiNetworkSpecifier (API 29+) and
     * binds this process to it. Returns the callback handle for
     * {@link #leave}. The system shows its own confirmation dialog.
     */
    public static ConnectivityManager.NetworkCallback join(
            Context ctx, String ssid, String passphrase, boolean wpa3,
            final JoinListener listener) {
        final ConnectivityManager cm = (ConnectivityManager) ctx
                .getSystemService(Context.CONNECTIVITY_SERVICE);
        WifiNetworkSpecifier.Builder spec = new WifiNetworkSpecifier.Builder()
                .setSsid(ssid);
        if (passphrase != null && !passphrase.isEmpty()) {
            if (wpa3) spec.setWpa3Passphrase(passphrase);
            else spec.setWpa2Passphrase(passphrase);
        }
        NetworkRequest request = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(spec.build())
                .build();
        final ConnectivityManager.NetworkCallback[] self = new ConnectivityManager.NetworkCallback[1];
        ConnectivityManager.NetworkCallback callback =
                new ConnectivityManager.NetworkCallback() {
                    // Callbacks keep arriving after we give up on this attempt
                    // (a still-registered request may report onAvailable, then
                    // onLost, then onUnavailable). Without a one-shot guard the
                    // UI saw duplicate failures and could retry twice.
                    private final java.util.concurrent.atomic.AtomicBoolean settled =
                            new java.util.concurrent.atomic.AtomicBoolean();
                    /** True only once we really bound to the network. */
                    private final java.util.concurrent.atomic.AtomicBoolean bound =
                            new java.util.concurrent.atomic.AtomicBoolean();

                    private boolean claim() { return settled.compareAndSet(false, true); }

                    @Override public void onAvailable(Network network) {
                        if (!claim()) return;
                        try {
                            if (!cm.bindProcessToNetwork(network)) {
                                listener.onJoinFailed(DirectConfig.joinFailureText(
                                        "系统未能把 ShareBridge 切换到该热点网络",
                                        false));
                                unregisterQuietly(cm, self[0]);
                                return;
                            }
                        } catch (Exception e) {
                            listener.onJoinFailed(DirectConfig.joinFailureText(e));
                            unregisterQuietly(cm, self[0]);
                            return;
                        }
                        bound.set(true);
                        listener.onJoined(network, gatewayGuess(cm, network));
                    }

                    @Override public void onUnavailable() {
                        if (!claim()) return;
                        listener.onJoinFailed(DirectConfig.joinFailureText(
                                "未能加入热点（密码错误、热点已关或系统弹窗被拒绝）",
                                false));
                    }

                    @Override public void onLost(Network network) {
                        // "settled" is also set by a failure, so testing it here
                        // reported "热点连接已断开" right after a join failure.
                        // Only a real bind can be lost.
                        if (bound.get()) listener.onLost();
                    }
                };
        self[0] = callback;
        try {
            cm.requestNetwork(request, callback, 60_000);
        } catch (Exception e) {
            // Android 17 throws synchronously here when CHANGE_NETWORK_STATE
            // is missing; report it through the same user-facing path.
            listener.onJoinFailed(DirectConfig.joinFailureText(e));
        }
        return callback;
    }

    /** Best-effort unregister so a failed attempt stops delivering callbacks. */
    private static void unregisterQuietly(ConnectivityManager cm,
                                          ConnectivityManager.NetworkCallback cb) {
        if (cm == null || cb == null) return;
        try { cm.unregisterNetworkCallback(cb); } catch (Exception ignored) { }
    }

    /** Unbinds the process and unregisters the join callback. */
    public static void leave(Context ctx,
                             ConnectivityManager.NetworkCallback callback) {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                try { cm.bindProcessToNetwork(null); } catch (Exception ignored) { }
                if (callback != null) {
                    try { cm.unregisterNetworkCallback(callback); }
                    catch (Exception ignored) { }
                }
            }
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------- receiver: Wi-Fi Direct

    /** Handle for an in-flight / established P2P join. */
    public static final class P2pJoin {
        private WifiP2pManager manager;
        private WifiP2pManager.Channel channel;
        private BroadcastReceiver receiver;
        private Handler handler;
        private Runnable timeout;
        private Runnable poll;
        private volatile boolean done;
        private volatile boolean joined;
    }

    /**
     * Joins an existing Wi-Fi Direct group by name/passphrase (API 29+).
     * The group owner is the sender; its address is reported through
     * {@link JoinListener#onJoined} as the gateway guess (network is
     * null: P2P traffic routes over the p2p interface by subnet, no
     * process binding). Failure (including a 45s timeout) is reported
     * once so the caller can fall back to WifiNetworkSpecifier.
     */
    public static P2pJoin joinP2p(Context ctx, final String ssid,
                                  String passphrase,
                                  final JoinListener listener) {
        final P2pJoin join = new P2pJoin();
        final Context app = ctx.getApplicationContext();
        WifiManager wm = (WifiManager) app.getSystemService(Context.WIFI_SERVICE);
        if (wm != null && !wm.isWifiEnabled()) {
            listener.onJoinFailed("Wi-Fi 未开启，请先打开 Wi-Fi");
            return join;
        }
        final WifiP2pManager manager = (WifiP2pManager) app
                .getSystemService(Context.WIFI_P2P_SERVICE);
        if (manager == null) {
            listener.onJoinFailed("无法获取 Wi-Fi Direct 服务");
            return join;
        }
        join.manager = manager;
        join.channel = manager.initialize(app, Looper.getMainLooper(), null);
        if (join.channel == null) {
            listener.onJoinFailed("Wi-Fi Direct 初始化失败");
            return join;
        }
        join.handler = new Handler(Looper.getMainLooper());

        final Runnable checkInfo = new Runnable() {
            @Override public void run() {
                if (join.done) return;
                try {
                    manager.requestConnectionInfo(join.channel,
                            new WifiP2pManager.ConnectionInfoListener() {
                                @Override public void onConnectionInfoAvailable(
                                        WifiP2pInfo info) {
                                    if (join.done || info == null) return;
                                    if (info.groupFormed
                                            && info.groupOwnerAddress != null) {
                                        join.done = true;
                                        join.joined = true;
                                        cancelP2pTimers(join);
                                        listener.onJoined(null,
                                                info.groupOwnerAddress
                                                        .getHostAddress());
                                    }
                                }
                            });
                } catch (SecurityException e) {
                    failP2pJoin(app, join, listener, "缺少附近设备/定位权限");
                }
            }
        };

        join.receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent intent) {
                if (WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION
                        .equals(intent.getAction())) {
                    checkInfo.run();
                }
            }
        };
        IntentFilter filter = new IntentFilter(
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(join.receiver, filter,
                        Context.RECEIVER_NOT_EXPORTED);
            } else {
                app.registerReceiver(join.receiver, filter);
            }
        } catch (Exception e) {
            listener.onJoinFailed(DirectConfig.joinFailureText(e));
            return join;
        }

        join.timeout = new Runnable() {
            @Override public void run() {
                failP2pJoin(app, join, listener,
                        "加入 Wi-Fi Direct 组超时（密码错误、组已关闭或系统未响应）");
            }
        };
        join.handler.postDelayed(join.timeout, 45_000);
        // Broadcasts can be missed on some ROMs; poll as a backstop.
        join.poll = new Runnable() {
            @Override public void run() {
                if (join.done) return;
                checkInfo.run();
                if (!join.done) join.handler.postDelayed(this, 2000);
            }
        };
        join.handler.postDelayed(join.poll, 2000);

        try {
            WifiP2pConfig config = new WifiP2pConfig.Builder()
                    .setNetworkName(ssid)
                    .setPassphrase(passphrase)
                    .build();
            manager.connect(join.channel, config,
                    new WifiP2pManager.ActionListener() {
                        @Override public void onSuccess() {
                            // Initiated; connection broadcast/poll decides.
                            checkInfo.run();
                        }

                        @Override public void onFailure(int reason) {
                            failP2pJoin(app, join, listener,
                                    DirectConfig.p2pFailureText(reason));
                        }
                    });
        } catch (SecurityException e) {
            failP2pJoin(app, join, listener, "缺少附近设备/定位权限");
        } catch (IllegalArgumentException e) {
            failP2pJoin(app, join, listener,
                    "Wi-Fi Direct 组名/密码不合规：" + e.getMessage());
        }
        return join;
    }

    private static void cancelP2pTimers(P2pJoin join) {
        if (join.handler != null) {
            if (join.timeout != null) join.handler.removeCallbacks(join.timeout);
            if (join.poll != null) join.handler.removeCallbacks(join.poll);
        }
    }

    private static void failP2pJoin(Context app, P2pJoin join,
                                    JoinListener listener, String message) {
        if (join.done) return;
        join.done = true;
        cancelP2pTimers(join);
        unregisterP2pReceiver(app, join);
        listener.onJoinFailed(message);
    }

    private static void unregisterP2pReceiver(Context app, P2pJoin join) {
        if (join.receiver != null) {
            try { app.unregisterReceiver(join.receiver); }
            catch (Exception ignored) { }
            join.receiver = null;
        }
    }

    /**
     * Leaves the P2P group and unregisters listeners. removeGroup is
     * async here (safe on UI); the group also dies with the sender.
     */
    public static void leaveP2p(Context ctx, P2pJoin join) {
        if (join == null) return;
        join.done = true;
        cancelP2pTimers(join);
        unregisterP2pReceiver(ctx.getApplicationContext(), join);
        if (join.manager != null && join.channel != null) {
            try {
                join.manager.removeGroup(join.channel,
                        new WifiP2pManager.ActionListener() {
                            @Override public void onSuccess() { }
                            @Override public void onFailure(int reason) { }
                        });
            } catch (Exception ignored) {
            }
            join.manager = null;
            join.channel = null;
        }
    }

    private static String gatewayGuess(ConnectivityManager cm, Network network) {
        try {
            LinkProperties lp = cm.getLinkProperties(network);
            if (lp != null) {
                for (RouteInfo route : lp.getRoutes()) {
                    if (route.isDefaultRoute() && route.getGateway() != null) {
                        String gw = route.getGateway().getHostAddress();
                        if (gw != null && DirectConfig.parseIpv4(gw) >= 0) return gw;
                    }
                }
                for (android.net.LinkAddress la : lp.getLinkAddresses()) {
                    InetAddress a = la.getAddress();
                    if (a != null) {
                        String guess = DirectConfig.guessGateway(a.getHostAddress());
                        if (guess != null) return guess;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }
}
