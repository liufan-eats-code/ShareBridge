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
import android.app.AlertDialog;
import android.content.ContentUris;
import android.content.DialogInterface;
import android.content.ContentValues;
import android.database.Cursor;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.media.MediaPlayer;
import android.graphics.ImageFormat;
import android.util.LruCache;
import android.util.Size;
import android.hardware.Camera;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.VideoView;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Date;
import java.util.Locale;
import java.text.SimpleDateFormat;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.Map;

public class MainActivity extends Activity {
    /** Guards concurrent self-tests; a finished run can be started again. */
    private boolean selfTestRunning = false;
    private static final int REQ_PICK = 41;
    private static final int REQ_PICK_FOLDER = 44;
    private static final int REQ_EXPORT_LOG = 46;
    private static final int REQ_CAMERA = 47;
    private static final int REQ_MEDIA = 48;
    private static final int REQ_MEDIA_UPGRADE = 49;
    private static final int REQ_REMOTE_UPLOAD = 50;
    private static final int REQ_REMOTE_UPLOAD_FOLDER = 51;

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
    /** Empty directories from picked folders (rel paths), sent with the share. */
    private final List<String> pickedDirs = new ArrayList<>();
    // Picked-files window state (fixed-height inner scroll on the send page).
    private ScrollView pickedScroll;
    private LinearLayout pickedRows;
    private TextView pickedHeadText;
    private int pickedShown = 60;
    // --- Privilege modes (send/recv independent, persisted) ---
    private PrivilegeMode sendMode = PrivilegeMode.NORMAL;
    private PrivilegeMode recvMode = PrivilegeMode.NORMAL;
    // --- Transport modes (LAN / Direct hotspot, send/recv independent) ---
    private TransportMode sendTransport = TransportMode.LAN;
    private TransportMode recvTransport = TransportMode.LAN;
    private String directBand = "any";
    private int directBandwidth = 0;
    private boolean directWpa3 = true;
    private String directSsid = "";
    private String directPassword = "";
    private DirectHotspot.Session directSession;
    private volatile boolean directStartCancelled;
    private String residualSsid;
    private boolean residualChecked;
    private ConnectivityManager.NetworkCallback directJoinCallback;
    private DirectHotspot.P2pJoin directP2pJoin;
    private boolean directP2pTried;
    private volatile boolean directBound;
    private String directGateway;
    private String directJoinedSsid;
    private boolean directJoinRetriedWpa3;
    private Runnable directProbeRunnable;
    private String directAutoSession;
    private TextView directRecvStatus;
    private EditText directSsidBox;
    private EditText directPassBox;
    private Runnable pendingDirectAction;
    private static final int REQ_DIRECT_PERM = 45;
    private RootPrivShell rootPrivShell;
    private AdbPrivShell adbPrivShell;
    private AdbShellManager adbShellManager;
    /** ADB shell source: built-in wireless debugging or external Shizuku. */
    private AdbSource adbSource = AdbSource.BUILTIN;
    private ShizukuPrivShell shizukuPrivShell;
    private ShizukuShellManager shizukuManager;
    private rikka.shizuku.Shizuku.OnRequestPermissionResultListener shizukuPermListener;
    private rikka.shizuku.Shizuku.OnBinderReceivedListener shizukuBinderListener;
    private rikka.shizuku.Shizuku.OnBinderDeadListener shizukuBinderDeadListener;
    /** Current screen name, for refreshing after ADB pair/connect. */
    private String screen = "home";
    /** Root-receive target for the in-flight pull, or null for normal receive. */
    private String pullRootTarget;
    private File pullStageDir;
    // --- App-bundle receive state (install APK, then restore data) ---
    private List<String> pullBundlePkgs = new ArrayList<>();
    private final java.util.concurrent.atomic.AtomicBoolean pullBundleRestore =
            new java.util.concurrent.atomic.AtomicBoolean(true);
    private boolean pullBundleRestoreActive;
    // --- App picker state (selection survives search/system toggle) ---
    private static final class AppEntry {
        String label, pkg, versionName;
        long versionCode;
        boolean system;
        Drawable icon;
        String sourceDir;
        String[] splitDirs;
    }
    private List<AppEntry> allApps = new ArrayList<>();
    private boolean appsLoaded;
    private final java.util.Set<String> appSelected = new LinkedHashSet<>();
    private String appFilter = "";
    private boolean appShowSystem;
    private final java.util.concurrent.atomic.AtomicBoolean appIncludeCache =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicBoolean appForceStop =
            new java.util.concurrent.atomic.AtomicBoolean(true);
    private LinearLayout appListView;
    private TextView appBarText;
    // --- Root browser state (selection survives navigation and back) ---
    private boolean rootBrowserPickDir;
    private String rootBrowserPath = "/sdcard";
    private List<RootBrowser.Entry> rootBrowserEntries = new ArrayList<>();
    private final java.util.Set<String> rootBrowserSelected = new LinkedHashSet<>();
    private String rootBrowserFilter = "";
    private boolean rootBrowserTruncated;
    private boolean rootBrowserLoadedOk;
    private int rootBrowserGen;
    private LinearLayout rootBrowserList;
    private TextView rootBrowserPathText;
    private TextView rootBrowserBarText;
    private View rootBrowserBar;
    private final List<TransferEngine.Item> activeItems = new ArrayList<>();

    private final Map<String, Discovered> discovered =
            java.util.Collections.synchronizedMap(new LinkedHashMap<String, Discovered>());
    private volatile DatagramSocket beaconSocket;
    private volatile boolean discovering;
    private Runnable discoveryProbeRunnable;
    // QR connect state: hosts left to try, payload waiting for hotspot join.
    private final java.util.ArrayDeque<String> qrHostsLeft = new java.util.ArrayDeque<>();
    private ConnectQr.Payload qrPending;
    private int qrPort = TransferEngine.PORT;
    private String qrCode = "";
    private String qrName = "对端设备";
    private Camera scanCamera;
    private boolean scanDecoding;
    // --- System-media picker state (recordings / photos / videos) ---
    private static final class MediaEntry {
        long id;
        Uri uri;
        String name;
        long size;
        long dateSec;
        long durationMs;
        String relativePath;
        String dataPath;
        String bucket;
        String mime;
        /** PHOTO/VIDEO in the merged picker; null for recordings. */
        MediaLibrary.Kind kind;
        boolean isVideo() { return kind == MediaLibrary.Kind.VIDEO; }
    }
    private MediaLibrary.Category mediaCategory;
    private MediaLibrary.Category pendingMediaCategory;
    private final List<MediaEntry> mediaItems = new ArrayList<>();
    private final Map<String, MediaEntry> mediaSelected = new LinkedHashMap<>();
    private String mediaFilter = "";
    private MediaLibrary.Filter mediaFilterKind = MediaLibrary.Filter.ALL;
    private boolean mediaRestoringFilter;
    private boolean mediaLoading;
    private boolean mediaHasMore;
    private boolean mediaFallbackAllAudio;
    private String mediaError;
    /** Non-fatal note (e.g. one of photo/video query failed). */
    private String mediaNotice;
    private int mediaGen;
    private int mediaRenderLimit;
    private LinearLayout mediaListView;
    private TextView mediaBarText;
    private final java.util.concurrent.ExecutorService thumbPool =
            java.util.concurrent.Executors.newFixedThreadPool(3);
    private final LruCache<String, Bitmap> thumbCache =
            new LruCache<String, Bitmap>(24 * 1024 * 1024) {
                @Override protected int sizeOf(String key, Bitmap value) {
                    return value.getByteCount();
                }
            };
    // --- Full-screen media preview state (photos/videos only) ---
    private View previewView;
    private List<MediaEntry> previewList = new ArrayList<>();
    private int previewIndex = -1;
    private int previewGen;
    private ZoomImageView previewImage;
    private VideoView previewVideo;
    private TextView previewTitle;
    private TextView previewMeta;
    private TextView previewCounter;
    private TextView previewSelectBtn;
    private TextView previewPrevBtn;
    private TextView previewNextBtn;
    private TextView previewStatus;
    private LinearLayout previewVideoControls;
    private AudioPreview.Bar previewAudioBar;
    private AudioPreview.Bar pickerAudioBar;
    private LinearLayout pickerAudioHost;
    private TextView previewPlayBtn;
    private SeekBar previewSeek;
    private TextView previewTime;
    private boolean previewScrubbing;
    private Bitmap previewBitmap;
    private final Runnable previewTick = new Runnable() {
        @Override public void run() {
            updatePreviewProgress();
            if (previewView != null && previewVideo != null) {
                ui.postDelayed(this, 250);
            }
        }
    };

    // --- post-connection remote file access (远程文件) ---
    private boolean allowRemote = true;
    private RemoteFiles.Peer remotePeer;
    private String remotePath = "/";
    private List<RemoteFs.Entry> remoteEntries = new ArrayList<>();
    private final java.util.Set<String> remoteSelected = new LinkedHashSet<>();
    private String remoteFilter = "";
    private int remoteGen;
    private LinearLayout remoteListView;
    private TextView remoteStatusText;
    private final java.util.concurrent.atomic.AtomicBoolean remoteBusy =
            new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean remoteCancel =
            new java.util.concurrent.atomic.AtomicBoolean();

    private AiAssistant aiAssistant;
    /** Sources behind the AI file index, keyed by candidate id. */
    private final Map<Integer, Source> aiIndexSources = new LinkedHashMap<>();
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
        /** Non-secret beacon session id (v2 beacons carry no pairing code). */
        String session, name;
        int port;
        String host;
        long seenAt;
        int count;
        Discovered(String session, String name, int port, String host, int count) {
            this.session = session; this.name = name; this.port = port; this.host = host; this.count = count;
            this.seenAt = System.currentTimeMillis();
        }
    }

    // ------------------------------------------------------------- lifecycle

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        AppLog.init(this);
        Window w = getWindow();
        w.setStatusBarColor(Theme.BG);
        w.setNavigationBarColor(Theme.BG);
        if (Build.VERSION.SDK_INT >= 30) {
            w.setNavigationBarContrastEnforced(false);
        }
        w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        int flags = 0;
        if (Build.VERSION.SDK_INT >= 23) {
            flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        }
        if (Build.VERSION.SDK_INT >= 26) {
            flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        }
        if (flags != 0) w.getDecorView().setSystemUiVisibility(flags);
        deviceName = Build.MANUFACTURER + " " + Build.MODEL;
        prefs = getSharedPreferences(PREF, MODE_PRIVATE);
        connSetting = readInt("conns", 0);
        adbSource = AdbSource.fromPref(prefs.getString("adb_source", "builtin"));
        sendMode = PrivilegeMode.fromPref(prefs.getString("send_privilege", "normal"));
        recvMode = PrivilegeMode.fromPref(prefs.getString("recv_privilege", "normal"));
        sendTransport = TransportMode.fromPref(prefs.getString("send_transport", "lan"));
        recvTransport = TransportMode.fromPref(prefs.getString("recv_transport", "lan"));
        directBand = prefs.getString("direct_band", "any");
        if (directBand == null) directBand = "any";
        directBandwidth = readInt("direct_bandwidth", 0);
        directWpa3 = prefs.getBoolean("direct_wpa3", true);
        // Sender-side custom hotspot credentials. Deliberately NOT the
        // direct_ssid/direct_pass keys: those remember the peer's hotspot on
        // the receive screen, and sharing one key made the two overwrite
        // each other.
        directSsid = prefs.getString("direct_custom_ssid", "");
        if (directSsid == null) directSsid = "";
        directPassword = prefs.getString("direct_custom_pass", "");
        if (directPassword == null) directPassword = "";
        selfTestEnabled = prefs.getBoolean("selftest_on", false);
        sceneBandwidth = readInt("scene_bandwidth", 0);
        scenePassphrase = prefs.getString("scene_passphrase", "");
        if (scenePassphrase == null) scenePassphrase = "";
        allowRemote = prefs.getBoolean("allow_remote", true);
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
        registerShizukuListeners();
        buildShell();
        aiAssistant = new AiAssistant(this, root, aiHost());
        aiAssistant.attach();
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

    @Override protected void onResume() {
        super.onResume();
        // Returning from system settings (all-files access, wireless
        // debugging) or the Shizuku app: re-render the confirm screen so
        // placement scope, warnings and the default-on restore toggle
        // reflect the permission just granted.
        if ("confirm".equals(screen) && pull != null && pull.manifestReady()) {
            showConfirm();
        }
    }

    @Override protected void onPause() {
        super.onPause();
        if (previewVideo != null && previewVideo.isPlaying()) {
            previewVideo.pause();
            updatePreviewPlayBtn();
        }
    }

    @Override public void onBackPressed() {
        if (previewView != null) {
            closePreview();
            return;
        }
        if (aiAssistant != null && aiAssistant.isWindowOpen()) {
            aiAssistant.closeWindow();
            return;
        }
        super.onBackPressed();
    }

    @Override protected void onDestroy() {
        AudioPreview.stop();
        closePreview(false);
        super.onDestroy();
        stopScanCamera();
        stopDiscovery();
        if (share != null) share.endSession();
        if (pull != null) pull.endSession();
        leaveDirectReceiver();
        final DirectHotspot.Session session = directSession;
        directSession = null;
        if (session != null) {
            // Best effort: reservation close is synchronous, shell stop
            // commands run on a daemon thread so destroy never blocks.
            Thread t = new Thread(new Runnable() {
                @Override public void run() { session.stop(); }
            }, "direct-stop");
            t.setDaemon(true);
            t.start();
        }
        SceneTransferService.stop(this);
        unregisterShizukuListeners();
        closePrivShells();
    }

    // ------------------------------------------------------- privilege modes

    private AdbShellManager adbManager() {
        if (adbShellManager == null) adbShellManager = new AdbShellManager(this, prefs);
        return adbShellManager;
    }

    private ShizukuShellManager shizukuManager() {
        if (shizukuManager == null) shizukuManager = new ShizukuShellManager(this);
        return shizukuManager;
    }

    /**
     * Capability level for a mode under the current ADB source. Shizuku
     * uid is only queried when it can matter (ADB + Shizuku source).
     */
    private int levelFor(PrivilegeMode mode) {
        int uid = mode == PrivilegeMode.ADB && adbSource == AdbSource.SHIZUKU
                ? shizukuManager().uid() : -1;
        return mode.effectiveLevel(adbSource, uid);
    }

    /** Switches ADB source: persists, closes the old source's shell pool. */
    private void setAdbSource(AdbSource source) {
        if (source == adbSource) return;
        adbSource = source;
        prefs.edit().putString("adb_source", source.prefValue).apply();
        // Close both ADB pools so no channel from the old source is reused.
        if (adbPrivShell != null) adbPrivShell.close();
        if (shizukuPrivShell != null) shizukuPrivShell.close();
        AppLog.i("priv", "ADB 来源切换为 " + source.label);
        toast("ADB 来源：" + source.label);
    }

    private void registerShizukuListeners() {
        try {
            shizukuPermListener =
                    new rikka.shizuku.Shizuku.OnRequestPermissionResultListener() {
                        @Override public void onRequestPermissionResult(
                                int requestCode, int grantResult) {
                            if (requestCode != ShizukuShellManager.REQUEST_CODE) return;
                            AppLog.i("shizuku", "授权结果："
                                    + (grantResult == PackageManager.PERMISSION_GRANTED
                                            ? "已授权 · " + shizukuManager().describe()
                                            : "被拒绝"));
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    toast(grantResult
                                            == PackageManager.PERMISSION_GRANTED
                                            ? shizukuManager().describe()
                                            : "Shizuku 授权被拒绝（可切回内置无线调试）");
                                    refreshScreen();
                                }
                            });
                        }
                    };
            rikka.shizuku.Shizuku.addRequestPermissionResultListener(shizukuPermListener);
            shizukuBinderListener =
                    new rikka.shizuku.Shizuku.OnBinderReceivedListener() {
                        @Override public void onBinderReceived() {
                            AppLog.i("shizuku", "Shizuku 服务已连接 · "
                                    + shizukuManager().describe());
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    if (adbSource == AdbSource.SHIZUKU) refreshScreen();
                                }
                            });
                        }
                    };
            rikka.shizuku.Shizuku.addBinderReceivedListenerSticky(shizukuBinderListener);
            shizukuBinderDeadListener =
                    new rikka.shizuku.Shizuku.OnBinderDeadListener() {
                        @Override public void onBinderDead() {
                            AppLog.w("shizuku", "Shizuku 服务断开");
                            if (shizukuPrivShell != null) shizukuPrivShell.close();
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    if (adbSource == AdbSource.SHIZUKU) refreshScreen();
                                }
                            });
                        }
                    };
            rikka.shizuku.Shizuku.addBinderDeadListener(shizukuBinderDeadListener);
        } catch (Throwable ignored) {
            // Shizuku API unavailable: built-in source still works.
        }
    }

    private void unregisterShizukuListeners() {
        try {
            if (shizukuPermListener != null) {
                rikka.shizuku.Shizuku
                        .removeRequestPermissionResultListener(shizukuPermListener);
            }
            if (shizukuBinderListener != null) {
                rikka.shizuku.Shizuku.removeBinderReceivedListener(shizukuBinderListener);
            }
            if (shizukuBinderDeadListener != null) {
                rikka.shizuku.Shizuku.removeBinderDeadListener(shizukuBinderDeadListener);
            }
        } catch (Throwable ignored) {
        }
        shizukuPermListener = null;
        shizukuBinderListener = null;
        shizukuBinderDeadListener = null;
    }

    /** Shared privileged shell for a mode (null for NORMAL). Pool is reusable. */
    private PrivShell shellFor(PrivilegeMode mode) {
        if (mode == PrivilegeMode.ROOT) {
            if (rootPrivShell == null) rootPrivShell = new RootPrivShell();
            return rootPrivShell;
        }
        if (mode == PrivilegeMode.ADB) {
            if (adbSource == AdbSource.SHIZUKU) {
                if (shizukuPrivShell == null) {
                    shizukuPrivShell = new ShizukuPrivShell(shizukuManager());
                }
                return shizukuPrivShell;
            }
            if (adbPrivShell == null) adbPrivShell = new AdbPrivShell(adbManager());
            return adbPrivShell;
        }
        return null;
    }

    private void closePrivShells() {
        if (rootPrivShell != null) rootPrivShell.close();
        if (adbPrivShell != null) adbPrivShell.close();
        if (shizukuPrivShell != null) shizukuPrivShell.close();
    }

    /** Closes the send-side pool when a share ends/cancels (reusable later). */
    private void closeSendShell() {
        PrivShell shell = shellFor(sendMode);
        if (shell != null) shell.close();
    }

    /**
     * Verifies the mode's privilege is actually usable (connecting ADB if
     * needed); returns an error message or null. Background thread only:
     * may pop the su dialog or do mDNS discovery.
     */
    private String privShellError(PrivilegeMode mode) {
        if (mode == PrivilegeMode.ROOT) {
            RootShell.State st = RootShell.probe(false);
            if (st == RootShell.State.GRANTED) return null;
            return st == RootShell.State.NO_SU
                    ? "未检测到 su，Root 模式不可用"
                    : "Root 未授权（请在设置里请求授权）";
        }
        if (mode == PrivilegeMode.ADB) {
            try {
                if (adbSource == AdbSource.SHIZUKU) {
                    shizukuManager().ensureReady();
                } else {
                    adbManager().ensureConnected();
                }
                return null;
            } catch (Exception e) {
                return e.getMessage();
            }
        }
        return null;
    }

    /**
     * What this device exposes to an approved peer for remote browsing.
     * Scope follows the mode picked before connecting (send mode when we
     * are the sender, receive mode when we are the receiver); the master
     * switch can turn it off entirely.
     */
    private RemoteFiles.Provider remoteProvider(final boolean forSend) {
        return new RemoteFiles.Provider() {
            @Override public int level() {
                return levelFor(forSend ? sendMode : recvMode);
            }
            @Override public PrivShell shell() {
                PrivilegeMode mode = forSend ? sendMode : recvMode;
                if (mode == PrivilegeMode.NORMAL) return null;
                if (privShellError(mode) != null) return null;
                return shellFor(mode);
            }
            @Override public boolean enabled() { return allowRemote; }
            @Override public String deviceName() { return deviceName; }
            @Override public File tempDir() {
                File ext = getExternalFilesDir(null);
                return new File(ext == null ? getFilesDir() : ext, "remote-tmp");
            }
        };
    }

    /** Peer remote host from whichever side of the session we are on. */
    private RemoteFiles.Peer currentPeerRemote() {
        if (pull != null && pull.peerRemote() != null) return pull.peerRemote();
        if (share != null && share.peerRemote() != null) return share.peerRemote();
        return null;
    }

    /**
     * True only while the engine really keeps this session up. The old
     * fallback (peer advertised + we allow remote + an engine object exists)
     * was true for a failed transfer too, so a broken session still rendered
     * "连接保持中" and skipped the direct-hotspot cleanup.
     */
    private boolean remoteSessionAlive() {
        if (share != null && share.sessionKept()) return true;
        return pull != null && pull.sessionKept();
    }

    /** Ends the kept session and all transport state tied to it. */
    private void endRemoteSession() {
        if (share != null) share.endSession();
        if (pull != null) pull.endSession();
        share = null;
        pull = null;
        remotePeer = null;
        remoteSelected.clear();
        stopDirectSenderAsync();
        leaveDirectReceiver();
        closeSendShell();
        startDiscovery();
        sceneActive = false;
        AppLog.i("remote", "远程会话已结束");
    }

    private void refreshScreen() {
        if ("settings".equals(screen)) showSettings();
        else if ("send".equals(screen)) showSend();
        else if ("receive".equals(screen)) showReceive();
        else if ("confirm".equals(screen) && pull != null && pull.manifestReady()) showConfirm();
    }

    /** Opens the system "all files access" grant page for this app. */
    private void openAllFilesAccessSettings() {
        if (Build.VERSION.SDK_INT < 30) {
            toast("请到系统设置中授予文件访问权限");
            return;
        }
        try {
            Intent i = new Intent(
                    android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            try {
                startActivity(new Intent(
                        android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            } catch (Exception ignored) {
                toast("请到系统设置中授予文件访问权限");
            }
        }
    }

    /** Opens wireless debugging settings (falls back to developer settings). */
    private void openWirelessDebuggingSettings() {
        String[] actions = {
                "android.settings.WIRELESS_DEBUGGING_SETTINGS",
                android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS,
                android.provider.Settings.ACTION_SETTINGS,
        };
        for (String action : actions) {
            try {
                startActivity(new Intent(action));
                return;
            } catch (Exception ignored) {
            }
        }
        toast("请手动打开：设置 → 开发者选项 → 无线调试");
    }

    /** One-tap ADB reconnect in the background, then refresh the screen. */
    private void adbConnectAsync() {
        toast("正在连接内置 ADB…");
        new Thread(new Runnable() {
            @Override public void run() {
                String msg;
                try {
                    adbManager().ensureConnected();
                    msg = adbManager().describe();
                } catch (Exception e) {
                    msg = e.getMessage();
                }
                final String text = msg;
                ui.post(new Runnable() {
                    @Override public void run() {
                        toast(text);
                        refreshScreen();
                    }
                });
            }
        }, "adb-connect").start();
    }

    /**
     * Pairing dialog: mDNS auto-fills the pairing port; user reads the
     * 6-digit code from wireless debugging settings (split-screen helps)
     * and enters it here. The code is used once and never stored.
     */
    private void showAdbPairDialog() {
        if (!AdbShellManager.supported()) {
            toast("内置 ADB 需要 Android 11 以上（无线调试）");
            return;
        }
        LinearLayout box = Ui.column(this);
        int pad = Theme.dp(this, 20);
        box.setPadding(pad, pad, pad, 0);
        box.addView(Ui.text(this,
                "1. 点「打开无线调试设置」，开启无线调试\n"
                        + "2. 点「使用配对码配对设备」，记下配对码与端口\n"
                        + "3. 回到这里输入（可用分屏同时看）\n"
                        + "配对端口会尝试自动发现填入。",
                12, Theme.TEXT_DIM, Theme.body()));
        box.addView(Ui.spacer(this, 14));
        final EditText portBox = new EditText(this);
        portBox.setHint("配对端口（如 37123）");
        portBox.setInputType(InputType.TYPE_CLASS_NUMBER);
        portBox.setTextColor(Theme.TEXT);
        portBox.setHintTextColor(Theme.TEXT_MUTE);
        portBox.setSingleLine(true);
        box.addView(portBox);
        box.addView(Ui.spacer(this, 10));
        final EditText codeBox = new EditText(this);
        codeBox.setHint("6 位配对码");
        codeBox.setInputType(InputType.TYPE_CLASS_NUMBER);
        codeBox.setTextColor(Theme.TEXT);
        codeBox.setHintTextColor(Theme.TEXT_MUTE);
        codeBox.setSingleLine(true);
        box.addView(codeBox);
        box.addView(Ui.spacer(this, 14));
        TextView openSettings = Ui.ghost(this, "打开无线调试设置");
        openSettings.setOnClickListener(x -> openWirelessDebuggingSettings());
        box.addView(openSettings);

        final io.github.muntashirakon.adb.android.AdbMdns[] mdns =
                new io.github.muntashirakon.adb.android.AdbMdns[1];
        try {
            mdns[0] = adbManager().discoverPort(true, new AdbShellManager.PortListener() {
                @Override public void onPort(final int port) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (portBox.getText().toString().trim().isEmpty()) {
                                portBox.setText(String.valueOf(port));
                            }
                        }
                    });
                }
            });
        } catch (Exception ignored) {
        }

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("配对内置 ADB")
                .setView(box)
                .setPositiveButton("配对", null)
                .setNegativeButton("取消", null)
                .setOnDismissListener(new DialogInterface.OnDismissListener() {
                    @Override public void onDismiss(DialogInterface d) {
                        if (mdns[0] != null) {
                            try { mdns[0].stop(); } catch (Exception ignored) { }
                        }
                    }
                })
                .create();
        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override public void onShow(DialogInterface d) {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                        .setOnClickListener(new View.OnClickListener() {
                            @Override public void onClick(View v) {
                                final int port;
                                try {
                                    port = Integer.parseInt(
                                            portBox.getText().toString().trim());
                                } catch (NumberFormatException e) {
                                    toast("请输入配对端口");
                                    return;
                                }
                                final String code = codeBox.getText().toString().trim();
                                if (code.length() < 6) {
                                    toast("请输入 6 位配对码");
                                    return;
                                }
                                toast("正在配对…");
                                new Thread(new Runnable() {
                                    @Override public void run() {
                                        String msg;
                                        boolean ok = false;
                                        try {
                                            ok = adbManager().pair(port, code);
                                            if (ok) {
                                                try {
                                                    adbManager().ensureConnected();
                                                } catch (Exception ignored) {
                                                }
                                                msg = "配对成功 · " + adbManager().describe();
                                            } else {
                                                msg = "配对失败：请核对配对码与端口（码会过期）";
                                            }
                                        } catch (Exception e) {
                                            msg = "配对失败：" + e.getMessage();
                                        }
                                        final String text = msg;
                                        final boolean done = ok;
                                        ui.post(new Runnable() {
                                            @Override public void run() {
                                                toast(text);
                                                if (done) {
                                                    dialog.dismiss();
                                                    refreshScreen();
                                                }
                                            }
                                        });
                                    }
                                }, "adb-pair").start();
                            }
                        });
            }
        });
        dialog.show();
    }

    /**
     * ADB source selector + status/actions, used in privilege cards,
     * settings and the bundle confirm card. Source is device-level:
     * built-in wireless debugging or external Shizuku.
     */
    private void addAdbActions(LinearLayout card) {
        card.addView(Ui.label(this, "ADB 来源"));
        card.addView(Ui.spacer(this, 8));
        ChoiceRow sourcePicker = new ChoiceRow(this,
                new String[]{"内置无线调试", "外置 Shizuku"}, adbSource.ordinal());
        sourcePicker.setOnPick(new ChoiceRow.OnPick() {
            @Override public void onPick(int index, String label) {
                setAdbSource(AdbSource.values()[index]);
                refreshScreen();
            }
        });
        card.addView(sourcePicker);
        card.addView(Ui.spacer(this, 10));
        if (adbSource == AdbSource.SHIZUKU) {
            addShizukuActions(card);
        } else {
            addBuiltinAdbActions(card);
        }
    }

    /** Built-in wireless debugging status + pair/connect actions. */
    private void addBuiltinAdbActions(LinearLayout card) {
        AdbShellManager.Status st = adbManager().status();
        card.addView(Ui.mono(this, adbManager().describe(), 11,
                st == AdbShellManager.Status.CONNECTED ? Theme.GREEN : Theme.AMBER));
        if (st == AdbShellManager.Status.UNSUPPORTED) return;
        card.addView(Ui.spacer(this, 10));
        LinearLayout row = Ui.row(this);
        TextView pair = Ui.ghost(this, st == AdbShellManager.Status.UNPAIRED
                ? "配对无线调试" : "重新配对");
        pair.setOnClickListener(x -> showAdbPairDialog());
        row.addView(pair, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(Ui.hspacer(this, 10));
        TextView connect = Ui.ghost(this, "一键连接");
        connect.setOnClickListener(x -> adbConnectAsync());
        row.addView(connect, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(row);
        card.addView(Ui.spacer(this, 8));
        TextView open = Ui.ghost(this, "打开无线调试设置");
        open.setOnClickListener(x -> openWirelessDebuggingSettings());
        card.addView(open);
    }

    /** External Shizuku status + authorize/open actions. */
    private void addShizukuActions(LinearLayout card) {
        ShizukuShellManager.Status st = shizukuManager().status();
        boolean ready = st == ShizukuShellManager.Status.GRANTED;
        card.addView(Ui.mono(this, shizukuManager().describe(), 11,
                ready ? Theme.GREEN : Theme.AMBER));
        if (ready && shizukuManager().cachedUid() == 0) {
            card.addView(Ui.spacer(this, 4));
            card.addView(Ui.text(this,
                    "Shizuku 以 Root 运行：ADB 档解锁 Root 级能力（含内部数据）。",
                    11, Theme.TEXT_DIM, Theme.body()));
        }
        card.addView(Ui.spacer(this, 10));
        LinearLayout row = Ui.row(this);
        TextView auth = Ui.ghost(this, ready ? "已授权" : "请求 Shizuku 授权");
        if (ready) auth.setAlpha(0.55f);
        auth.setOnClickListener(x -> {
            String err = shizukuManager().requestPermission();
            if (err != null) toast(err);
        });
        row.addView(auth, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(Ui.hspacer(this, 10));
        TextView open = Ui.ghost(this, "打开 Shizuku");
        if (st == ShizukuShellManager.Status.NOT_INSTALLED) open.setAlpha(0.55f);
        open.setOnClickListener(x -> {
            if (!shizukuManager().openShizuku()) {
                toast("未安装 Shizuku（可切回内置无线调试）");
            }
        });
        row.addView(open, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(row);
        if (!ready) {
            card.addView(Ui.spacer(this, 8));
            TextView back = Ui.ghost(this, "切回内置无线调试");
            back.setOnClickListener(x -> {
                setAdbSource(AdbSource.BUILTIN);
                refreshScreen();
            });
            card.addView(back);
        }
    }

    /** Segmented privilege selector card (send or receive), persisted. */
    private View privilegeCard(final boolean forSend, final Runnable refresh) {
        final PrivilegeMode current = forSend ? sendMode : recvMode;
        LinearLayout card = Ui.card(this);
        card.addView(Ui.text(this, forSend ? "发送权限" : "接收权限",
                15, Theme.TEXT, Theme.display()));
        card.addView(Ui.spacer(this, 10));
        String[] opts = {"普通", "ADB", "Root"};
        ChoiceRow picker = new ChoiceRow(this, opts, current.ordinal());
        picker.setOnPick(new ChoiceRow.OnPick() {
            @Override public void onPick(int index, String label) {
                PrivilegeMode mode = PrivilegeMode.values()[index];
                if (forSend) {
                    sendMode = mode;
                    prefs.edit().putString("send_privilege", mode.prefValue).apply();
                } else {
                    recvMode = mode;
                    prefs.edit().putString("recv_privilege", mode.prefValue).apply();
                }
                AppLog.i("priv", (forSend ? "发送" : "接收") + "权限切换为 "
                        + label);
                if (refresh != null) refresh.run();
            }
        });
        card.addView(picker);
        card.addView(Ui.spacer(this, 8));
        int uid = current == PrivilegeMode.ADB && adbSource == AdbSource.SHIZUKU
                ? shizukuManager().uid() : -1;
        card.addView(Ui.text(this,
                forSend ? current.sendDescription(adbSource, uid)
                        : current.receiveDescription(adbSource, uid),
                11, Theme.TEXT_MUTE, Theme.body()));
        if (current == PrivilegeMode.ADB) {
            card.addView(Ui.spacer(this, 8));
            addAdbActions(card);
        }
        return card;
    }


    // ------------------------------------------------------ transport modes

    /** Segmented LAN/Direct selector card (send or receive), persisted. */
    private View transportCard(final boolean forSend, final Runnable refresh) {
        final TransportMode current = forSend ? sendTransport : recvTransport;
        LinearLayout card = Ui.card(this);
        card.addView(Ui.text(this, forSend ? "发送方式" : "接收方式",
                15, Theme.TEXT, Theme.display()));
        card.addView(Ui.spacer(this, 10));
        ChoiceRow picker = new ChoiceRow(this,
                new String[]{"LAN 局域网", "Direct 热点直连"}, current.ordinal());
        picker.setOnPick(new ChoiceRow.OnPick() {
            @Override public void onPick(int index, String label) {
                TransportMode mode = TransportMode.values()[index];
                if (forSend) {
                    sendTransport = mode;
                    prefs.edit().putString("send_transport", mode.prefValue).apply();
                } else {
                    recvTransport = mode;
                    prefs.edit().putString("recv_transport", mode.prefValue).apply();
                }
                AppLog.i("direct", (forSend ? "发送" : "接收") + "方式切换为 "
                        + label);
                if (refresh != null) refresh.run();
            }
        });
        card.addView(picker);
        card.addView(Ui.spacer(this, 8));
        card.addView(Ui.text(this,
                forSend ? current.sendDescription() : current.receiveDescription(),
                11, Theme.TEXT_MUTE, Theme.body()));
        if (current.isDirect()) {
            card.addView(Ui.spacer(this, 12));
            if (forSend) addDirectSendConfig(card, refresh);
            else addDirectReceiveConfig(card);
        }
        return card;
    }

    private void addDirectSendConfig(LinearLayout card, final Runnable refresh) {
        if (Build.VERSION.SDK_INT < 26) {
            card.addView(Ui.text(this,
                    "Direct 发送需要 Android 8.0 以上（系统本地热点 API）。",
                    12, Theme.AMBER, Theme.body()));
            return;
        }
        if (residualSsid != null && directSession == null) {
            card.addView(Ui.text(this,
                    "检测到上次残留的热点 " + residualSsid + "（进程被杀时未关掉）。",
                    12, Theme.AMBER, Theme.body()));
            card.addView(Ui.spacer(this, 8));
            TextView closeResidual = Ui.ghost(this, "关闭残留热点");
            closeResidual.setOnClickListener(x -> {
                final PrivShell shell = shellFor(sendMode);
                new Thread(new Runnable() {
                    @Override public void run() {
                        DirectHotspot.stopAnyCmdHotspot(shell);
                        ui.post(new Runnable() {
                            @Override public void run() {
                                residualSsid = null;
                                toast("残留热点已关闭");
                                if (refresh != null) refresh.run();
                            }
                        });
                    }
                }, "direct-residual-stop").start();
            });
            card.addView(closeResidual);
            card.addView(Ui.spacer(this, 12));
        }
        addDirectCredentialInputs(card);
        card.addView(Ui.spacer(this, 12));
        if (sendMode == PrivilegeMode.NORMAL) {
            card.addView(Ui.text(this,
                    (Build.VERSION.SDK_INT >= 29
                            ? "普通档优先建 Wi-Fi Direct 组并请求 5GHz 频段"
                                    + "（实际频段开始后显示，系统可能仍给 2.4GHz）；"
                                    + "建组失败自动回退系统本地热点，"
                                    + "回退时名称/密码由系统生成、不用自定义的。"
                            : "普通档优先建 Wi-Fi Direct 组（系统命名、频段由系统选择，"
                                    + "自定义名称/密码不生效）；"
                                    + "建组失败自动回退系统本地热点。")
                            + "切到 ADB/Root 可指定频段与加密方式。",
                    12, Theme.TEXT_DIM, Theme.body()));
            return;
        }
        card.addView(Ui.label(this, "频段"));
        card.addView(Ui.spacer(this, 8));
        ChoiceRow bandRow = new ChoiceRow(this, DirectConfig.BAND_LABELS,
                DirectConfig.bandIndex(directBand));
        bandRow.setOnPick(new ChoiceRow.OnPick() {
            @Override public void onPick(int index, String label) {
                directBand = DirectConfig.bandFromIndex(index);
                prefs.edit().putString("direct_band", directBand).apply();
            }
        });
        card.addView(bandRow);
        card.addView(Ui.spacer(this, 12));
        card.addView(Ui.label(this, "带宽偏好"));
        card.addView(Ui.spacer(this, 8));
        ChoiceRow bwRow = new ChoiceRow(this, DirectConfig.BANDWIDTH_LABELS,
                DirectConfig.bandwidthIndex(directBandwidth));
        bwRow.setOnPick(new ChoiceRow.OnPick() {
            @Override public void onPick(int index, String label) {
                directBandwidth = DirectConfig.bandwidthFromIndex(index);
                prefs.edit().putInt("direct_bandwidth", directBandwidth).apply();
            }
        });
        card.addView(bwRow);
        card.addView(Ui.spacer(this, 12));
        card.addView(Ui.label(this, "加密"));
        card.addView(Ui.spacer(this, 8));
        ChoiceRow secRow = new ChoiceRow(this,
                new String[]{"WPA2", "WPA3（兼容）"}, directWpa3 ? 1 : 0);
        secRow.setOnPick(new ChoiceRow.OnPick() {
            @Override public void onPick(int index, String label) {
                directWpa3 = index == 1;
                prefs.edit().putBoolean("direct_wpa3", directWpa3).apply();
            }
        });
        card.addView(secRow);
        card.addView(Ui.spacer(this, 10));
        card.addView(Ui.text(this,
                "经 cmd wifi 开热点：频段与加密可指定（失败自动降级）；"
                        + "带宽无命令参数，由系统/驱动按频段决定，偏好仅记录。"
                        + "6GHz 强制 WPA3。名称/密码留空则每次随机生成；"
                        + "若特权热点失败回退系统本地热点，自定义名称/密码不生效。",
                11, Theme.TEXT_MUTE, Theme.body()));
        maybeCheckResidualHotspot(refresh);
    }


    /** First custom-credential validation error for the current tier, or null. */
    private String directCredentialError() {
        String err = DirectConfig.ssidError(directSsid);
        if (err != null) return err;
        err = DirectConfig.passphraseError(directPassword);
        if (err != null) return err;
        if (sendMode == PrivilegeMode.NORMAL && Build.VERSION.SDK_INT >= 29) {
            return DirectConfig.p2pSsidError(directSsid);
        }
        return null;
    }

    /**
     * Custom hotspot name/password inputs. Empty = random each time.
     * Values persist as typed; validation errors show inline and block
     * starting the share (see startShare).
     */
    private void addDirectCredentialInputs(LinearLayout card) {
        card.addView(Ui.label(this, "热点名称（留空随机）"));
        card.addView(Ui.spacer(this, 8));
        final EditText ssidBox = directInput("如 ShareBridge-XXXX", directSsid, false);
        card.addView(ssidBox);
        final TextView ssidError = Ui.text(this, "", 11, Theme.RED, Theme.body());
        card.addView(ssidError);
        card.addView(Ui.spacer(this, 10));
        card.addView(Ui.label(this, "热点密码（留空随机，8–63 位）"));
        card.addView(Ui.spacer(this, 8));
        LinearLayout passRow = Ui.row(this);
        final EditText passBox = directInput("8–63 位可打印 ASCII", directPassword, true);
        passBox.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        passBox.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        passRow.addView(passBox);
        passRow.addView(Ui.hspacer(this, 8));
        final TextView toggleShow = Ui.ghost(this, "显示");
        final boolean[] shown = {false};
        toggleShow.setOnClickListener(x -> {
            shown[0] = !shown[0];
            int sel = passBox.getSelectionStart();
            passBox.setInputType(InputType.TYPE_CLASS_TEXT | (shown[0]
                    ? InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    : InputType.TYPE_TEXT_VARIATION_PASSWORD));
            if (sel >= 0) passBox.setSelection(Math.min(sel, passBox.length()));
            toggleShow.setText(shown[0] ? "隐藏" : "显示");
        });
        passRow.addView(toggleShow);
        card.addView(passRow);
        final TextView passError = Ui.text(this, "", 11, Theme.RED, Theme.body());
        card.addView(passError);
        final TextView preview = Ui.text(this, "", 11, Theme.TEXT_MUTE, Theme.body());
        card.addView(Ui.spacer(this, 6));
        card.addView(preview);

        final Runnable validate = new Runnable() {
            @Override public void run() {
                String se = DirectConfig.ssidError(directSsid);
                if (se == null && sendMode == PrivilegeMode.NORMAL
                        && Build.VERSION.SDK_INT >= 29) {
                    se = DirectConfig.p2pSsidError(directSsid);
                }
                ssidError.setText(se == null ? "" : se);
                ssidError.setVisibility(se == null ? View.GONE : View.VISIBLE);
                String pe = DirectConfig.passphraseError(directPassword);
                passError.setText(pe == null ? "" : pe);
                passError.setVisibility(pe == null ? View.GONE : View.VISIBLE);
                String note;
                if (!DirectConfig.hasCustom(directSsid)
                        && !DirectConfig.hasCustom(directPassword)) {
                    note = "名称与密码留空：每次开始分享时随机生成。";
                } else if (sendMode == PrivilegeMode.NORMAL
                        && Build.VERSION.SDK_INT >= 29
                        && DirectConfig.hasCustom(directSsid)) {
                    note = "普通档实际组名：" + DirectConfig.p2pSsidFor(directSsid)
                            + "（自动加 DIRECT- 前缀）；回退系统本地热点时不用自定义值。";
                } else if (sendMode == PrivilegeMode.NORMAL) {
                    note = "Android 8-9 为系统命名组，自定义名称/密码不生效。";
                } else {
                    note = "Root/ADB 热点直接使用自定义名称/密码；"
                            + "回退系统本地热点时不用自定义值，等待页会明示。";
                }
                preview.setText(note);
            }
        };
        ssidBox.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence c, int a, int b, int d) { }
            @Override public void onTextChanged(CharSequence c, int a, int b, int d) { }
            @Override public void afterTextChanged(android.text.Editable e) {
                directSsid = e.toString();
                prefs.edit().putString("direct_custom_ssid", directSsid).apply();
                validate.run();
            }
        });
        passBox.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence c, int a, int b, int d) { }
            @Override public void onTextChanged(CharSequence c, int a, int b, int d) { }
            @Override public void afterTextChanged(android.text.Editable e) {
                directPassword = e.toString();
                prefs.edit().putString("direct_custom_pass", directPassword).apply();
                validate.run();
            }
        });
        card.addView(Ui.spacer(this, 8));
        LinearLayout btnRow = Ui.row(this);
        TextView randomBtn = Ui.ghost(this, "随机生成");
        randomBtn.setOnClickListener(x -> {
            java.security.SecureRandom rnd = new java.security.SecureRandom();
            ssidBox.setText(DirectConfig.randomSsid(rnd));
            passBox.setText(DirectConfig.randomPassphrase(rnd));
        });
        btnRow.addView(randomBtn);
        btnRow.addView(Ui.hspacer(this, 8));
        TextView clearBtn = Ui.ghost(this, "清除（恢复随机）");
        clearBtn.setOnClickListener(x -> {
            ssidBox.setText("");
            passBox.setText("");
        });
        btnRow.addView(clearBtn);
        card.addView(btnRow);
        validate.run();
    }

    /** One background residual-hotspot check per process (privileged send). */
    private void maybeCheckResidualHotspot(final Runnable refresh) {
        if (residualChecked || directSession != null) return;
        residualChecked = true;
        final PrivShell shell = shellFor(sendMode);
        if (shell == null) return;
        new Thread(new Runnable() {
            @Override public void run() {
                final String found = DirectHotspot.findResidualSsid(shell, directSsid);
                if (found != null) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            residualSsid = found;
                            if ("send".equals(screen) && refresh != null) refresh.run();
                        }
                    });
                }
            }
        }, "direct-residual-check").start();
    }

    private EditText directInput(String hint, String value, boolean password) {
        EditText box = new EditText(this);
        box.setHint(hint);
        box.setHintTextColor(Theme.TEXT_MUTE);
        box.setTextColor(Theme.TEXT);
        box.setTextSize(15);
        box.setTypeface(Theme.mono());
        box.setSingleLine(true);
        box.setInputType(InputType.TYPE_CLASS_TEXT
                | (password ? InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                        : InputType.TYPE_TEXT_VARIATION_URI));
        box.setBackground(Theme.roundStroke(this, Theme.BG_ELEV, 12, Theme.LINE, 1));
        int pad = Theme.dp(this, 14);
        box.setPadding(pad, pad, pad, pad);
        if (value != null && !value.isEmpty()) box.setText(value);
        return box;
    }

    private void addDirectReceiveConfig(LinearLayout card) {
        if (Build.VERSION.SDK_INT < 29) {
            card.addView(Ui.text(this,
                    "Android 10 以下无法由 App 加入热点：请手动连上发送端热点，"
                            + "再切回 LAN 模式接收（发现与配对码照常可用）。",
                    12, Theme.AMBER, Theme.body()));
            return;
        }
        card.addView(Ui.label(this, "发送端热点"));
        card.addView(Ui.spacer(this, 8));
        directSsidBox = directInput("热点名（如 DIRECT-SB-AB12）",
                prefs.getString("direct_ssid", ""), false);
        card.addView(directSsidBox);
        card.addView(Ui.spacer(this, 10));
        directPassBox = directInput("热点密码",
                prefs.getString("direct_pass", ""), true);
        card.addView(directPassBox);
        card.addView(Ui.spacer(this, 10));
        directRecvStatus = Ui.text(this,
                directBound && directJoinedSsid != null
                        ? "已连接热点 " + directJoinedSsid + "，正在搜索发送端…"
                        : "填发送端屏幕上显示的热点名与密码，连接后自动搜索发送端。"
                                + "连接期间本 App 的网络绑定到该热点（无互联网）。",
                12, directBound ? Theme.GREEN : Theme.TEXT_DIM, Theme.body());
        card.addView(directRecvStatus);
        card.addView(Ui.spacer(this, 12));
        TextView join = Ui.button(this,
                directBound ? "重新连接热点" : "连接热点并接收",
                Theme.ACCENT, 0xFFFFFFFF);
        join.setOnClickListener(x -> joinDirectReceiver());
        Ui.press(join);
        card.addView(join);
        card.addView(Ui.spacer(this, 8));
        TextView clearSaved = Ui.ghost(this, "清除已记住的热点名与密码");
        clearSaved.setOnClickListener(x -> {
            prefs.edit().remove("direct_ssid").remove("direct_pass").apply();
            if (directSsidBox != null) directSsidBox.setText("");
            if (directPassBox != null) directPassBox.setText("");
            toast("已清除");
        });
        card.addView(clearSaved);
    }

    // ------------------------------------------------- direct permissions

    private String[] directPermissionsNeeded() {
        java.util.List<String> need = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission("android.permission.NEARBY_WIFI_DEVICES")
                    != PackageManager.PERMISSION_GRANTED) {
                need.add("android.permission.NEARBY_WIFI_DEVICES");
            }
        } else if (Build.VERSION.SDK_INT >= 23) {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                    != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.ACCESS_FINE_LOCATION);
            }
        }
        return need.toArray(new String[0]);
    }

    private void ensureDirectPermissions(final Runnable action) {
        String[] need = directPermissionsNeeded();
        if (need.length == 0 || Build.VERSION.SDK_INT < 23) {
            action.run();
            return;
        }
        pendingDirectAction = action;
        requestPermissions(need, REQ_DIRECT_PERM);
    }

    @Override public void onRequestPermissionsResult(int requestCode,
            String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_MEDIA || requestCode == REQ_MEDIA_UPGRADE) {
            MediaLibrary.Category cat = pendingMediaCategory;
            pendingMediaCategory = null;
            if (cat != null) {
                if (mediaPermissionGranted(cat)) {
                    // Upgrade keeps the current selection/filter; a fresh
                    // open (or a degraded grant) starts the picker anew.
                    showMediaPicker(cat, requestCode == REQ_MEDIA_UPGRADE);
                } else {
                    AppLog.w("media", "媒体权限被拒绝: " + cat.label);
                    showMediaPermissionDenied(cat);
                }
            }
            return;
        }
        if (requestCode == REQ_CAMERA) {
            if (grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                showScan();
            } else {
                toast("未授予相机权限，可用手动配对输入 IP 与配对码连接");
                showReceive();
            }
            return;
        }
        if (requestCode != REQ_DIRECT_PERM) return;
        boolean ok = grantResults.length > 0;
        for (int r : grantResults) {
            if (r != PackageManager.PERMISSION_GRANTED) ok = false;
        }
        Runnable action = pendingDirectAction;
        pendingDirectAction = null;
        if (ok && action != null) action.run();
        else toast("未授予附近设备/定位权限，Direct 热点无法开启或加入");
    }

    // ---------------------------------------------------- direct lifecycle

    /** Stops the sender hotspot off-UI; idempotent. */
    private void stopDirectSenderAsync() {
        final DirectHotspot.Session session = directSession;
        directSession = null;
        if (session == null) return;
        Thread t = new Thread(new Runnable() {
            @Override public void run() { session.stop(); }
        }, "direct-stop");
        t.setDaemon(true);
        t.start();
    }

    /** Unbinds from the sender hotspot / P2P group; idempotent. */
    private void leaveDirectReceiver() {
        ConnectivityManager.NetworkCallback cb = directJoinCallback;
        directJoinCallback = null;
        DirectHotspot.P2pJoin p2p = directP2pJoin;
        directP2pJoin = null;
        boolean wasBound = directBound;
        if (wasBound || directP2pJoin != null) {
            AppLog.i("direct", "离开 Direct 热点/组");
        }
        directBound = false;
        directGateway = null;
        directJoinedSsid = null;
        directAutoSession = null;
        stopDirectProbes();
        if (p2p != null) DirectHotspot.leaveP2p(this, p2p);
        if (cb != null || wasBound) DirectHotspot.leave(this, cb);
        if (wasBound) restartDiscovery();
    }

    /**
     * Sends unicast discovery probes to the gateway/group-owner IP
     * from the discovery socket (so replies land there), in case
     * broadcast beacons do not cross the P2P/hotspot subnet.
     */
    private void startDirectProbes() {
        stopDirectProbes();
        directProbeRunnable = new Runnable() {
            @Override public void run() {
                if (!directBound || pull != null || directGateway == null) return;
                DatagramSocket ds = beaconSocket;
                if (ds != null && !ds.isClosed()) {
                    try {
                        byte[] probe = DirectConfig.probeBytes();
                        ds.send(new DatagramPacket(probe, probe.length,
                                InetAddress.getByName(directGateway),
                                TransferEngine.PORT));
                    } catch (Exception ignored) { }
                }
                ui.postDelayed(this, 1000);
            }
        };
        ui.post(directProbeRunnable);
    }

    private void stopDirectProbes() {
        if (directProbeRunnable != null) {
            ui.removeCallbacks(directProbeRunnable);
            directProbeRunnable = null;
        }
    }

    private void setDirectRecvStatus(String text, int color) {
        if (directRecvStatus != null) {
            directRecvStatus.setText(text);
            directRecvStatus.setTextColor(color);
        }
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
        AudioPreview.stop();
        closePreview(false);
        stopScanCamera();
        if (rootBrowserBar != null) {
            root.removeView(rootBrowserBar);
            rootBrowserBar = null;
            rootBrowserBarText = null;
        }
        rootBrowserList = null;
        rootBrowserPathText = null;
        directRecvStatus = null;
        directSsidBox = null;
        directPassBox = null;
        scenePassBoxes.clear();
        sceneSsidBox = null;
        appListView = null;
        appBarText = null;
        mediaListView = null;
        mediaBarText = null;
        // The picked-files window lives inside the page being torn down here;
        // drop the references too so renderPickedRows cannot touch detached
        // views of a previous screen.
        pickedScroll = null;
        pickedRows = null;
        pickedHeadText = null;
        // The remote browser is rebuilt per page too; a stale non-null
        // remoteListView would receive rows of a detached screen.
        remoteListView = null;
        remoteStatusText = null;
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

        LinearLayout sheet = Ui.darkCard(this);
        dial = new DialView(this);
        dial.setLayoutParams(Ui.lpMatch(Theme.dp(this, 240)));
        dial.setState(0f, "0%", "回环自检");
        sheet.addView(dial);

        LinearLayout meta = Ui.row(this);
        meta.setGravity(Gravity.CENTER);
        speedText = Ui.mono(this, "—", 14, Theme.NEON);
        meta.addView(speedText);
        meta.addView(Ui.hspacer(this, 14));
        meta.addView(Ui.text(this, "·", 14, Theme.DARK_DIM, Theme.body()));
        meta.addView(Ui.hspacer(this, 14));
        etaText = Ui.mono(this, "—", 14, Theme.DARK_DIM);
        meta.addView(etaText);
        sheet.addView(meta);

        sheet.addView(Ui.spacer(this, 18));
        segBar = new SegmentBar(this);
        segBar.setOnDark(true);
        segBar.setLayoutParams(Ui.lpMatch(Theme.dp(this, 8)));
        sheet.addView(segBar);

        sheet.addView(Ui.spacer(this, 14));
        phaseText = Ui.text(this, "准备测试文件…", 12, Theme.DARK_DIM, Theme.mono());
        phaseText.setGravity(Gravity.CENTER);
        sheet.addView(phaseText);
        v.addView(sheet);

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
        filePctText = Ui.mono(this, "0%", 13, Theme.ACCENT_DEEP);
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
        screen = "home";
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header(null, null));
        v.addView(Ui.spacer(this, 46));

        v.addView(Ui.eyebrow(this, "SHAREBRIDGE — LOCAL TRANSFER"));
        v.addView(Ui.spacer(this, 14));
        TextView kicker = Ui.label(this, "局域网直传 · 多连接并行");
        v.addView(kicker);
        v.addView(Ui.spacer(this, 12));

        TextView h1 = Ui.text(this, "传文件，", 38, Theme.TEXT, Theme.display());
        h1.setLetterSpacing(-0.025f);
        v.addView(h1);
        TextView h2 = Ui.text(this, "比蓝牙快得多.", 38, Theme.ACCENT_DEEP, Theme.display());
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
        tiles.addView(tile("01 / SEND", "发送", "选择文件并开出热点或局域网会话",
                Theme.ACCENT_DEEP, Theme.PASTEL_PEACH, () -> showSend()));
        tiles.addView(Ui.hspacer(this, 12));
        tiles.addView(tile("02 / RECEIVE", "接收", "自动发现附近的分享，或输入配对码",
                Theme.GREEN, Theme.PASTEL_SAGE, () -> showReceive()));
        v.addView(tiles);

        v.addView(Ui.spacer(this, 14));
        LinearLayout sceneEntry = Ui.card(this);
        LinearLayout sceneHead = Ui.row(this);
        sceneHead.addView(Ui.mono(this, "03 / SCENE TEST", 10, Theme.TEXT_DIM));
        sceneHead.addView(new View(this),
                new LinearLayout.LayoutParams(0, 1, 1f));
        sceneHead.addView(Ui.chip(this, "实验/对标", Theme.ACCENT));
        sceneEntry.addView(sceneHead);
        sceneEntry.addView(Ui.spacer(this, 8));
        sceneEntry.addView(Ui.text(this, "Scene 测试", 18, Theme.TEXT,
                Theme.display()));
        sceneEntry.addView(Ui.spacer(this, 4));
        sceneEntry.addView(Ui.text(this,
                sceneActive
                        ? "Scene 测试进行中 · " + sceneStageLabel + "，点此查看"
                        : "完全对标 Scene FastShare：Direct · 5GHz · WPA2 · 8 workers，发送与接收都能测",
                12, Theme.TEXT_DIM, Theme.body()));
        sceneEntry.setClickable(true);
        Ui.press(sceneEntry);
        sceneEntry.setOnClickListener(x -> showSceneTest());
        v.addView(sceneEntry);

        v.addView(Ui.spacer(this, 26));

        LinearLayout spec = Ui.card(this);
        spec.addView(Ui.label(this, "工作方式"));
        spec.addView(Ui.spacer(this, 10));
        spec.addView(specRow("传输", "TCP · sendfile 零拷贝"));
        spec.addView(specRow("并行", connLabel()));
        spec.addView(specRow("校验", "SHA-256 完成后比对"));
        spec.addView(specRow("压缩", "不压缩，保留原始字节"));
        v.addView(spec);

        // A kept session stays reachable from home; otherwise leaving the
        // result screen stranded it with no way back (and no way to end it).
        if (remoteSessionAlive()) {
            v.addView(Ui.spacer(this, 18));
            LinearLayout kept = Ui.card(this);
            RemoteFiles.Peer peer = currentPeerRemote();
            kept.addView(Ui.label(this, "远程文件连接中"));
            kept.addView(Ui.spacer(this, 8));
            kept.addView(Ui.text(this,
                    "与 " + (peer == null ? "对端设备" : peer.deviceName)
                            + " 的连接保持中，可继续互相浏览、下载、上传。",
                    12, Theme.TEXT_DIM, Theme.body()));
            kept.addView(Ui.spacer(this, 12));
            TextView openKept = Ui.button(this, "打开远程文件",
                    Theme.ACCENT, 0xFFFFFFFF);
            openKept.setOnClickListener(x -> openRemoteBrowser());
            Ui.press(openKept);
            kept.addView(openKept);
            kept.addView(Ui.spacer(this, 10));
            TextView endKept = Ui.ghost(this, "结束会话（断开连接）");
            endKept.setOnClickListener(x -> {
                endRemoteSession();
                showHome();
            });
            kept.addView(endKept);
            v.addView(kept);
        }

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

    /** A pill switch that matches the app instead of a stock Switch. */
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
                GradientDrawable d = Theme.round(MainActivity.this, on[0] ? Theme.INK : Theme.SURFACE_HI, 100);
                d.setStroke(Theme.dp(MainActivity.this, 1), on[0] ? Theme.INK : Theme.LINE);
                track.setBackground(d);
                track.setText(on[0] ? "●" : "○");
                track.setTextColor(on[0] ? Theme.ON_INK : Theme.TEXT_MUTE);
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
        screen = "settings";
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header("设置", this::showHome));
        v.addView(Ui.spacer(this, 26));
        v.addView(Ui.eyebrow(this, "SETTINGS"));
        v.addView(Ui.spacer(this, 10));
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
            grant.setOnClickListener(x -> openAllFilesAccessSettings());
            v.addView(grant);
        }

        v.addView(Ui.spacer(this, 26));
        v.addView(Ui.text(this, "Direct 热点", 26, Theme.TEXT, Theme.display()));
        v.addView(Ui.spacer(this, 6));
        v.addView(Ui.text(this, "自定义远程连接（Direct）热点的名称和密码，所有发送入口（普通发送、仅建立连接、AI 开始分享）都会使用；留空则每次随机生成。",
                12, Theme.TEXT_DIM, Theme.body()));
        v.addView(Ui.spacer(this, 16));
        LinearLayout directCard = Ui.card(this);
        addDirectCredentialInputs(directCard);
        v.addView(directCard);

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
        v.addView(Ui.spacer(this, 12));
        final java.util.concurrent.atomic.AtomicBoolean remoteOn =
                new java.util.concurrent.atomic.AtomicBoolean(allowRemote);
        v.addView(toggleRow("允许远程访问",
                "连接成功并批准对方后，双方可互相浏览/下载/上传对应权限档位可访问的目录，"
                        + "不再逐项确认。关掉则连接后也不开放，对方会看到被拒。",
                allowRemote, remoteOn, new Runnable() {
                    @Override public void run() {
                        allowRemote = remoteOn.get();
                        prefs.edit().putBoolean("allow_remote", allowRemote).apply();
                        AppLog.i("remote", "允许远程访问 " + (allowRemote ? "开" : "关"));
                    }
                }));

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
        amount.setBackground(Theme.roundStroke(this, Theme.SURFACE, 12, Theme.LINE, 1));
        int pad = Theme.dp(this, 12);
        amount.setPadding(pad, pad, pad, pad);
        customRow.addView(amount, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        customRow.addView(Ui.hspacer(this, 8));

        final TextView unitLabel = Ui.text(this, "MB", 13, Theme.TEXT_DIM, Theme.mono());
        unitLabel.setGravity(Gravity.CENTER);
        unitLabel.setPadding(pad, pad, pad, pad);
        unitLabel.setBackground(Theme.roundStroke(this, Theme.BG_ELEV, 12, Theme.LINE, 1));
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
        v.addView(Ui.text(this, "权限模式", 26, Theme.TEXT, Theme.display()));
        v.addView(Ui.spacer(this, 6));
        v.addView(Ui.text(this, "发送与接收分别选择：普通 / ADB / Root。ADB 来源二选一：内置无线调试（Android 11+，配对一次后一键连接）或外置 Shizuku（Shizuku 以 Root 运行时 ADB 档解锁 Root 级能力）。特权只由本机显式开启，对端永远不能指定路径或命令；特权文件直读发送，不占发送端暂存空间。",
                12, Theme.TEXT_DIM, Theme.body()));
        v.addView(Ui.spacer(this, 16));
        LinearLayout adbSourceCard = Ui.card(this);
        adbSourceCard.addView(Ui.text(this, "ADB 来源", 15, Theme.TEXT, Theme.display()));
        adbSourceCard.addView(Ui.spacer(this, 10));
        addAdbActions(adbSourceCard);
        v.addView(adbSourceCard);
        v.addView(Ui.spacer(this, 12));
        v.addView(privilegeCard(true, this::showSettings));
        v.addView(Ui.spacer(this, 12));
        v.addView(privilegeCard(false, this::showSettings));

        v.addView(Ui.spacer(this, 26));
        v.addView(Ui.text(this, "Root 模式", 26, Theme.TEXT, Theme.display()));
        v.addView(Ui.spacer(this, 6));
        v.addView(Ui.text(this, "Root 接收目录仅在接收权限为 Root 时生效：接收先落暂存，成功后安装到预设目录。",
                12, Theme.TEXT_DIM, Theme.body()));
        v.addView(Ui.spacer(this, 16));
        v.addView(rootCard());

        v.addView(Ui.spacer(this, 26));
        v.addView(Ui.text(this, "AI 助手", 26, Theme.TEXT, Theme.display()));
        v.addView(Ui.spacer(this, 6));
        v.addView(Ui.text(this, "悬浮球展开对话窗口，可帮你找要发送的文件、分析日志、排查连接。"
                + "接口自配（OpenAI 及兼容接口），Key 加密保存在本机；"
                + "本机信息发送前会先让你确认。",
                12, Theme.TEXT_DIM, Theme.body()));
        v.addView(Ui.spacer(this, 16));
        v.addView(aiSettingsCard());

        v.addView(Ui.spacer(this, 26));
        v.addView(Ui.text(this, "日志", 26, Theme.TEXT, Theme.display()));
        v.addView(Ui.spacer(this, 6));
        v.addView(Ui.text(this, "记录传输、配对、权限与热点的关键事件（不含配对码、令牌与热点密码），出问题时导出发给开发者排查。",
                12, Theme.TEXT_DIM, Theme.body()));
        v.addView(Ui.spacer(this, 16));
        v.addView(logCard());

        v.addView(Ui.spacer(this, 26));
        LinearLayout about = Ui.card(this);
        about.addView(Ui.label(this, "关于"));
        about.addView(Ui.spacer(this, 8));
        about.addView(Ui.text(this, "ShareBridge 0.2.0 · 独立局域网传输", 12, Theme.TEXT_DIM, Theme.body()));
        about.addView(Ui.spacer(this, 4));
        about.addView(Ui.text(this, "TCP + sendfile 零拷贝 · 并行分片 · SHA-256", 11, Theme.TEXT_MUTE, Theme.mono()));
        v.addView(about);

        swap(v);
    }

    // ------------------------------------------------------------------ AI

    private AiAssistant.Host aiHost() {
        return new AiAssistant.Host() {
            @Override public AiClient.Config aiConfig() {
                return AiKeyStore.load(MainActivity.this);
            }
            @Override public boolean aiBallEnabled() {
                return prefs.getBoolean("ai_ball_on", true);
            }
            @Override public void openAiSettings() { showSettings(); }
            @Override public void buildFileIndex(AiAssistant.IndexCallback cb) {
                buildAiFileIndex(cb);
            }
            @Override public boolean addCandidate(int id) {
                Source src = aiIndexSources.get(id);
                if (src == null) return false;
                for (Source p : picked) {
                    if (p.relPath().equals(src.relPath()) && p.size() == src.size()) {
                        return false;
                    }
                }
                picked.add(src);
                AppLog.i("ai", "AI 候选加入待发送 " + src.name());
                if ("send".equals(screen)) refreshFilesInline();
                return true;
            }
            @Override public String contextSummary() { return aiContextSummary(); }
            @Override public String recentLog() { return AppLog.readRecent(16000); }
            @Override public List<AiAssistant.PickedInfo> pickedInfos() {
                List<AiAssistant.PickedInfo> out = new ArrayList<>();
                for (Source src : picked) {
                    AiAssistant.PickedInfo info = new AiAssistant.PickedInfo();
                    info.name = src.name();
                    info.rel = src.relPath();
                    info.size = src.size();
                    out.add(info);
                }
                return out;
            }
            @Override public boolean removePicked(int index) {
                if (index < 0 || index >= picked.size()) return false;
                picked.remove(index);
                if ("send".equals(screen)) refreshFilesInline();
                return true;
            }
            @Override public void applySuggestion(String transport, String privilege) {
                if ("direct".equals(transport)) {
                    sendTransport = TransportMode.DIRECT;
                    prefs.edit().putString("send_transport", "direct").apply();
                    toast("发送方式已切到 Direct");
                } else if ("lan".equals(transport)) {
                    sendTransport = TransportMode.LAN;
                    prefs.edit().putString("send_transport", "lan").apply();
                    toast("发送方式已切到局域网");
                }
                if ("send".equals(screen)) showSend();
            }
            @Override public boolean confirmBeforeSend() {
                return prefs.getBoolean("ai_confirm_send", true);
            }
            @Override public void setConfirmBeforeSend(boolean v) {
                prefs.edit().putBoolean("ai_confirm_send", v).apply();
            }
            @Override public int privilegeLevel() { return levelFor(sendMode); }
            @Override public String executeTool(String name, String argsJson) {
                return aiExecuteTool(name, argsJson);
            }
        };
    }

    /**
     * AI tool execution, strictly bounded by the current send privilege
     * level. Read-only tools run directly; action tools reach here only
     * after the user confirmed in the AI window. Background thread.
     */
    private String aiExecuteTool(String name, String argsJson) {
        int level = levelFor(sendMode);
        String path = AiTools.argString(argsJson, "path");
        String gate = AiTools.gateError(name, level, path);
        if (gate != null) return "权限不足：" + gate;
        try {
            switch (name) {
                case "list_dir": return aiToolListDir(path, level);
                case "file_info": return aiToolFileInfo(path, level);
                case "pending_list": {
                    StringBuilder sb = new StringBuilder();
                    sb.append("待发送 ").append(picked.size()).append(" 项：\n");
                    for (int i = 0; i < picked.size(); i++) {
                        Source src = picked.get(i);
                        sb.append(i).append(". ").append(src.relPath())
                                .append(" (").append(Fmt.bytes(src.size())).append(")\n");
                    }
                    return sb.toString();
                }
                case "transfer_status": return aiContextSummary();
                case "recent_log": {
                    int lines = AiTools.argInt(argsJson, "lines", 100);
                    lines = Math.max(1, Math.min(500, lines));
                    String log = AppLog.readRecent(60000);
                    String[] all = log.split("\n");
                    int from = Math.max(0, all.length - lines);
                    StringBuilder sb = new StringBuilder();
                    for (int i = from; i < all.length; i++) sb.append(all[i]).append("\n");
                    return AiClient.sanitizeForAi(sb.toString(), 12000);
                }
                case "installed_apps": {
                    String q = AiTools.argString(argsJson, "query");
                    StringBuilder sb = new StringBuilder();
                    int count = 0;
                    for (android.content.pm.ApplicationInfo ai
                            : getPackageManager().getInstalledApplications(0)) {
                        String label = String.valueOf(
                                getPackageManager().getApplicationLabel(ai));
                        if (q != null && !q.isEmpty()
                                && !label.toLowerCase().contains(q.toLowerCase())
                                && !ai.packageName.toLowerCase().contains(q.toLowerCase())) {
                            continue;
                        }
                        sb.append(label).append(" (").append(ai.packageName).append(")\n");
                        if (++count >= 100) { sb.append("…（已截断）\n"); break; }
                    }
                    return count == 0 ? "没有匹配的应用" : sb.toString();
                }
                case "add_to_pending": return aiToolAddPending(path, level);
                case "remove_pending": {
                    final int idx = AiTools.argInt(argsJson, "index", -1);
                    // picked is a plain ArrayList shared with the UI thread
                    // (renderPickedRows walks it); mutate it there, not here.
                    final String[] removed = new String[1];
                    runOnUiThreadAndWait(() -> {
                        if (idx < 0 || idx >= picked.size()) return;
                        removed[0] = picked.remove(idx).relPath();
                        if ("send".equals(screen)) refreshFilesInline();
                    });
                    if (removed[0] == null) return "序号无效";
                    return "已移除 " + removed[0];
                }
                case "switch_mode": {
                    String priv = AiTools.argString(argsJson, "privilege");
                    String trans = AiTools.argString(argsJson, "transport");
                    if (priv == null && trans == null) return "未指定要切换的档位或方式";
                    final String fPriv = priv, fTrans = trans;
                    ui.post(() -> {
                        if (fPriv != null) {
                            sendMode = PrivilegeMode.fromPref(fPriv);
                            prefs.edit().putString("send_privilege", fPriv).apply();
                        }
                        if (fTrans != null) {
                            sendTransport = "direct".equals(fTrans)
                                    ? TransportMode.DIRECT : TransportMode.LAN;
                            prefs.edit().putString("send_transport", fTrans).apply();
                        }
                        toast("AI 已按确认切换模式");
                        refreshScreen();
                    });
                    return "已切换：权限=" + sendMode.label
                            + " 方式=" + (trans == null ? sendTransport.label : trans);
                }
                case "start_share": {
                    if (picked.isEmpty() && pickedDirs.isEmpty()) {
                        return "待发送列表为空，无法开始分享";
                    }
                    if (share != null) return "已经在分享中";
                    ui.post(() -> startShare());
                    return "已开始分享（等待对端连接与批准）";
                }
                case "cancel_share": {
                    if (share == null) return "当前没有进行中的分享";
                    share.cancel();
                    closeSendShell();
                    return "已取消分享";
                }
                case "run_shell": {
                    if (level == 0) return "普通档不提供 shell，请切换 ADB/Root（需确认）";
                    String cmd = AiTools.argString(argsJson, "command");
                    if (cmd == null || cmd.trim().isEmpty()) return "命令为空";
                    String err = privShellError(sendMode);
                    if (err != null) return "权限不可用：" + err;
                    PrivShell.Result r = shellFor(sendMode).exec(cmd, 30, 8000);
                    return "exit=" + r.exit + (r.timedOut ? "（超时）" : "")
                            + "\n" + AiClient.sanitizeForAi(r.stdout, 8000);
                }
                default:
                    return "未知工具 " + name;
            }
        } catch (Throwable e) {
            return "执行失败：" + e.getMessage();
        }
    }

    private String aiToolListDir(String path, int level) throws Exception {
        if (path == null || path.isEmpty()) path = "/storage/emulated/0";
        StringBuilder sb = new StringBuilder();
        sb.append(path).append(" 内容：\n");
        if (level == 0) {
            File dir = new File(path);
            if (!dir.isDirectory()) return "不是目录或不可读：" + path;
            File[] kids = dir.listFiles();
            if (kids == null) return "无法读取目录（普通档权限不足）：" + path;
            java.util.Arrays.sort(kids, (a, b) -> a.getName().compareTo(b.getName()));
            int n = 0;
            for (File f : kids) {
                sb.append(f.isDirectory() ? "[目录] " : "[文件] ")
                        .append(f.getName());
                if (f.isFile()) sb.append(" (").append(Fmt.bytes(f.length())).append(")");
                sb.append("\n");
                if (++n >= 200) { sb.append("…（已截断）\n"); break; }
            }
            return sb.toString();
        }
        String err = privShellError(sendMode);
        if (err != null) return "权限不可用：" + err;
        RootBrowser.Result res = RootBrowser.list(path, shellFor(sendMode));
        int n = 0;
        for (RootBrowser.Entry e : res.entries) {
            sb.append(e.isDir ? "[目录] " : "[文件] ").append(e.name);
            if (!e.isDir) sb.append(" (").append(Fmt.bytes(e.size)).append(")");
            sb.append("\n");
            if (++n >= 200) { sb.append("…（已截断）\n"); break; }
        }
        if (res.truncated) sb.append("…（目录过大已截断）\n");
        return sb.toString();
    }

    private String aiToolFileInfo(String path, int level) throws Exception {
        if (path == null || path.isEmpty()) return "未指定路径";
        if (level == 0) {
            File f = new File(path);
            if (!f.exists()) return "不存在或不可读：" + path;
            return path + "\n类型=" + (f.isDirectory() ? "目录" : "文件")
                    + "\n大小=" + Fmt.bytes(f.length())
                    + "\n修改=" + new java.util.Date(f.lastModified());
        }
        String err = privShellError(sendMode);
        if (err != null) return "权限不可用：" + err;
        PrivShell.Result r = shellFor(sendMode).exec(
                "stat -c '%F|%s|%y' " + PrivShell.quote(path)
                        + " 2>/dev/null || ls -ld " + PrivShell.quote(path), 15, 2000);
        return r.exit == 0 ? path + "\n" + r.stdout.trim()
                : "无法获取信息（可能不存在）：" + path;
    }

    private String aiToolAddPending(String path, int level) throws Exception {
        if (path == null || path.isEmpty()) return "未指定路径";
        Source src;
        if (level == 0) {
            File f = new File(path);
            if (!f.isFile() || !f.canRead()) {
                return "普通档无法读取该文件：" + path;
            }
            src = new Source.FromFile(f, path);
        } else {
            String err = privShellError(sendMode);
            if (err != null) return "权限不可用：" + err;
            PrivShell shell = shellFor(sendMode);
            PrivShell.Result r = shell.exec(
                    "stat -c '%s|%Y' " + PrivShell.quote(path), 15, 500);
            if (r.exit != 0) return "文件不存在或不可读：" + path;
            String[] parts = r.stdout.trim().split("\\|");
            long size = Long.parseLong(parts[0].trim());
            long mtime = parts.length > 1 ? Long.parseLong(parts[1].trim()) * 1000L : 0;
            String rel = path.substring(path.lastIndexOf('/') + 1);
            File direct = new File(path);
            src = direct.canRead()
                    ? new Source.FromFile(direct, path)
                    : new Source.Privileged(shell, path, size, mtime, rel);
        }
        final Source candidate = src;
        final String[] outcome = new String[1];
        // Same reason as remove_pending: picked belongs to the UI thread.
        runOnUiThreadAndWait(() -> {
            for (Source p : picked) {
                if (p.relPath().equals(candidate.relPath())
                        && p.size() == candidate.size()) {
                    outcome[0] = "已在待发送列表中：" + candidate.relPath();
                    return;
                }
            }
            picked.add(candidate);
            if ("send".equals(screen)) refreshFilesInline();
            outcome[0] = "已加入待发送：" + candidate.relPath()
                    + " (" + Fmt.bytes(candidate.size()) + ")";
        });
        return outcome[0] == null ? "加入待发送失败" : outcome[0];
    }

    /**
     * Runs body on the UI thread and waits for it, used by AI tools that must
     * touch view-owned state (the picked list) from the tool thread.
     */
    private void runOnUiThreadAndWait(final Runnable body) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            body.run();
            return;
        }
        final java.util.concurrent.CountDownLatch done =
                new java.util.concurrent.CountDownLatch(1);
        ui.post(() -> {
            try {
                body.run();
            } finally {
                done.countDown();
            }
        });
        try {
            done.await(10, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private String aiContextSummary() {
        long total = 0;
        for (Source src : picked) total += src.size();
        String ip = Fmt.localIpv4();
        return "发送权限=" + sendMode.label + "，接收权限=" + recvMode.label
                + "，ADB来源=" + adbSource.label
                + "\n发送方式=" + sendTransport.label + "，接收方式=" + recvTransport.label
                + "\n本机IP=" + (ip == null ? "无（离线）" : ip)
                + "，当前页面=" + screen
                + "\n分享中=" + (share != null) + "，接收中=" + (pull != null)
                + "\n待发送=" + picked.size() + " 个文件，共 " + Fmt.bytes(total)
                + "\n设备=" + deviceName + "，Android " + Build.VERSION.RELEASE;
    }

    /**
     * Metadata-only local index for AI file finding: recent media from
     * MediaStore (only kinds already authorized) plus a shallow scan of
     * common folders. Capped; content is never read.
     */
    private void buildAiFileIndex(final AiAssistant.IndexCallback cb) {
        new Thread(new Runnable() {
            @Override public void run() {
                final List<AiAssistant.Candidate> out = new ArrayList<>();
                final Map<Integer, Source> sources = new LinkedHashMap<>();
                StringBuilder note = new StringBuilder();
                int id = 0;
                try {
                    MediaLibrary.VisualAccess access = visualAccess();
                    if (access.canRead(MediaLibrary.Kind.PHOTO)) {
                        id = aiIndexMedia(out, sources, id,
                                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "照片", 300);
                    } else {
                        note.append("未授权照片；");
                    }
                    if (access.canRead(MediaLibrary.Kind.VIDEO)) {
                        id = aiIndexMedia(out, sources, id,
                                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "视频", 300);
                    } else {
                        note.append("未授权视频；");
                    }
                    boolean audioOk = Build.VERSION.SDK_INT < 33
                            ? permGranted("android.permission.READ_EXTERNAL_STORAGE")
                            : permGranted("android.permission.READ_MEDIA_AUDIO");
                    if (audioOk) {
                        id = aiIndexMedia(out, sources, id,
                                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, "录音", 200);
                    } else {
                        note.append("未授权录音；");
                    }
                } catch (Exception e) {
                    note.append("媒体索引失败；");
                }
                try {
                    id = aiIndexFolders(out, sources, id);
                } catch (Exception ignored) { }
                final String fNote = note.toString();
                ui.post(new Runnable() {
                    @Override public void run() {
                        aiIndexSources.clear();
                        aiIndexSources.putAll(sources);
                        cb.onIndex(out, fNote);
                    }
                });
            }
        }, "ai-index").start();
    }

    private int aiIndexMedia(List<AiAssistant.Candidate> out,
                             Map<Integer, Source> sources, int id,
                             Uri collection, String type, int limit) {
        String[] cols = {
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.DATA,
        };
        Cursor c = null;
        try {
            c = getContentResolver().query(collection, cols, null, null,
                    MediaStore.MediaColumns.DATE_MODIFIED + " DESC");
            if (c == null) return id;
            int idI = c.getColumnIndex(cols[0]);
            int nameI = c.getColumnIndex(cols[1]);
            int sizeI = c.getColumnIndex(cols[2]);
            int dateI = c.getColumnIndex(cols[3]);
            int dataI = c.getColumnIndex(cols[4]);
            int n = 0;
            while (c.moveToNext() && n < limit) {
                String name = nameI >= 0 ? c.getString(nameI) : null;
                if (name == null || name.isEmpty()) continue;
                AiAssistant.Candidate cand = new AiAssistant.Candidate();
                cand.id = id;
                cand.name = name;
                cand.type = type;
                cand.size = sizeI >= 0 ? c.getLong(sizeI) : 0;
                cand.dateMs = dateI >= 0 ? c.getLong(dateI) * 1000L : 0;
                String data = dataI >= 0 ? c.getString(dataI) : null;
                cand.dir = parentName(data);
                Uri uri = ContentUris.withAppendedId(collection, c.getLong(idI));
                Source src;
                File f = data == null ? null : new File(data);
                if (f != null && f.isFile() && f.canRead()) {
                    src = new Source.FromFile(f, cand.dir + "/" + name, name);
                } else {
                    src = new Source.FromUri(getContentResolver(), uri, name,
                            cand.size, name, cand.dateMs);
                }
                sources.put(id, src);
                out.add(cand);
                id++;
                n++;
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return id;
    }

    private int aiIndexFolders(List<AiAssistant.Candidate> out,
                               Map<Integer, Source> sources, int id) {
        File ext = android.os.Environment.getExternalStorageDirectory();
        if (ext == null) return id;
        String[] dirs = {"Download", "Documents", "DCIM", "Pictures", "Movies",
                "Music", "Recordings", "MIUI/sound_recorder",
                "Android/media/com.tencent.mm", "Tencent/MicroMsg/Download"};
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (AiAssistant.Candidate c : out) seen.add(c.name + "|" + c.size);
        for (String d : dirs) {
            id = aiScanDir(new File(ext, d), 2, out, sources, id, seen);
            if (out.size() >= 1200) break;
        }
        return id;
    }

    private int aiScanDir(File dir, int depth, List<AiAssistant.Candidate> out,
                          Map<Integer, Source> sources, int id,
                          java.util.Set<String> seen) {
        if (depth < 0 || out.size() >= 1200) return id;
        File[] files;
        try {
            files = dir.listFiles();
        } catch (Exception e) {
            return id;
        }
        if (files == null) return id;
        for (File f : files) {
            if (out.size() >= 1200) break;
            if (f.isDirectory()) {
                id = aiScanDir(f, depth - 1, out, sources, id, seen);
                continue;
            }
            if (!f.isFile() || f.length() == 0) continue;
            String key = f.getName() + "|" + f.length();
            if (!seen.add(key)) continue;
            AiAssistant.Candidate cand = new AiAssistant.Candidate();
            cand.id = id;
            cand.name = f.getName();
            cand.type = aiTypeOf(f.getName());
            cand.size = f.length();
            cand.dateMs = f.lastModified();
            cand.dir = dir.getName();
            sources.put(id, new Source.FromFile(f,
                    cand.dir + "/" + cand.name, cand.name));
            out.add(cand);
            id++;
        }
        return id;
    }

    private static String parentName(String path) {
        if (path == null) return "";
        File parent = new File(path).getParentFile();
        return parent == null ? "" : parent.getName();
    }

    private static String aiTypeOf(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png")
                || n.endsWith(".webp") || n.endsWith(".gif") || n.endsWith(".heic")) return "照片";
        if (n.endsWith(".mp4") || n.endsWith(".mov") || n.endsWith(".mkv")
                || n.endsWith(".webm") || n.endsWith(".avi")) return "视频";
        if (n.endsWith(".mp3") || n.endsWith(".m4a") || n.endsWith(".wav")
                || n.endsWith(".aac") || n.endsWith(".amr") || n.endsWith(".ogg")) return "录音";
        if (n.endsWith(".pdf") || n.endsWith(".doc") || n.endsWith(".docx")
                || n.endsWith(".xls") || n.endsWith(".xlsx") || n.endsWith(".ppt")
                || n.endsWith(".pptx") || n.endsWith(".txt") || n.endsWith(".md")) return "文档";
        return "其他";
    }

    private EditText aiField(String hint, String value, boolean password) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setHintTextColor(Theme.TEXT_MUTE);
        e.setText(value);
        e.setTextColor(Theme.TEXT);
        e.setTextSize(13.5f);
        e.setSingleLine(true);
        e.setInputType(InputType.TYPE_CLASS_TEXT
                | (password ? InputType.TYPE_TEXT_VARIATION_PASSWORD
                        : InputType.TYPE_TEXT_VARIATION_URI));
        e.setBackground(Theme.roundStroke(this, Theme.BG, 12, Theme.LINE, 1));
        int p = Theme.dp(this, 12);
        e.setPadding(p, Theme.dp(this, 10), p, Theme.dp(this, 10));
        return e;
    }

    private View aiSettingsCard() {
        final AiClient.Config cfg = AiKeyStore.load(this);
        LinearLayout card = Ui.card(this);
        card.addView(Ui.text(this, "接口配置（OpenAI 兼容）", 15, Theme.TEXT, Theme.display()));
        card.addView(Ui.spacer(this, 6));
        card.addView(Ui.text(this,
                "当前 Key：" + AiClient.maskKey(cfg.apiKey)
                        + (AiKeyStore.usesKeyStore()
                                ? "（AndroidKeyStore 加密保存）"
                                : "（本机 Android 版本较低，Key 仅存应用私有目录）"),
                11, Theme.TEXT_MUTE, Theme.body()));
        card.addView(Ui.spacer(this, 12));
        card.addView(Ui.label(this, "Base URL"));
        card.addView(Ui.spacer(this, 6));
        final EditText baseBox = aiField(AiClient.DEFAULT_BASE, cfg.baseUrl, false);
        card.addView(baseBox);
        card.addView(Ui.spacer(this, 4));
        final TextView endpointHint = Ui.text(this,
                "实际请求地址：" + cfg.endpoint()
                        + "（Base URL 填域名、/v1 或完整 chat 地址都可以）",
                11, Theme.TEXT_MUTE, Theme.body());
        card.addView(endpointHint);
        baseBox.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                endpointHint.setText("实际请求地址："
                        + AiClient.endpointFor(s.toString())
                        + "（Base URL 填域名、/v1 或完整 chat 地址都可以）");
            }
            @Override public void afterTextChanged(android.text.Editable s) { }
        });
        card.addView(Ui.spacer(this, 10));
        card.addView(Ui.label(this, "API Key"));
        card.addView(Ui.spacer(this, 6));
        final EditText keyBox = aiField(cfg.apiKey.isEmpty() ? "sk-…" : "留空表示不修改",
                "", true);
        card.addView(keyBox);
        card.addView(Ui.spacer(this, 10));
        final EditText tempBox = aiField("0.7", String.valueOf(cfg.temperature), false);
        tempBox.setInputType(InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        card.addView(Ui.label(this, "模型"));
        card.addView(Ui.spacer(this, 6));
        final TextView status = Ui.text(this, "", 11.5f, Theme.TEXT_DIM, Theme.body());
        final EditText modelBox = aiField(AiClient.DEFAULT_MODEL, cfg.model, false);
        LinearLayout modelRow = Ui.row(this);
        modelRow.addView(modelBox, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        modelRow.addView(Ui.hspacer(this, 10));
        final TextView fetchModels = Ui.ghost(this, "拉取模型");
        fetchModels.setOnClickListener(v -> {
            final AiClient.Config next =
                    readAiForm(baseBox, keyBox, modelBox, tempBox, cfg);
            fetchModels.setEnabled(false);
            fetchModels.setAlpha(0.55f);
            fetchModels.setText("拉取中…");
            status.setText(next.apiKey.trim().isEmpty()
                    ? "未填 API Key，先尝试无鉴权拉取模型列表…"
                    : "正在从接口拉取模型列表…");
            status.setTextColor(Theme.TEXT_DIM);
            new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        final List<String> models = AiClient.fetchModels(next);
                        ui.post(() -> {
                            fetchModels.setEnabled(true);
                            fetchModels.setAlpha(1f);
                            fetchModels.setText("拉取模型");
                            if (models.isEmpty()) {
                                status.setText("接口返回的模型列表为空，可手动填写模型名。");
                                status.setTextColor(Theme.AMBER);
                                return;
                            }
                            status.setText("已拉取 " + models.size()
                                    + " 个模型，点选一个填入。");
                            status.setTextColor(Theme.GREEN);
                            AppLog.i("ai", "拉取模型列表成功 count=" + models.size()
                                    + " host=" + next.baseUrl);
                            showModelPicker(models, modelBox, baseBox, keyBox,
                                    tempBox, cfg, status);
                        });
                    } catch (Throwable e) {
                        final String msg = AiClient.sanitizeForAi(
                                e.getMessage() == null
                                        ? e.getClass().getSimpleName()
                                        : e.getMessage(), 300);
                        ui.post(() -> {
                            fetchModels.setEnabled(true);
                            fetchModels.setAlpha(1f);
                            fetchModels.setText("拉取模型");
                            status.setText("拉取失败：" + msg + "。仍可手动填写模型名。");
                            status.setTextColor(Theme.RED);
                            AppLog.w("ai", "拉取模型列表失败：" + msg);
                        });
                    }
                }
            }, "ai-models").start();
        });
        Ui.press(fetchModels);
        modelRow.addView(fetchModels);
        card.addView(modelRow);
        card.addView(Ui.spacer(this, 10));
        card.addView(Ui.label(this, "温度（0–2）"));
        card.addView(Ui.spacer(this, 6));
        card.addView(tempBox);
        card.addView(Ui.spacer(this, 14));

        LinearLayout btns = Ui.row(this);
        TextView save = Ui.button(this, "保存配置", Theme.ACCENT, 0xFFFFFFFF);
        save.setTextSize(14);
        save.setPadding(Theme.dp(this, 16), Theme.dp(this, 10),
                Theme.dp(this, 16), Theme.dp(this, 10));
        save.setOnClickListener(v -> {
            AiClient.Config next = readAiForm(baseBox, keyBox, modelBox, tempBox, cfg);
            AiKeyStore.save(this, next);
            AppLog.i("ai", "AI 配置已保存 model=" + next.model
                    + " host=" + next.baseUrl);
            toast("AI 配置已保存");
            showSettings();
        });
        Ui.press(save);
        btns.addView(save);
        btns.addView(Ui.hspacer(this, 10));
        TextView test = Ui.ghost(this, "测试连接");
        test.setOnClickListener(v -> {
            final AiClient.Config next = readAiForm(baseBox, keyBox, modelBox, tempBox, cfg);
            if (!next.ready()) {
                status.setText("先填好 Base URL、API Key 和模型名。");
                status.setTextColor(Theme.AMBER);
                return;
            }
            status.setText("正在测试（真发一条最小对话）…");
            status.setTextColor(Theme.TEXT_DIM);
            final long testStart = System.currentTimeMillis();
            AppLog.i("ai", "AI 连接测试开始 model=" + next.model
                    + " endpoint=" + next.endpoint());
            new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        List<AiClient.Msg> msgs = new ArrayList<>();
                        msgs.add(new AiClient.Msg("user", "回复 OK"));
                        String reply = AiClient.chat(next, msgs, null);
                        long elapsed = System.currentTimeMillis() - testStart;
                        if (reply == null || reply.trim().isEmpty()) {
                            AppLog.w("ai", "AI 连接测试空回复 elapsedMs=" + elapsed);
                            ui.post(() -> {
                                status.setText("连接失败：接口返回空回复（"
                                        + elapsed / 1000 + " 秒），换个模型或检查接口。");
                                status.setTextColor(Theme.RED);
                            });
                            return;
                        }
                        AppLog.i("ai", "AI 连接测试成功 elapsedMs=" + elapsed
                                + " replyChars=" + reply.length());
                        ui.post(() -> {
                            status.setText("连接成功（" + elapsed / 1000
                                    + " 秒），模型回复："
                                    + AiClient.truncate(reply.trim(), 60));
                            status.setTextColor(Theme.GREEN);
                        });
                    } catch (Throwable e) {
                        long elapsed = System.currentTimeMillis() - testStart;
                        String msg = e.getMessage() == null
                                ? e.getClass().getSimpleName() : e.getMessage();
                        AppLog.w("ai", "AI 连接测试失败 elapsedMs=" + elapsed
                                + " error=" + AiClient.sanitizeForAi(msg, 300));
                        ui.post(() -> {
                            status.setText("连接失败：" + msg);
                            status.setTextColor(Theme.RED);
                        });
                    }
                }
            }, "ai-test").start();
        });
        btns.addView(test);
        card.addView(btns);
        card.addView(Ui.spacer(this, 8));
        card.addView(status);
        card.addView(Ui.spacer(this, 6));
        card.addView(Ui.text(this,
                "支持 OpenAI 及兼容 /chat/completions 的接口（如 DeepSeek、通义、本地网关），"
                        + "改 Base URL 与模型名即可。日志不记录 Key。",
                11, Theme.TEXT_MUTE, Theme.body()));
        card.addView(Ui.spacer(this, 14));

        final java.util.concurrent.atomic.AtomicBoolean ballOn =
                new java.util.concurrent.atomic.AtomicBoolean(
                        prefs.getBoolean("ai_ball_on", true));
        card.addView(toggleRow("显示 AI 悬浮球", "所有页面右下角圆球，可拖动吸附边缘",
                ballOn.get(), ballOn, new Runnable() {
                    @Override public void run() {
                        prefs.edit().putBoolean("ai_ball_on", ballOn.get()).apply();
                        if (aiAssistant != null) aiAssistant.refreshVisibility();
                    }
                }));
        card.addView(Ui.spacer(this, 12));
        final java.util.concurrent.atomic.AtomicBoolean confirmOn =
                new java.util.concurrent.atomic.AtomicBoolean(
                        prefs.getBoolean("ai_confirm_send", true));
        card.addView(toggleRow("发送本机信息前确认",
                "文件索引、日志、状态摘要发给 AI 前先弹窗确认",
                confirmOn.get(), confirmOn, new Runnable() {
                    @Override public void run() {
                        prefs.edit().putBoolean("ai_confirm_send", confirmOn.get()).apply();
                    }
                }));
        card.addView(Ui.spacer(this, 12));
        card.addView(Ui.text(this, "对话历史与上下文", 13, Theme.TEXT, Theme.uiMedium()));
        card.addView(Ui.spacer(this, 4));
        card.addView(Ui.text(this,
                "对话历史保存在本机，不手动清空就一直保留（最多 400 条 / 约 2MB，超限裁剪最旧）。"
                        + "上下文接近阈值时自动把早期对话总结为摘要再发送，本地记录不删。",
                11, Theme.TEXT_MUTE, Theme.body()));
        card.addView(Ui.spacer(this, 8));
        int curThreshold = prefs.getInt("ai_compress_threshold", AiHistory.MID);
        String[] labels = {"关闭", "8k", "16k", "32k"};
        int[] values = {AiHistory.OFF, AiHistory.LOW, AiHistory.MID, AiHistory.HIGH};
        int curIdx = 2;
        for (int i = 0; i < values.length; i++) {
            if (values[i] == curThreshold) curIdx = i;
        }
        ChoiceRow compressPicker = new ChoiceRow(this, labels, curIdx);
        compressPicker.setOnPick(new ChoiceRow.OnPick() {
            @Override public void onPick(int index, String label) {
                prefs.edit().putInt("ai_compress_threshold", values[index]).apply();
                toast(index == 0 ? "已关闭自动压缩" : "自动压缩阈值 " + labels[index] + " tokens");
            }
        });
        card.addView(Ui.text(this, "自动压缩阈值（估算 tokens）", 11,
                Theme.TEXT_DIM, Theme.body()));
        card.addView(Ui.spacer(this, 6));
        card.addView(compressPicker);
        return card;
    }

    private AiClient.Config readAiForm(EditText baseBox, EditText keyBox,
                                       EditText modelBox, EditText tempBox,
                                       AiClient.Config current) {
        AiClient.Config next = new AiClient.Config();
        String base = baseBox.getText().toString().trim();
        next.baseUrl = base.isEmpty() ? AiClient.DEFAULT_BASE : base;
        String key = keyBox.getText().toString().trim();
        next.apiKey = key.isEmpty() ? current.apiKey : key;
        String model = modelBox.getText().toString().trim();
        next.model = model.isEmpty() ? AiClient.DEFAULT_MODEL : model;
        try {
            next.temperature = Math.max(0, Math.min(2,
                    Double.parseDouble(tempBox.getText().toString().trim())));
        } catch (Exception e) {
            next.temperature = AiClient.DEFAULT_TEMPERATURE;
        }
        return next;
    }

    /** Searchable model list from GET /models; tapping fills and saves. */
    private void showModelPicker(final List<String> models,
                                 final EditText modelBox, final EditText baseBox,
                                 final EditText keyBox, final EditText tempBox,
                                 final AiClient.Config cfg, final TextView status) {
        final String current = modelBox.getText().toString().trim();
        LinearLayout root = Ui.column(this);
        int pad = Theme.dp(this, 18);
        root.setPadding(pad, Theme.dp(this, 8), pad, 0);
        final EditText search = aiField("搜索模型…", "", false);
        root.addView(search);
        root.addView(Ui.spacer(this, 8));
        final TextView count = Ui.text(this, "", 11, Theme.TEXT_MUTE, Theme.body());
        root.addView(count);
        root.addView(Ui.spacer(this, 6));
        ScrollView scroll = new ScrollView(this);
        final LinearLayout list = Ui.column(this);
        scroll.addView(list);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Theme.dp(this, 360)));

        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("选择模型（共 " + models.size() + " 个）")
                .setView(root)
                .setNegativeButton("取消", null)
                .create();

        final Runnable render = new Runnable() {
            @Override public void run() {
                List<String> shown = AiClient.filterModels(
                        models, search.getText().toString());
                count.setText(shown.size() == models.size()
                        ? "点选一个模型填入并保存"
                        : "匹配 " + shown.size() + " 个");
                list.removeAllViews();
                if (shown.isEmpty()) {
                    list.addView(Ui.text(MainActivity.this,
                            "没有匹配的模型，换个关键词或手动填写。",
                            12, Theme.TEXT_DIM, Theme.body()));
                    return;
                }
                int cap = Math.min(shown.size(), 200);
                for (int i = 0; i < cap; i++) {
                    final String id = shown.get(i);
                    boolean isCurrent = id.equals(current);
                    TextView row = Ui.text(MainActivity.this,
                            (isCurrent ? "● " : "") + id
                                    + (isCurrent ? "（当前）" : ""),
                            13.5f, isCurrent ? Theme.ACCENT_DEEP : Theme.TEXT,
                            Theme.mono());
                    row.setPadding(Theme.dp(MainActivity.this, 10),
                            Theme.dp(MainActivity.this, 11),
                            Theme.dp(MainActivity.this, 10),
                            Theme.dp(MainActivity.this, 11));
                    row.setBackground(Theme.roundStroke(MainActivity.this,
                            isCurrent ? Theme.ACCENT_DIM : Theme.BG, 10,
                            Theme.LINE_SOFT, 1));
                    row.setClickable(true);
                    row.setOnClickListener(v -> {
                        modelBox.setText(id);
                        modelBox.setSelection(id.length());
                        AiClient.Config next =
                                readAiForm(baseBox, keyBox, modelBox, tempBox, cfg);
                        AiKeyStore.save(MainActivity.this, next);
                        AppLog.i("ai", "已选择模型 model=" + id);
                        status.setText("已选择模型 " + id + " 并保存配置。");
                        status.setTextColor(Theme.GREEN);
                        toast("已选择模型 " + id);
                        dialog.dismiss();
                    });
                    list.addView(row);
                    list.addView(Ui.spacer(MainActivity.this, 6));
                }
                if (shown.size() > cap) {
                    list.addView(Ui.text(MainActivity.this,
                            "还有 " + (shown.size() - cap) + " 个，输入关键词缩小范围。",
                            11, Theme.TEXT_MUTE, Theme.body()));
                }
            }
        };
        search.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                render.run();
            }
            @Override public void afterTextChanged(android.text.Editable s) { }
        });
        render.run();
        dialog.show();
    }

    // ------------------------------------------------------------------ logs

    private View logCard() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.text(this, "运行日志", 15, Theme.TEXT, Theme.display()));
        card.addView(Ui.spacer(this, 6));
        card.addView(Ui.mono(this,
                "当前大小 " + Fmt.bytes(AppLog.totalBytes())
                        + "（上限约 1 MB，自动轮转）",
                11, Theme.TEXT_DIM));
        card.addView(Ui.spacer(this, 12));
        LinearLayout row1 = Ui.row(this);
        TextView view = Ui.ghost(this, "查看日志");
        view.setOnClickListener(x -> showLog());
        row1.addView(view, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row1.addView(Ui.hspacer(this, 10));
        TextView export = Ui.ghost(this, "导出日志");
        export.setOnClickListener(x -> startExportLog());
        row1.addView(export, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(row1);
        card.addView(Ui.spacer(this, 10));
        LinearLayout row2 = Ui.row(this);
        TextView share = Ui.ghost(this, "分享日志");
        share.setOnClickListener(x -> shareLog());
        row2.addView(share, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row2.addView(Ui.hspacer(this, 10));
        TextView clear = Ui.ghost(this, "清空日志");
        clear.setOnClickListener(x -> confirmClearLog(this::showSettings));
        row2.addView(clear, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(row2);
        return card;
    }

    private void showLog() {
        screen = "log";
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header("日志", this::showSettings));
        v.addView(Ui.spacer(this, 26));
        v.addView(Ui.eyebrow(this, "LOG"));
        v.addView(Ui.spacer(this, 10));
        v.addView(Ui.text(this, "最近日志", 26, Theme.TEXT, Theme.display()));
        v.addView(Ui.spacer(this, 6));
        v.addView(Ui.text(this,
                "大小 " + Fmt.bytes(AppLog.totalBytes())
                        + " · 最新在最下方 · 长按可选中复制",
                12, Theme.TEXT_DIM, Theme.body()));
        v.addView(Ui.spacer(this, 16));

        LinearLayout btns = Ui.row(this);
        TextView refresh = Ui.ghost(this, "刷新");
        refresh.setOnClickListener(x -> showLog());
        btns.addView(refresh, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        btns.addView(Ui.hspacer(this, 10));
        TextView export = Ui.ghost(this, "导出");
        export.setOnClickListener(x -> startExportLog());
        btns.addView(export, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        btns.addView(Ui.hspacer(this, 10));
        TextView share = Ui.ghost(this, "分享");
        share.setOnClickListener(x -> shareLog());
        btns.addView(share, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        btns.addView(Ui.hspacer(this, 10));
        TextView clear = Ui.ghost(this, "清空");
        clear.setOnClickListener(x -> confirmClearLog(this::showLog));
        btns.addView(clear, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        v.addView(btns);
        v.addView(Ui.spacer(this, 16));

        LinearLayout card = Ui.card(this);
        String text = AppLog.readRecent(200_000);
        TextView body = Ui.mono(this,
                text.isEmpty() ? "（暂无日志）" : text, 10, Theme.TEXT_DIM);
        body.setTextIsSelectable(true);
        card.addView(body);
        v.addView(card);
        swap(v);
        // Land on the newest lines.
        if (scroller != null) {
            scroller.post(new Runnable() {
                @Override public void run() {
                    scroller.fullScroll(View.FOCUS_DOWN);
                }
            });
        }
    }

    private void confirmClearLog(final Runnable after) {
        new AlertDialog.Builder(this)
                .setTitle("清空日志")
                .setMessage("将删除全部运行日志，无法恢复。")
                .setPositiveButton("清空", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        AppLog.clear();
                        toast("日志已清空");
                        if (after != null) after.run();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** SAF create-document flow; the write happens in onActivityResult. */
    private void startExportLog() {
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("text/plain");
        i.putExtra(Intent.EXTRA_TITLE,
                AppLog.exportFileName(System.currentTimeMillis()));
        try {
            startActivityForResult(i, REQ_EXPORT_LOG);
        } catch (Exception e) {
            toast("无法打开保存位置选择：" + e.getMessage());
            AppLog.e("app", "导出日志失败（无法打开 SAF）: " + e.getMessage());
        }
    }

    private void exportLogTo(final Uri uri) {
        new Thread(new Runnable() {
            @Override public void run() {
                String text = AppLog.exportHeader(MainActivity.this)
                        + AppLog.readRecent(Integer.MAX_VALUE);
                try {
                    OutputStream out = getContentResolver().openOutputStream(uri, "wt");
                    if (out == null) throw new java.io.IOException("无法打开目标文件");
                    try {
                        out.write(text.getBytes("UTF-8"));
                        out.flush();
                    } finally {
                        out.close();
                    }
                    AppLog.i("app", "日志已导出（" + Fmt.bytes(text.length()) + "）");
                    ui.post(new Runnable() {
                        @Override public void run() { toast("日志已导出"); }
                    });
                } catch (final Exception e) {
                    AppLog.e("app", "导出日志失败: " + e.getMessage());
                    ui.post(new Runnable() {
                        @Override public void run() {
                            toast("导出日志失败：" + e.getMessage());
                        }
                    });
                }
            }
        }, "log-export").start();
    }

    /** Writes the merged log into cache and shares it via LogFileProvider. */
    private void shareLog() {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String name = AppLog.exportFileName(System.currentTimeMillis());
                    File f = new File(LogFileProvider.shareDir(MainActivity.this), name);
                    AppLog.writeUtf8(f, AppLog.exportHeader(MainActivity.this)
                            + AppLog.readRecent(Integer.MAX_VALUE));
                    final Uri uri = LogFileProvider.uriFor(name);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            Intent i = new Intent(Intent.ACTION_SEND);
                            i.setType("text/plain");
                            i.putExtra(Intent.EXTRA_STREAM, uri);
                            i.putExtra(Intent.EXTRA_SUBJECT, "ShareBridge 日志");
                            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            try {
                                startActivity(Intent.createChooser(i, "分享日志"));
                                AppLog.i("app", "日志已发起分享");
                            } catch (Exception e) {
                                toast("没有可用的分享应用：" + e.getMessage());
                                AppLog.e("app", "分享日志失败: " + e.getMessage());
                            }
                        }
                    });
                } catch (final Exception e) {
                    AppLog.e("app", "分享日志失败: " + e.getMessage());
                    ui.post(new Runnable() {
                        @Override public void run() {
                            toast("分享日志失败：" + e.getMessage());
                        }
                    });
                }
            }
        }, "log-share").start();
    }

    private String rootStateText() {
        switch (RootShell.cachedState()) {
            case GRANTED: return "已授权（uid=0）";
            case DENIED: return "未授权（su 拒绝或超时）";
            case NO_SU: return "未检测到 su";
            default: return "未检测";
        }
    }

    private View rootCard() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.text(this, "Root 状态", 15, Theme.TEXT, Theme.display()));
        card.addView(Ui.spacer(this, 6));
        card.addView(Ui.mono(this, rootStateText(), 12,
                RootShell.isGranted() ? Theme.GREEN : Theme.TEXT_DIM));
        card.addView(Ui.spacer(this, 12));
        TextView probe = Ui.ghost(this, "请求 Root 授权");
        probe.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View x) {
                toast("正在请求 Root 授权…");
                new Thread(new Runnable() {
                    @Override public void run() {
                        final RootShell.State st = RootShell.probe(true);
                        ui.post(new Runnable() {
                            @Override public void run() {
                                toast("Root 状态：" + rootStateText());
                                showSettings();
                            }
                        });
                    }
                }, "root-probe").start();
            }
        });
        card.addView(probe);
        card.addView(Ui.spacer(this, 16));

        final java.util.concurrent.atomic.AtomicBoolean rootRecv =
                new java.util.concurrent.atomic.AtomicBoolean(prefs.getBoolean("root_receive", false));
        card.addView(toggleRow("允许 Root 接收",
                "接收先落应用暂存区，成功后用 su 安装到下方目录；确认页会明确提示",
                rootRecv.get(), rootRecv, new Runnable() {
                    @Override public void run() {
                        prefs.edit().putBoolean("root_receive", rootRecv.get()).apply();
                    }
                }));
        card.addView(Ui.spacer(this, 12));
        card.addView(Ui.label(this, "Root 接收目录"));
        card.addView(Ui.spacer(this, 8));
        final EditText dirBox = new EditText(this);
        dirBox.setHint("/data/local/tmp/ShareBridge");
        dirBox.setHintTextColor(Theme.TEXT_MUTE);
        dirBox.setTextColor(Theme.TEXT);
        dirBox.setTextSize(13);
        dirBox.setTypeface(Theme.mono());
        dirBox.setSingleLine(true);
        String saved = prefs.getString("root_dir", "");
        if (saved != null && !saved.isEmpty()) dirBox.setText(saved);
        dirBox.setBackground(Theme.roundStroke(this, Theme.BG_ELEV, 12, Theme.LINE, 1));
        int pad = Theme.dp(this, 12);
        dirBox.setPadding(pad, pad, pad, pad);
        card.addView(dirBox);
        card.addView(Ui.spacer(this, 10));
        TextView save = Ui.ghost(this, "保存 Root 接收目录");
        save.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View x) {
                String v = dirBox.getText().toString().trim();
                if (!v.startsWith("/") || v.length() < 2) {
                    toast("请输入绝对路径，如 /data/local/tmp/ShareBridge");
                    return;
                }
                prefs.edit().putString("root_dir", v).apply();
                toast("Root 接收目录已保存：" + v);
            }
        });
        LinearLayout dirBtns = Ui.row(this);
        dirBtns.addView(save, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        dirBtns.addView(Ui.hspacer(this, 10));
        TextView browseDir = Ui.ghost(this, "浏览选择");
        browseDir.setOnClickListener(x -> showRootBrowser(true));
        dirBtns.addView(browseDir, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(dirBtns);
        return card;
    }

    /** True when this receive should install via Root after transfer. */
    private boolean rootReceiveReady() {
        if (recvMode != PrivilegeMode.ROOT) return false;
        if (!prefs.getBoolean("root_receive", false)) return false;
        String dir = prefs.getString("root_dir", "");
        return dir != null && dir.startsWith("/") && RootShell.isGranted();
    }


    private View tile(String eyebrow, String title, String sub, int accent, int bgTint, Runnable onClick) {
        LinearLayout t = Ui.column(this);
        GradientDrawable d = Theme.round(this, bgTint, 20);
        d.setStroke(Theme.dp(this, 1), Theme.LINE);
        t.setBackground(d);
        int p = Theme.dp(this, 18);
        t.setPadding(p, p, p, p);
        t.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView num = Ui.mono(this, eyebrow, 10, Theme.TEXT_DIM);
        num.setLetterSpacing(0.16f);
        t.addView(num);
        t.addView(Ui.spacer(this, 14));
        TextView glyph = Ui.text(this, title.equals("发送") ? "↗" : "↙", 26, accent, Theme.display());
        t.addView(glyph);
        t.addView(Ui.spacer(this, 14));
        TextView name = Ui.text(this, title, 18, Theme.TEXT, Theme.display());
        t.addView(name);
        t.addView(Ui.spacer(this, 6));
        TextView s = Ui.text(this, sub, 12, Theme.TEXT_DIM, Theme.body());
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
        screen = "send";
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header("发送", this::showHome));
        v.addView(Ui.spacer(this, 26));
        v.addView(Ui.eyebrow(this, "01 — SEND"));
        v.addView(Ui.spacer(this, 10));
        v.addView(Ui.text(this, "选择文件或文件夹", 28, Theme.TEXT, Theme.display()));
        v.addView(Ui.spacer(this, 8));
        v.addView(Ui.text(this, "可多选、可多次追加；文件夹会保留相对路径与空目录。",
                13, Theme.TEXT_DIM, Theme.body()));
        v.addView(Ui.spacer(this, 16));
        v.addView(privilegeCard(true, this::showSend));
        v.addView(Ui.spacer(this, 16));
        v.addView(transportCard(true, this::showSend));
        v.addView(Ui.spacer(this, 16));

        TextView pick = Ui.button(this, picked.isEmpty() ? "选择文件" : "继续添加文件",
                Theme.SURFACE_HI, Theme.TEXT);
        pick.setOnClickListener(x -> openPicker());
        Ui.press(pick);
        v.addView(pick);
        v.addView(Ui.spacer(this, 10));
        TextView pickDir = Ui.button(this, "选择文件夹", Theme.SURFACE_HI, Theme.TEXT);
        pickDir.setOnClickListener(x -> openFolderPicker());
        Ui.press(pickDir);
        v.addView(pickDir);
        v.addView(Ui.spacer(this, 14));
        v.addView(Ui.label(this, "系统媒体"));
        v.addView(Ui.spacer(this, 8));
        LinearLayout mediaRow = Ui.row(this);
        MediaLibrary.Category[] mediaCats = MediaLibrary.Category.values();
        for (int i = 0; i < mediaCats.length; i++) {
            final MediaLibrary.Category cat = mediaCats[i];
            TextView b = Ui.button(this, cat.label, Theme.SURFACE_HI, Theme.TEXT);
            b.setTextSize(15);
            int ph = Theme.dp(this, 8), pv = Theme.dp(this, 14);
            b.setPadding(ph, pv, ph, pv);
            b.setOnClickListener(x -> openMediaPicker(cat));
            Ui.press(b);
            mediaRow.addView(b, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            if (i < mediaCats.length - 1) mediaRow.addView(Ui.hspacer(this, 10));
        }
        v.addView(mediaRow);
        v.addView(Ui.spacer(this, 10));
        int sendLevel = levelFor(sendMode);
        String appLabel = sendLevel >= 2 ? "一键传输应用（全数据）"
                : sendLevel == 1 ? "一键传输应用（安装包+外部数据）"
                : "一键传输应用（安装包）";
        TextView appPick = Ui.button(this, appSelected.isEmpty()
                        ? appLabel
                        : appLabel + " · 已选 " + appSelected.size(),
                Theme.ACCENT, 0xFFFFFFFF);
        appPick.setOnClickListener(x -> showAppPicker());
        Ui.press(appPick);
        v.addView(appPick);
        if (sendLevel >= 1) {
            String browseLabel = sendMode == PrivilegeMode.ROOT
                    ? "Root 浏览手机" : "ADB 浏览手机";
            v.addView(Ui.spacer(this, 10));
            TextView rootBrowse = Ui.button(this, rootBrowserSelected.isEmpty()
                            ? browseLabel
                            : browseLabel + "（已选 " + rootBrowserSelected.size() + "）",
                    Theme.SURFACE_HI, Theme.TEXT);
            rootBrowse.setOnClickListener(x -> showRootBrowser(false));
            Ui.press(rootBrowse);
            v.addView(rootBrowse);
            v.addView(Ui.spacer(this, 10));
            TextView rootPick = Ui.ghost(this, "手动输入路径（"
                    + (sendMode == PrivilegeMode.ROOT ? "Root" : "ADB") + "）");
            rootPick.setOnClickListener(x -> showRootPathDialog());
            v.addView(rootPick);
        } else {
            v.addView(Ui.spacer(this, 10));
            v.addView(Ui.text(this, "普通模式无特权浏览器；切到 ADB/Root 可浏览全机路径直读发送。",
                    11, Theme.TEXT_MUTE, Theme.body()));
        }

        v.addView(Ui.spacer(this, 18));
        v.addView(pickedList());
        if (!picked.isEmpty() || !pickedDirs.isEmpty()) {
            v.addView(Ui.spacer(this, 14));
            TextView go = Ui.button(this, "开始分享", Theme.ACCENT, 0xFFFFFFFF);
            go.setOnClickListener(x -> startShare());
            Ui.press(go);
            v.addView(go);
        } else {
            v.addView(Ui.spacer(this, 14));
            TextView connectOnly = Ui.button(this, "仅建立连接（远程文件）",
                    Theme.ACCENT, 0xFFFFFFFF);
            connectOnly.setOnClickListener(x -> startShare());
            Ui.press(connectOnly);
            v.addView(connectOnly);
            v.addView(Ui.spacer(this, 8));
            v.addView(Ui.text(this,
                    "不选文件也可以先连接：批准对方后双方可互相浏览、下载、上传"
                            + "对应权限档位可访问的目录。",
                    11, Theme.TEXT_MUTE, Theme.body()));
        }

        v.addView(Ui.spacer(this, 22));
        LinearLayout hint = Ui.card(this);
        hint.addView(Ui.label(this, "提示"));
        hint.addView(Ui.spacer(this, 8));
        hint.addView(Ui.text(this,
                sendTransport.isDirect()
                        ? "开始分享后本机开热点，屏幕显示热点名与密码；接收端切到 Direct 填入连接，"
                                + "发现会话后仍需你在这里批准对方设备。无自动发现时让对方输入热点网关 IP 与配对码。"
                        : "接收端在同一 Wi-Fi 会自动看到这个会话并点选连接；连接后需要你在这里批准对方设备，才会下发清单。无自动发现时，让对方输入你的 IP 与显示的 6 位配对码。",
                12, Theme.TEXT_DIM, Theme.body()));
        v.addView(hint);

        swap(v);
    }

    /**
     * 待发送列表窗口：固定高度上限、窗口内独立上下滚动。文件少时按内容
     * 收缩，多时封顶（约 320dp / 屏高 42% 取小），不再把发送页拉长。
     * 行分批渲染（首批 60、滚到底或点「显示更多」续加），千级文件也不卡；
     * 移除单个文件原地刷新并保持窗口滚动位置。
     */
    private View pickedList() {
        LinearLayout card = Ui.card(this);
        LinearLayout head = Ui.row(this);
        head.addView(Ui.label(this, "待发送"));
        head.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        pickedHeadText = Ui.mono(this, "", 12, Theme.TEXT_DIM);
        head.addView(pickedHeadText);
        TextView clearBtn = Ui.text(this, "清空", 13, Theme.ACCENT_DEEP, Theme.body());
        clearBtn.setPadding(Theme.dp(this, 14), Theme.dp(this, 4), 0, Theme.dp(this, 4));
        clearBtn.setClickable(true);
        clearBtn.setOnClickListener(x -> {
            if (picked.isEmpty() && pickedDirs.isEmpty()) return;
            picked.clear();
            pickedDirs.clear();
            pickedShown = 60;
            showSend();
        });
        head.addView(clearBtn);
        card.addView(head);
        card.addView(Ui.spacer(this, 10));

        pickedScroll = new ScrollView(this);
        pickedScroll.setVerticalScrollBarEnabled(true);
        pickedScroll.setScrollbarFadingEnabled(true);
        // Nested scrolling: while the window itself can still move in the
        // drag direction, keep the gesture; at its edge, hand it back so
        // the outer page takes over smoothly.
        pickedScroll.setOnTouchListener(new View.OnTouchListener() {
            private float lastY;
            @Override public boolean onTouch(View view, android.view.MotionEvent e) {
                switch (e.getActionMasked()) {
                    case android.view.MotionEvent.ACTION_DOWN:
                        lastY = e.getY();
                        view.getParent().requestDisallowInterceptTouchEvent(
                                pickedScroll.canScrollVertically(1)
                                        || pickedScroll.canScrollVertically(-1));
                        break;
                    case android.view.MotionEvent.ACTION_MOVE:
                        float dy = lastY - e.getY();
                        lastY = e.getY();
                        boolean can = dy > 0 ? pickedScroll.canScrollVertically(1)
                                : pickedScroll.canScrollVertically(-1);
                        view.getParent().requestDisallowInterceptTouchEvent(can);
                        break;
                    case android.view.MotionEvent.ACTION_UP:
                    case android.view.MotionEvent.ACTION_CANCEL:
                        view.getParent().requestDisallowInterceptTouchEvent(false);
                        break;
                }
                return false;
            }
        });
        if (android.os.Build.VERSION.SDK_INT >= 23) {
            pickedScroll.setOnScrollChangeListener(new View.OnScrollChangeListener() {
                @Override public void onScrollChange(View view, int x, int y,
                                                     int oldX, int oldY) {
                    if (pickedRows == null || pickedShown >= picked.size()) return;
                    int viewport = pickedScroll.getHeight();
                    int contentH = pickedRows.getHeight();
                    if (y + viewport >= contentH - Theme.dp(MainActivity.this, 240)) {
                        pickedShown = Math.min(picked.size(), pickedShown + 120);
                        renderPickedRows(false);
                    }
                }
            });
        }
        pickedRows = Ui.column(this);
        pickedScroll.addView(pickedRows, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(pickedScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        renderPickedRows(true);
        return card;
    }

    private void renderPickedRows(boolean resetScroll) {
        if (pickedRows == null || pickedScroll == null) return;
        final int keepY = resetScroll ? 0 : pickedScroll.getScrollY();
        long total = 0;
        for (Source src : picked) total += src.size();
        if (pickedHeadText != null) {
            pickedHeadText.setText(picked.size() + " 个文件"
                    + (pickedDirs.isEmpty() ? "" : " · " + pickedDirs.size() + " 个空目录")
                    + " · " + Fmt.bytes(total));
        }
        pickedRows.removeAllViews();
        if (picked.isEmpty()) {
            TextView empty = Ui.text(this, pickedDirs.isEmpty()
                            ? "尚未选择文件。用上方入口添加文件、文件夹、媒体或应用。"
                            : "只有空目录（" + pickedDirs.size() + " 个），开始分享后会原样在对端创建。",
                    12, Theme.TEXT_MUTE, Theme.body());
            empty.setPadding(0, Theme.dp(this, 10), 0, Theme.dp(this, 10));
            pickedRows.addView(empty);
        }
        int shown = Math.min(picked.size(), pickedShown);
        for (int i = 0; i < shown; i++) {
            final Source src = picked.get(i);
            LinearLayout r = Ui.row(this);
            r.setPadding(0, Theme.dp(this, 7), 0, Theme.dp(this, 7));
            TextView dot = Ui.text(this, "▪", 10, Theme.ACCENT_DEEP, Theme.body());
            dot.setPadding(0, 0, Theme.dp(this, 9), 0);
            r.addView(dot);
            LinearLayout col = Ui.column(this);
            TextView n = Ui.text(this, src.relPath(), 13, Theme.TEXT, Theme.body());
            n.setMaxLines(1);
            n.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            col.addView(n);
            col.addView(Ui.mono(this, Fmt.bytes(src.size()), 11, Theme.TEXT_MUTE));
            r.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            if (isAudioName(src.name())
                    && (src instanceof Source.FromFile || src instanceof Source.FromUri)) {
                final String akey = "pending:" + src.relPath() + ":" + src.size();
                TextView play = Ui.text(this,
                        AudioPreview.isPlaying(akey) ? "⏸" : "▶", 15,
                        Theme.ACCENT_DEEP, Theme.body());
                play.setPadding(Theme.dp(this, 10), Theme.dp(this, 8),
                        Theme.dp(this, 4), Theme.dp(this, 8));
                play.setClickable(true);
                play.setContentDescription("播放预览 " + src.name());
                play.setOnClickListener(x -> {
                    boolean ok = src instanceof Source.FromFile
                            ? AudioPreview.toggleFile(akey,
                                    ((Source.FromFile) src).file())
                            : AudioPreview.toggle(this, akey,
                                    ((Source.FromUri) src).uri());
                    if (!ok) toast("无法播放此音频");
                    play.setText(AudioPreview.isPlaying(akey) ? "⏸" : "▶");
                });
                r.addView(play);
            }
            TextView rm = Ui.text(this, "✕", 14, Theme.TEXT_MUTE, Theme.body());
            rm.setPadding(Theme.dp(this, 12), Theme.dp(this, 8), 0, Theme.dp(this, 8));
            rm.setClickable(true);
            rm.setOnClickListener(x -> {
                picked.remove(src);
                if (picked.isEmpty() && pickedDirs.isEmpty()) {
                    pickedShown = 60;
                    if (share == null) showSend(); else refreshFilesInline();
                } else {
                    renderPickedRows(false);
                }
            });
            r.addView(rm);
            pickedRows.addView(r);
            if (i < shown - 1) pickedRows.addView(Ui.hairline(this, Theme.LINE_SOFT));
        }
        if (picked.size() > shown) {
            TextView more = Ui.text(this,
                    "显示更多（还有 " + (picked.size() - shown) + " 个）",
                    13, Theme.ACCENT_DEEP, Theme.body());
            more.setGravity(android.view.Gravity.CENTER);
            more.setPadding(0, Theme.dp(this, 12), 0, Theme.dp(this, 12));
            more.setClickable(true);
            more.setOnClickListener(x -> {
                pickedShown = Math.min(picked.size(), pickedShown + 120);
                renderPickedRows(false);
            });
            pickedRows.addView(more);
        }
        // Window height: shrink to content when few, cap when many.
        int rowH = Theme.dp(this, 52);
        int contentH = picked.isEmpty() ? Theme.dp(this, 64)
                : shown * rowH + (picked.size() > shown ? Theme.dp(this, 44) : 0);
        int screenH = getResources().getDisplayMetrics().heightPixels;
        int cap = Math.min(Theme.dp(this, 320), (int) (screenH * 0.42f));
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) pickedScroll.getLayoutParams();
        lp.height = Math.min(contentH, cap);
        pickedScroll.setLayoutParams(lp);
        if (keepY > 0) pickedScroll.post(() -> pickedScroll.scrollTo(0, keepY));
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

    private void openFolderPicker() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(i, REQ_PICK_FOLDER);
        } catch (Exception e) {
            toast("系统不支持选择文件夹");
        }
    }

    /** Privileged-path send: local user types an absolute path; peer never can. */
    private void showRootPathDialog() {
        final EditText input = new EditText(this);
        input.setHint("/data/... 或 /sdcard/...");
        input.setSingleLine(true);
        input.setTextColor(Theme.TEXT);
        input.setHintTextColor(Theme.TEXT_MUTE);
        int pad = Theme.dp(this, 16);
        input.setPadding(pad, pad, pad, 0);
        new AlertDialog.Builder(this)
                .setTitle((sendMode == PrivilegeMode.ROOT ? "Root" : "ADB") + " 路径发送")
                .setMessage("输入本机绝对路径（文件或文件夹）。只枚举元数据，传输时直读原文件，不占发送端暂存空间。")
                .setView(input)
                .setPositiveButton("添加", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        String path = input.getText().toString().trim();
                        if (!path.startsWith("/")) { toast("请输入绝对路径"); return; }
                        addRootPath(path);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void addRootPath(final String path) {
        List<String> one = new ArrayList<>();
        one.add(path);
        addRootPaths(one, false);
    }

    /**
     * Expands each selected local/Root path and appends what succeeded.
     * One bad path never discards the rest; failures are counted in the
     * toast and (from the browser) stay selected for a retry.
     */
    private void addRootPaths(final List<String> paths, final boolean fromBrowser) {
        if (paths.isEmpty()) return;
        toast(paths.size() == 1 ? "正在处理路径…" : "正在处理 " + paths.size() + " 个路径…");
        new Thread(new Runnable() {
            @Override public void run() {
                final List<Source> sources = new ArrayList<>();
                final List<String> dirs = new ArrayList<>();
                final List<String> succeeded = new ArrayList<>();
                int skipped = 0;
                int failed = 0;
                String firstError = null;
                for (String path : paths) {
                    try {
                        FolderExpander.Result r = expandLocalPath(path);
                        sources.addAll(r.sources);
                        dirs.addAll(r.emptyDirs);
                        skipped += r.skipped;
                        succeeded.add(path);
                    } catch (Exception e) {
                        failed++;
                        if (firstError == null) firstError = e.getMessage();
                    }
                }
                final int fSkipped = skipped;
                final int fFailed = failed;
                final String fFirstError = firstError;
                ui.post(new Runnable() {
                    @Override public void run() {
                        picked.addAll(sources);
                        pickedDirs.addAll(dirs);
                        if (fromBrowser) rootBrowserSelected.removeAll(succeeded);
                        if (!succeeded.isEmpty()) {
                            String msg = "已添加 " + sources.size() + " 个文件"
                                    + (dirs.isEmpty() ? "" : "、" + dirs.size() + " 个空目录")
                                    + (fSkipped > 0 ? "，跳过 " + fSkipped + " 项" : "");
                            if (fFailed > 0) {
                                msg += "；" + fFailed + " 个路径失败"
                                        + (fFirstError == null ? "" : "（" + fFirstError + "）");
                            }
                            toast(msg);
                            showSend();
                        } else {
                            toast("添加失败" + (fFailed > 1 ? "（" + fFailed + " 个路径）" : "")
                                    + "：" + fFirstError);
                            if (fromBrowser) showRootBrowser(false);
                        }
                    }
                });
            }
        }, "root-path").start();
    }

    /**
     * Expands a local path for sending with zero staging: readable files go
     * through sendfile, the rest stream from the privileged shell (dd)
     * at transfer time. Enumeration is metadata-only.
     */
    private FolderExpander.Result expandLocalPath(String path) throws Exception {
        String base = new File(path).getName();
        if (base.isEmpty()) base = "root";
        if (sendMode != PrivilegeMode.NORMAL) {
            String err = privShellError(sendMode);
            if (err != null) throw new Exception(err);
            PrivShell shell = shellFor(sendMode);
            PrivShell.EnumEntry st = shell.statOne(path, base);
            if (st == null) {
                throw new Exception((sendMode == PrivilegeMode.ROOT ? "Root" : "ADB")
                        + " 也看不到该路径: " + path);
            }
            FolderExpander.Result r = new FolderExpander.Result();
            if (!st.isDir) {
                Source src = AppBundle.sourceForPath(shell, path, base);
                if (src == null) throw new Exception("路径不可读: " + path);
                r.sources.add(src);
                return r;
            }
            PrivShell.EnumResult er = shell.enumerate(path, base, null);
            if (!er.exists) throw new Exception("目录不存在: " + path);
            r.sources.addAll(AppBundle.sourcesForEnum(shell, er));
            r.emptyDirs.addAll(er.emptyDirs);
            r.skipped = er.skipped;
            r.truncated = er.truncated;
            if (r.sources.isEmpty() && r.emptyDirs.isEmpty()) {
                throw new Exception("路径为空或全部不可读: " + path);
            }
            return r;
        }
        File f = new File(path);
        if (f.canRead() && (f.isFile() || f.isDirectory())) {
            FolderExpander.Result r = FolderExpander.expandFile(f);
            if (!r.sources.isEmpty() || !r.emptyDirs.isEmpty()) return r;
        }
        throw new Exception("普通模式不可读该路径（切到 ADB/Root 后重试）: " + path);
    }

    // -------------------------------------------------------- Media picker

    private static final int MEDIA_PAGE = 500;
    private static final int MEDIA_RENDER_STEP = 120;

    private boolean permGranted(String perm) {
        return perm != null
                && checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
    }

    /** Current photo/video grant combination (full / one kind / partial / none). */
    private MediaLibrary.VisualAccess visualAccess() {
        int sdk = Build.VERSION.SDK_INT;
        return MediaLibrary.visualAccess(sdk,
                permGranted("android.permission.READ_MEDIA_IMAGES"),
                permGranted("android.permission.READ_MEDIA_VIDEO"),
                permGranted("android.permission.READ_MEDIA_VISUAL_USER_SELECTED"),
                permGranted("android.permission.READ_EXTERNAL_STORAGE"));
    }

    /**
     * True when the picker may open at all: recordings need their single
     * permission; the merged picker opens with either kind granted (or
     * Android 14 partial access) and degrades to what is authorized.
     */
    private boolean mediaPermissionGranted(MediaLibrary.Category cat) {
        if (cat.isVisual()) return !visualAccess().isNone();
        String[] perms = MediaLibrary.permissionsFor(cat, Build.VERSION.SDK_INT);
        return perms.length == 0 || permGranted(perms[0]);
    }

    /** Permissions of this category that are not granted yet. */
    private String[] missingMediaPermissions(MediaLibrary.Category cat) {
        List<String> missing = new ArrayList<>();
        for (String perm : MediaLibrary.permissionsFor(cat, Build.VERSION.SDK_INT)) {
            if (!permGranted(perm)) missing.add(perm);
        }
        return missing.toArray(new String[0]);
    }

    /**
     * Entry point from the send screen. The merged picker requests
     * READ_MEDIA_IMAGES + READ_MEDIA_VIDEO together on Android 13+; if
     * one is denied it still opens showing only the granted kind (with a
     * notice and a re-request action). Already-degraded access opens
     * directly instead of nagging with a dialog on every tap.
     */
    private void openMediaPicker(MediaLibrary.Category cat) {
        if (mediaPermissionGranted(cat)) {
            showMediaPicker(cat);
            return;
        }
        String[] missing = missingMediaPermissions(cat);
        if (missing.length == 0) {
            showMediaPicker(cat);
            return;
        }
        pendingMediaCategory = cat;
        requestPermissions(missing, REQ_MEDIA);
    }

    /** Re-requests the missing photo/video permission from inside the picker. */
    private void upgradeMediaPermission() {
        MediaLibrary.Category cat = mediaCategory;
        if (cat == null) return;
        String[] missing = missingMediaPermissions(cat);
        if (missing.length == 0) {
            loadMediaPage(true);
            return;
        }
        pendingMediaCategory = cat;
        requestPermissions(missing, REQ_MEDIA_UPGRADE);
    }

    private void showMediaPermissionDenied(final MediaLibrary.Category cat) {
        screen = "media";
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header("发送 · " + cat.label, this::showSend));
        v.addView(Ui.spacer(this, 26));
        v.addView(Ui.eyebrow(this, cat.eyebrow));
        v.addView(Ui.spacer(this, 10));
        v.addView(Ui.text(this, "需要" + MediaLibrary.permissionLabel(cat, Build.VERSION.SDK_INT)
                + "权限", 26, Theme.TEXT, Theme.display()));
        v.addView(Ui.spacer(this, 10));
        v.addView(Ui.text(this,
                (cat.isVisual()
                        ? "读取系统照片与视频需要你授予「照片和视频」权限（照片、视频任一即可，"
                                + "只授予一项时只显示该类）。"
                        : "读取系统" + cat.noun + "需要你授予「"
                                + MediaLibrary.permissionLabel(cat, Build.VERSION.SDK_INT)
                                + "」权限。")
                        + "ShareBridge 只在你选择时读取所选文件用于发送。"
                        + "也可以改用普通文件选择器手动挑选，不需要这个权限。",
                13, Theme.TEXT_DIM, Theme.body()));
        v.addView(Ui.spacer(this, 18));
        TextView retry = Ui.button(this, "再次请求权限", Theme.ACCENT, 0xFFFFFFFF);
        retry.setOnClickListener(x -> openMediaPicker(cat));
        Ui.press(retry);
        v.addView(retry);
        v.addView(Ui.spacer(this, 10));
        TextView settings = Ui.ghost(this, "去系统设置授权");
        settings.setOnClickListener(x -> {
            try {
                Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Exception e) {
                toast("无法打开系统设置");
            }
        });
        v.addView(settings);
        v.addView(Ui.spacer(this, 10));
        TextView picker = Ui.ghost(this, "改用文件选择器");
        picker.setOnClickListener(x -> openPicker());
        v.addView(picker);
        swap(v);
    }

    private void showMediaPicker(MediaLibrary.Category cat) {
        showMediaPicker(cat, false);
    }

    private void showMediaPicker(MediaLibrary.Category cat, boolean preserve) {
        screen = "media";
        mediaCategory = cat;
        if (!preserve) {
            mediaFilter = "";
            mediaFilterKind = MediaLibrary.Filter.ALL;
            mediaSelected.clear();
        }
        mediaItems.clear();
        mediaFallbackAllAudio = false;
        mediaError = null;
        mediaNotice = null;
        mediaHasMore = false;
        mediaRenderLimit = MEDIA_RENDER_STEP;
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header("发送 · " + cat.label, this::showSend));
        v.addView(Ui.spacer(this, 18));
        v.addView(Ui.eyebrow(this, cat.eyebrow));
        v.addView(Ui.spacer(this, 10));
        v.addView(Ui.text(this, "选择" + cat.noun, 26, Theme.TEXT, Theme.display()));
        v.addView(Ui.spacer(this, 6));
        v.addView(Ui.text(this,
                cat == MediaLibrary.Category.RECORDINGS
                        ? "来自系统录音目录（Recordings、MIUI/sound_recorder 等），按时间倒序。"
                                + "可多选，确认后加入待发送列表。"
                        : "照片与视频混排，按时间倒序（视频带 ▶ 与时长）。"
                                + "点行勾选，点缩略图或「预览」全览；可多选，确认后加入待发送列表。",
                12, Theme.TEXT_DIM, Theme.body()));
        v.addView(Ui.spacer(this, 14));
        if (cat.isVisual()) {
            String[] labels = new String[MediaLibrary.Filter.values().length];
            for (int i = 0; i < labels.length; i++) {
                labels[i] = MediaLibrary.Filter.values()[i].label;
            }
            ChoiceRow filterRow = new ChoiceRow(this, labels, mediaFilterKind.ordinal());
            filterRow.setOnPick(new ChoiceRow.OnPick() {
                @Override public void onPick(int index, String label) {
                    mediaFilterKind = MediaLibrary.Filter.values()[index];
                    mediaRenderLimit = MEDIA_RENDER_STEP;
                    renderMediaList();
                }
            });
            v.addView(filterRow);
            v.addView(Ui.spacer(this, 12));
        }

        final EditText filterBox = new EditText(this);
        filterBox.setHint(cat.isVisual() ? "按名称搜索照片与视频" : "按名称搜索" + cat.noun);
        filterBox.setHintTextColor(Theme.TEXT_MUTE);
        filterBox.setTextColor(Theme.TEXT);
        filterBox.setTextSize(14);
        filterBox.setSingleLine(true);
        filterBox.setBackground(Theme.roundStroke(this, Theme.BG_ELEV, 12, Theme.LINE, 1));
        int fpad = Theme.dp(this, 12);
        filterBox.setPadding(fpad, fpad, fpad, fpad);
        filterBox.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                if (mediaRestoringFilter) return;
                mediaFilter = s.toString().trim();
                mediaRenderLimit = MEDIA_RENDER_STEP;
                // Debounce, then re-query so search reaches past the first page.
                final int g = ++mediaGen;
                ui.postDelayed(new Runnable() {
                    @Override public void run() {
                        if (g == mediaGen && mediaListView != null) loadMediaPage(true);
                    }
                }, 350);
            }
            @Override public void afterTextChanged(android.text.Editable s) { }
        });
        if (preserve && !mediaFilter.isEmpty()) {
            mediaRestoringFilter = true;
            filterBox.setText(mediaFilter);
            filterBox.setSelection(mediaFilter.length());
            mediaRestoringFilter = false;
        }
        v.addView(filterBox);
        v.addView(Ui.spacer(this, 12));

        mediaListView = Ui.column(this);
        v.addView(mediaListView);
        v.addView(Ui.spacer(this, 110));
        swap(v);
        buildMediaBar();
        renderMediaList();
        loadMediaPage(true);
    }

    private Uri mediaCollectionUri(MediaLibrary.Category cat, MediaLibrary.Kind kind) {
        if (cat == MediaLibrary.Category.RECORDINGS) {
            return MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
        }
        return kind == MediaLibrary.Kind.VIDEO
                ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
    }

    private static final java.util.Comparator<MediaEntry> MEDIA_NEWEST_FIRST =
            new java.util.Comparator<MediaEntry>() {
                @Override public int compare(MediaEntry a, MediaEntry b) {
                    return MediaLibrary.compareNewestFirst(
                            a.dateSec, a.id, a.uri.toString(),
                            b.dateSec, b.id, b.uri.toString());
                }
            };

    /**
     * Loads the next page (or the first page when reset) off the UI thread.
     * The merged picker queries Images and Video separately - only the
     * authorized kinds, so a denied category is never touched - each with
     * its own offset (rows of that kind already loaded), then merges the
     * page newest-first. A page is up to MEDIA_PAGE rows per kind; this
     * keeps paging exact (nothing skipped or repeated) without relying on
     * MediaStore.Files permission filtering, which varies by OEM.
     */
    private void loadMediaPage(final boolean reset) {
        final MediaLibrary.Category cat = mediaCategory;
        if (cat == null) return;
        final int gen = ++mediaGen;
        final String filter = mediaFilter;
        final MediaLibrary.VisualAccess access = visualAccess();
        int photoOffset = 0;
        int videoOffset = 0;
        int audioOffset = 0;
        if (!reset) {
            for (MediaEntry e : mediaItems) {
                if (e.kind == MediaLibrary.Kind.PHOTO) photoOffset++;
                else if (e.kind == MediaLibrary.Kind.VIDEO) videoOffset++;
                else audioOffset++;
            }
        }
        final int fPhotoOffset = photoOffset;
        final int fVideoOffset = videoOffset;
        final int fAudioOffset = audioOffset;
        mediaLoading = true;
        if (reset) {
            mediaItems.clear();
            mediaError = null;
            mediaNotice = null;
            mediaHasMore = false;
            if (filter.isEmpty()) mediaFallbackAllAudio = false;
        }
        renderMediaList();
        new Thread(new Runnable() {
            @Override public void run() {
                List<MediaEntry> page = new ArrayList<>();
                boolean fallback = false;
                boolean hasMore = false;
                String error = null;
                String notice = null;
                try {
                    if (cat.isVisual()) {
                        int queried = 0;
                        int failed = 0;
                        String firstError = null;
                        for (MediaLibrary.Kind kind : MediaLibrary.Kind.values()) {
                            if (!access.canRead(kind)) continue;
                            queried++;
                            try {
                                int off = kind == MediaLibrary.Kind.PHOTO
                                        ? fPhotoOffset : fVideoOffset;
                                List<MediaEntry> rows =
                                        queryMediaPage(cat, kind, filter, off, false);
                                if (rows.size() >= MEDIA_PAGE) hasMore = true;
                                page.addAll(rows);
                            } catch (SecurityException e) {
                                failed++;
                                if (firstError == null) {
                                    firstError = "没有读取" + kind.label + "的权限";
                                }
                            } catch (Exception e) {
                                failed++;
                                if (firstError == null) {
                                    firstError = e.getMessage() == null
                                            ? "读取" + kind.label + "失败" : e.getMessage();
                                }
                            }
                        }
                        if (queried == 0) {
                            error = "没有读取照片与视频的权限";
                        } else if (failed == queried) {
                            error = firstError;
                        } else if (failed > 0) {
                            notice = firstError + "，下面只显示其余媒体。";
                        }
                    } else {
                        page = queryMediaPage(cat, null, filter, fAudioOffset, false);
                        if (reset && filter.isEmpty() && page.isEmpty()) {
                            // No recorder directory matched: fall back to all
                            // audio and say so, instead of an empty picker.
                            page = queryMediaPage(cat, null, filter, 0, true);
                            fallback = !page.isEmpty();
                        }
                        hasMore = page.size() >= MEDIA_PAGE;
                    }
                } catch (SecurityException e) {
                    error = "没有读取" + cat.noun + "的权限";
                } catch (Exception e) {
                    error = e.getMessage() == null ? "读取媒体库失败" : e.getMessage();
                }
                final List<MediaEntry> fPage = page;
                final boolean fFallback = fallback;
                final boolean fHasMore = hasMore;
                final String fError = error;
                final String fNotice = notice;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (gen != mediaGen || mediaListView == null) return;
                        mediaLoading = false;
                        if (fError != null) {
                            mediaError = fError;
                            AppLog.w("media", "媒体查询失败 " + cat.label + ": " + fError);
                        } else {
                            int before = mediaItems.size();
                            List<MediaEntry> merged = MediaLibrary.mergeSorted(
                                    mediaItems, fPage, MEDIA_NEWEST_FIRST,
                                    new java.util.function.Function<MediaEntry, String>() {
                                        @Override public String apply(MediaEntry e) {
                                            return e.uri.toString();
                                        }
                                    });
                            mediaItems.clear();
                            mediaItems.addAll(merged);
                            mediaHasMore = fHasMore && mediaItems.size() > before;
                            if (reset) mediaFallbackAllAudio = fFallback;
                            mediaNotice = fNotice;
                            AppLog.i("media", "媒体列表 " + cat.label + " 本页 "
                                    + fPage.size() + " 条，累计 " + mediaItems.size()
                                    + (mediaFallbackAllAudio ? "（全部音频回退）" : ""));
                        }
                        renderMediaList();
                    }
                });
            }
        }, "media-query").start();
    }

    private List<MediaEntry> queryMediaPage(MediaLibrary.Category cat,
                                            MediaLibrary.Kind kind, String filter,
                                            int offset, boolean allAudio) throws Exception {
        int sdk = Build.VERSION.SDK_INT;
        List<String> cols = new ArrayList<>();
        cols.add(MediaStore.MediaColumns._ID);
        cols.add(MediaStore.MediaColumns.DISPLAY_NAME);
        cols.add(MediaStore.MediaColumns.SIZE);
        cols.add(MediaStore.MediaColumns.DATE_ADDED);
        cols.add(MediaStore.MediaColumns.DATE_MODIFIED);
        cols.add(MediaStore.MediaColumns.MIME_TYPE);
        cols.add(MediaStore.MediaColumns.DATA);
        if (sdk >= 29) cols.add("relative_path");
        cols.add("bucket_display_name");
        if (sdk >= 29 && (cat == MediaLibrary.Category.RECORDINGS
                || kind == MediaLibrary.Kind.VIDEO)) cols.add("duration");
        String[] projection = cols.toArray(new String[0]);

        List<String> where = new ArrayList<>();
        List<String> args = new ArrayList<>();
        if (filter != null && !filter.isEmpty()) {
            where.add(MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ? ESCAPE '\\'");
            args.add("%" + filter.replace("\\", "\\\\")
                    .replace("%", "\\%").replace("_", "\\_") + "%");
        }
        if (cat == MediaLibrary.Category.RECORDINGS && !allAudio) {
            String[] patterns = {"%recordings/%", "%recording/%", "%sound_recorder%",
                    "%voice recorder%", "%voice_recorder%", "%call recording%",
                    "%call_recording%", "%录音%", "%miui%record%",
                    "Recordings", "Recording"};
            List<String> pathCols = new ArrayList<>();
            if (sdk >= 29) pathCols.add("relative_path");
            pathCols.add(MediaStore.MediaColumns.DATA);
            pathCols.add("bucket_display_name");
            StringBuilder group = new StringBuilder("(");
            boolean first = true;
            for (String col : pathCols) {
                for (String pat : patterns) {
                    if (!first) group.append(" OR ");
                    first = false;
                    group.append(col).append(" LIKE ?");
                    args.add(pat);
                }
            }
            group.append(")");
            where.add(group.toString());
        }
        String selection = where.isEmpty() ? null : Fmt.join(where, " AND ");
        String[] selectionArgs = args.isEmpty() ? null : args.toArray(new String[0]);
        String sort = MediaStore.MediaColumns.DATE_ADDED + " DESC, "
                + MediaStore.MediaColumns.DATE_MODIFIED + " DESC";
        Uri collection = mediaCollectionUri(cat, kind);
        Cursor c;
        if (sdk >= 30) {
            android.os.Bundle q = new android.os.Bundle();
            q.putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION, selection);
            q.putStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                    selectionArgs);
            q.putString(android.content.ContentResolver.QUERY_ARG_SQL_SORT_ORDER, sort);
            q.putInt(android.content.ContentResolver.QUERY_ARG_LIMIT, MEDIA_PAGE);
            q.putInt(android.content.ContentResolver.QUERY_ARG_OFFSET, offset);
            c = getContentResolver().query(collection, projection, q, null);
        } else {
            c = getContentResolver().query(collection, projection, selection,
                    selectionArgs, sort + " LIMIT " + MEDIA_PAGE + " OFFSET " + offset);
        }
        List<MediaEntry> out = new ArrayList<>();
        if (c == null) return out;
        try {
            int idI = c.getColumnIndex(MediaStore.MediaColumns._ID);
            int nameI = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME);
            int sizeI = c.getColumnIndex(MediaStore.MediaColumns.SIZE);
            int addedI = c.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED);
            int modifiedI = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED);
            int mimeI = c.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE);
            int dataI = c.getColumnIndex(MediaStore.MediaColumns.DATA);
            int relI = c.getColumnIndex("relative_path");
            int bucketI = c.getColumnIndex("bucket_display_name");
            int durI = c.getColumnIndex("duration");
            while (c.moveToNext()) {
                MediaEntry e = new MediaEntry();
                e.kind = kind;
                e.id = idI >= 0 ? c.getLong(idI) : 0;
                e.uri = ContentUris.withAppendedId(collection, e.id);
                e.name = nameI >= 0 ? c.getString(nameI) : null;
                if (e.name == null || e.name.isEmpty()) {
                    e.name = (kind == null ? cat.noun : kind.label) + "-" + e.id;
                }
                e.size = sizeI >= 0 && !c.isNull(sizeI) ? c.getLong(sizeI) : 0;
                long added = addedI >= 0 ? c.getLong(addedI) : 0;
                long modified = modifiedI >= 0 ? c.getLong(modifiedI) : 0;
                e.dateSec = Math.max(added, modified);
                e.durationMs = durI >= 0 && !c.isNull(durI) ? c.getLong(durI) : 0;
                e.mime = mimeI >= 0 ? c.getString(mimeI) : null;
                e.dataPath = dataI >= 0 ? c.getString(dataI) : null;
                e.relativePath = relI >= 0 ? c.getString(relI) : null;
                e.bucket = bucketI >= 0 ? c.getString(bucketI) : null;
                // The SQL pre-filter is broad; confirm recordings in memory so
                // e.g. a "recordings" folder of music videos cannot sneak in
                // via bucket alone on the fallback path.
                if (cat == MediaLibrary.Category.RECORDINGS && !allAudio
                        && !MediaLibrary.isRecording(e.relativePath, e.dataPath, e.bucket)) {
                    continue;
                }
                out.add(e);
            }
        } finally {
            c.close();
        }
        return out;
    }

    /** Loaded rows after the search box and the 全部/照片/视频 filter. */
    private List<MediaEntry> filteredMedia() {
        List<MediaEntry> shown = new ArrayList<>();
        for (MediaEntry e : mediaItems) {
            if (mediaCategory != null && mediaCategory.isVisual()
                    && !mediaFilterKind.matches(e.kind)) continue;
            if (MediaLibrary.matches(e.name, e.bucket, mediaFilter)) shown.add(e);
        }
        return shown;
    }

    private void renderMediaList() {
        if (mediaListView == null || mediaCategory == null) return;
        MediaLibrary.Category cat = mediaCategory;
        mediaListView.removeAllViews();
        if (cat.isVisual()) {
            String degraded = visualAccess().degradedNotice();
            if (degraded != null) {
                LinearLayout note = Ui.card(this);
                note.addView(Ui.text(this, degraded, 12, Theme.AMBER, Theme.body()));
                note.addView(Ui.spacer(this, 10));
                TextView upgrade = Ui.ghost(this, "补充授权");
                upgrade.setOnClickListener(x -> upgradeMediaPermission());
                note.addView(upgrade);
                mediaListView.addView(note);
                mediaListView.addView(Ui.spacer(this, 12));
            }
        }
        if (mediaNotice != null) {
            LinearLayout note = Ui.card(this);
            note.addView(Ui.text(this, mediaNotice, 12, Theme.AMBER, Theme.body()));
            mediaListView.addView(note);
            mediaListView.addView(Ui.spacer(this, 12));
        }
        if (mediaFallbackAllAudio) {
            LinearLayout note = Ui.card(this);
            note.addView(Ui.text(this,
                    "没有在系统录音目录（Recordings、MIUI/sound_recorder 等）找到录音，"
                            + "下面显示全部音频，请自行挑选录音文件。",
                    12, Theme.AMBER, Theme.body()));
            mediaListView.addView(note);
            mediaListView.addView(Ui.spacer(this, 12));
        }
        List<MediaEntry> shown = filteredMedia();
        if (shown.isEmpty()) {
            LinearLayout card = Ui.card(this);
            String msg;
            if (mediaError != null) {
                msg = "读取失败：" + mediaError;
            } else if (mediaLoading) {
                msg = "正在读取" + cat.noun + "…";
            } else if (!mediaFilter.isEmpty()) {
                msg = "没有匹配「" + mediaFilter + "」的"
                        + (cat.isVisual() ? mediaFilterKind.label : cat.noun);
            } else if (cat.isVisual() && mediaFilterKind != MediaLibrary.Filter.ALL) {
                msg = "已加载的媒体里没有" + mediaFilterKind.label
                        + "（可切回「全部」或加载更多）。";
            } else if (cat == MediaLibrary.Category.RECORDINGS) {
                msg = "没有找到系统录音。录音通常在 Recordings、MIUI/sound_recorder"
                        + " 或 Sounds/Recordings 目录；如果你的录音不在媒体库里，"
                        + "可用下方文件选择器手动添加。";
            } else {
                msg = "媒体库里没有照片与视频。可用下方文件选择器手动添加。";
            }
            card.addView(Ui.text(this, msg, 13, Theme.TEXT_DIM, Theme.body()));
            if (!mediaLoading) {
                card.addView(Ui.spacer(this, 12));
                TextView picker = Ui.ghost(this, "改用文件选择器");
                picker.setOnClickListener(x -> openPicker());
                card.addView(picker);
                if (mediaError != null) {
                    card.addView(Ui.spacer(this, 10));
                    TextView retry = Ui.ghost(this, "重试");
                    retry.setOnClickListener(x -> loadMediaPage(true));
                    card.addView(retry);
                }
            }
            mediaListView.addView(card);
            updateMediaBar();
            return;
        }
        LinearLayout card = Ui.card(this);
        int n = Math.min(shown.size(), mediaRenderLimit);
        for (int i = 0; i < n; i++) {
            card.addView(mediaRow(shown.get(i)));
            if (i < n - 1) card.addView(Ui.hairline(this, Theme.LINE_SOFT));
        }
        mediaListView.addView(card);
        if (shown.size() > n) {
            mediaListView.addView(Ui.spacer(this, 10));
            TextView more = Ui.ghost(this,
                    "显示更多（已加载 " + shown.size() + " 条，当前显示 " + n + " 条）");
            more.setOnClickListener(x -> {
                mediaRenderLimit += MEDIA_RENDER_STEP;
                renderMediaList();
            });
            mediaListView.addView(more);
        } else if (mediaHasMore) {
            mediaListView.addView(Ui.spacer(this, 10));
            TextView more = Ui.ghost(this,
                    mediaLoading ? "正在加载…" : "加载更多" + cat.noun);
            more.setOnClickListener(x -> {
                if (!mediaLoading) loadMediaPage(false);
            });
            mediaListView.addView(more);
        } else if (mediaLoading) {
            mediaListView.addView(Ui.spacer(this, 10));
            mediaListView.addView(Ui.text(this, "正在加载…", 12,
                    Theme.TEXT_MUTE, Theme.body()));
        }
        updateMediaBar();
    }

    /** Inline recording player pinned above the picker bottom bar. */
    private void showAudioBar(final MediaEntry e) {
        if (pickerAudioHost == null) return;
        pickerAudioHost.removeAllViews();
        pickerAudioBar = new AudioPreview.Bar(this);
        final String key = e.uri.toString();
        pickerAudioBar.bind(key, e.durationMs, () -> {
            if (!AudioPreview.toggle(this, key, e.uri)) toast("无法播放此录音");
            pickerAudioBar.refresh(e.durationMs);
        });
        LinearLayout wrap = Ui.column(this);
        wrap.setBackground(Theme.roundStroke(this, Theme.BG_ELEV, 14, Theme.LINE, 1));
        int pad = Theme.dp(this, 10);
        wrap.setPadding(pad, pad, pad, pad);
        TextView t = Ui.text(this, "♪ " + e.name, 12, Theme.TEXT, Theme.body());
        t.setMaxLines(1);
        t.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        wrap.addView(t);
        wrap.addView(Ui.spacer(this, 4));
        wrap.addView(pickerAudioBar.view);
        pickerAudioHost.addView(wrap);
        pickerAudioHost.setVisibility(View.VISIBLE);
        AudioPreview.setListener((k, playing, pos, dur) -> ui.post(() -> {
            if (pickerAudioBar != null) pickerAudioBar.refresh(e.durationMs);
            if (previewAudioBar != null) previewAudioBar.refresh(0);
        }));
    }

    private static boolean isAudioName(String name) {
        if (name == null) return false;
        String n = name.toLowerCase();
        return n.endsWith(".mp3") || n.endsWith(".m4a") || n.endsWith(".aac")
                || n.endsWith(".amr") || n.endsWith(".ogg") || n.endsWith(".wav")
                || n.endsWith(".flac") || n.endsWith(".opus");
    }

    private View mediaRow(final MediaEntry e) {
        LinearLayout r = Ui.row(this);
        r.setPadding(0, Theme.dp(this, 8), 0, Theme.dp(this, 8));
        final String key = e.uri.toString();
        final boolean[] on = {mediaSelected.containsKey(key)};
        final TextView box = Ui.text(this, on[0] ? "☑" : "☐", 20,
                on[0] ? Theme.ACCENT_DEEP : Theme.TEXT_MUTE, Theme.body());
        box.setPadding(Theme.dp(this, 4), Theme.dp(this, 6),
                Theme.dp(this, 10), Theme.dp(this, 6));
        r.addView(box);
        if (mediaCategory.hasThumbnail()) {
            int size = Theme.dp(this, 52);
            FrameLayout thumb = new FrameLayout(this);
            thumb.setLayoutParams(new LinearLayout.LayoutParams(size, size));
            ImageView iv = new ImageView(this);
            iv.setLayoutParams(new FrameLayout.LayoutParams(size, size));
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setBackground(Theme.round(this, Theme.SURFACE_HI, 8));
            iv.setTag(key);
            Bitmap cached = thumbCache.get(key);
            if (cached != null) iv.setImageBitmap(cached);
            else loadThumb(iv, e);
            thumb.addView(iv);
            if (e.isVideo()) {
                TextView badge = Ui.text(this,
                        "▶ " + MediaLibrary.formatDuration(e.durationMs),
                        9, 0xFFFFFFFF, Theme.mono());
                badge.setPadding(Theme.dp(this, 5), Theme.dp(this, 2),
                        Theme.dp(this, 5), Theme.dp(this, 2));
                badge.setBackground(Theme.round(this, 0xB3191817, 6));
                FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                blp.gravity = Gravity.BOTTOM | Gravity.END;
                blp.setMargins(0, 0, Theme.dp(this, 3), Theme.dp(this, 3));
                thumb.addView(badge, blp);
            }
            // Thumbnail tap = full preview; row tap = select. Distinct.
            thumb.setClickable(true);
            thumb.setContentDescription("预览 " + e.name);
            thumb.setOnClickListener(x -> openPreview(e));
            r.addView(thumb);
            r.addView(Ui.hspacer(this, 12));
        } else {
            TextView glyph = Ui.text(this,
                    AudioPreview.isPlaying(key) ? "⏸" : "▶", 20,
                    Theme.ACCENT_DEEP, Theme.body());
            glyph.setGravity(Gravity.CENTER);
            int size = Theme.dp(this, 52);
            glyph.setLayoutParams(new LinearLayout.LayoutParams(size, size));
            glyph.setBackground(Theme.round(this, Theme.PASTEL_PEACH, 8));
            glyph.setClickable(true);
            glyph.setContentDescription("播放预览 " + e.name);
            glyph.setOnClickListener(x -> {
                if (!AudioPreview.toggle(this, key, e.uri)) {
                    toast("无法播放此录音");
                }
                glyph.setText(AudioPreview.isPlaying(key) ? "⏸" : "▶");
                showAudioBar(e);
            });
            r.addView(glyph);
            r.addView(Ui.hspacer(this, 12));
        }
        LinearLayout col = Ui.column(this);
        TextView name = Ui.text(this, e.name, 14, Theme.TEXT, Theme.body());
        name.setMaxLines(1);
        name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        col.addView(name);
        StringBuilder meta = new StringBuilder();
        if (e.dateSec > 0) {
            meta.append(new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                    .format(new Date(e.dateSec * 1000L)));
        }
        if (meta.length() > 0) meta.append(" · ");
        meta.append(Fmt.bytes(e.size));
        if (e.isVideo()) {
            meta.append(" · ▶ ").append(MediaLibrary.formatDuration(e.durationMs));
        } else if (mediaCategory == MediaLibrary.Category.RECORDINGS) {
            meta.append(" · ").append(MediaLibrary.formatDuration(e.durationMs));
        }
        String where = e.relativePath != null && !e.relativePath.isEmpty()
                ? e.relativePath : e.bucket;
        if (where != null && !where.isEmpty()) meta.append(" · ").append(where);
        TextView metaView = Ui.mono(this, meta.toString(), 11, Theme.TEXT_MUTE);
        metaView.setMaxLines(1);
        metaView.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        col.addView(metaView);
        r.addView(col, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (true) {
            TextView preview = Ui.ghost(this, "预览");
            preview.setTextSize(12);
            preview.setPadding(Theme.dp(this, 10), Theme.dp(this, 8),
                    Theme.dp(this, 10), Theme.dp(this, 8));
            preview.setOnClickListener(x -> openPreview(e));
            r.addView(Ui.hspacer(this, 8));
            r.addView(preview);
        }
        r.setClickable(true);
        r.setOnClickListener(x -> {
            if (mediaSelected.remove(key) == null) mediaSelected.put(key, e);
            boolean now = mediaSelected.containsKey(key);
            box.setText(now ? "☑" : "☐");
            box.setTextColor(now ? Theme.ACCENT_DEEP : Theme.TEXT_MUTE);
            updateMediaBar();
        });
        return r;
    }

    /** Async thumbnail with an in-memory cache; stale rows never get painted. */
    private void loadThumb(final ImageView iv, final MediaEntry e) {
        final String key = e.uri.toString();
        final MediaLibrary.Kind kind = e.kind;
        thumbPool.execute(new Runnable() {
            @Override public void run() {
                Bitmap bmp = null;
                try {
                    if (Build.VERSION.SDK_INT >= 29) {
                        bmp = getContentResolver().loadThumbnail(
                                e.uri, new Size(160, 160), null);
                    } else if (kind == MediaLibrary.Kind.PHOTO) {
                        bmp = MediaStore.Images.Thumbnails.getThumbnail(
                                getContentResolver(), e.id,
                                MediaStore.Images.Thumbnails.MINI_KIND, null);
                    } else if (kind == MediaLibrary.Kind.VIDEO) {
                        bmp = MediaStore.Video.Thumbnails.getThumbnail(
                                getContentResolver(), e.id,
                                MediaStore.Video.Thumbnails.MINI_KIND, null);
                    }
                } catch (Exception ignored) {
                    bmp = null;
                }
                if (bmp == null) return;
                thumbCache.put(key, bmp);
                final Bitmap fBmp = bmp;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (key.equals(iv.getTag())) iv.setImageBitmap(fBmp);
                    }
                });
            }
        });
    }

    private void buildMediaBar() {
        LinearLayout bar = Ui.row(this);
        bar.setBackground(Theme.roundStroke(this, Theme.SURFACE_HI, 0, Theme.LINE, 1));
        int p = Theme.dp(this, 14);
        bar.setPadding(p, p, p, p);
        mediaBarText = Ui.text(this, "", 13, Theme.TEXT_DIM, Theme.body());
        bar.addView(mediaBarText, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bar.addView(Ui.hspacer(this, 8));
        TextView all = Ui.ghost(this, "全选");
        all.setOnClickListener(x -> {
            for (MediaEntry e : filteredMedia()) mediaSelected.put(e.uri.toString(), e);
            renderMediaList();
        });
        bar.addView(all);
        bar.addView(Ui.hspacer(this, 8));
        TextView clearSel = Ui.ghost(this, "清空");
        clearSel.setOnClickListener(x -> {
            mediaSelected.clear();
            renderMediaList();
        });
        bar.addView(clearSel);
        bar.addView(Ui.hspacer(this, 8));
        TextView add = Ui.button(this, "添加到待发送", Theme.ACCENT, 0xFFFFFFFF);
        add.setTextSize(15);
        int ph = Theme.dp(this, 18), pv = Theme.dp(this, 12);
        add.setPadding(ph, pv, ph, pv);
        add.setOnClickListener(x -> addSelectedMedia());
        Ui.press(add);
        bar.addView(add);
        LinearLayout bottom = Ui.column(this);
        pickerAudioHost = Ui.column(this);
        pickerAudioHost.setVisibility(View.GONE);
        int hp = Theme.dp(this, 14);
        pickerAudioHost.setPadding(hp, Theme.dp(this, 8), hp, 0);
        bottom.addView(pickerAudioHost);
        bottom.addView(bar);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM;
        root.addView(bottom, lp);
        // Reuse the overlay-bar slot so clear() removes it on navigation.
        rootBrowserBar = bottom;
        updateMediaBar();
    }

    private void updateMediaBar() {
        if (mediaBarText == null) return;
        long total = 0;
        for (MediaEntry e : mediaSelected.values()) total += e.size;
        mediaBarText.setText("已选 " + mediaSelected.size() + " 个 · " + Fmt.bytes(total));
    }

    private void addSelectedMedia() {
        if (mediaSelected.isEmpty()) {
            toast("先勾选要发送的" + mediaCategory.noun);
            return;
        }
        int added = 0;
        int dup = 0;
        for (MediaEntry e : new ArrayList<>(mediaSelected.values())) {
            if (mediaAlreadyPicked(e)) {
                dup++;
                continue;
            }
            picked.add(mediaSource(e));
            added++;
        }
        mediaSelected.clear();
        AppLog.i("media", "添加媒体到待发送 " + mediaCategory.label
                + " 新增 " + added + " 重复跳过 " + dup);
        toast("已添加 " + added + " 项" + mediaCategory.noun
                + (dup > 0 ? "，跳过已在列表中的 " + dup + " 个" : ""));
        showSend();
    }

    private boolean mediaAlreadyPicked(MediaEntry e) {
        for (Source src : picked) {
            if (src instanceof Source.FromUri
                    && e.uri.equals(((Source.FromUri) src).uri())) return true;
            if (src instanceof Source.FromFile && e.dataPath != null
                    && e.dataPath.equals(((Source.FromFile) src).file().getAbsolutePath())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Readable real file -> sendfile fast path; otherwise the content Uri
     * source (ParcelFileDescriptor channel, stream-range fallback in the
     * engine), so scoped-storage items still transfer correctly.
     */
    private Source mediaSource(MediaEntry e) {
        if (e.dataPath != null) {
            File f = new File(e.dataPath);
            if (f.isFile() && f.canRead() && f.length() > 0
                    && (e.size <= 0 || f.length() == e.size)) {
                String display = e.relativePath != null && !e.relativePath.isEmpty()
                        ? e.relativePath + e.name : e.name;
                return new Source.FromFile(f, display, e.name);
            }
        }
        long mtime = e.dateSec > 0 ? e.dateSec * 1000L : 0;
        return new Source.FromUri(getContentResolver(), e.uri, e.name, e.size, e.name, mtime);
    }


    // ------------------------------------------------------- Media preview

    /**
     * Full-screen preview over the picker (photos/videos only; recordings
     * have no preview). Navigation is limited to the currently loaded,
     * filtered list. Selecting here syncs back to the list on close.
     */
    private void openPreview(MediaEntry entry) {
        closePreview(false);
        previewList = filteredMedia();
        int index = -1;
        for (int i = 0; i < previewList.size(); i++) {
            if (previewList.get(i).uri.equals(entry.uri)) {
                index = i;
                break;
            }
        }
        if (index < 0) {
            previewList = new ArrayList<>();
            previewList.add(entry);
            index = 0;
        }
        buildPreviewView();
        showPreviewAt(index);
    }

    private TextView previewChip(String label) {
        TextView t = Ui.text(this, label, 14, Theme.DARK_TEXT, Theme.body());
        t.setGravity(Gravity.CENTER);
        t.setPadding(Theme.dp(this, 14), Theme.dp(this, 10),
                Theme.dp(this, 14), Theme.dp(this, 10));
        t.setBackground(Theme.roundStroke(this, Theme.DARK_SURFACE, 12,
                Theme.DARK_LINE, 1));
        t.setClickable(true);
        return t;
    }

    private void buildPreviewView() {
        LinearLayout v = Ui.column(this);
        v.setBackgroundColor(Theme.DARK_BG);
        int pad = Theme.dp(this, 16);
        v.setPadding(pad, Theme.dp(this, 14), pad, Theme.dp(this, 16));

        LinearLayout top = Ui.row(this);
        TextView back = previewChip("← 返回");
        back.setOnClickListener(x -> closePreview());
        top.addView(back);
        top.addView(Ui.hspacer(this, 12));
        previewCounter = Ui.mono(this, "", 13, Theme.DARK_DIM);
        top.addView(previewCounter);
        top.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        previewSelectBtn = previewChip("☐ 勾选");
        previewSelectBtn.setOnClickListener(x -> togglePreviewSelect());
        top.addView(previewSelectBtn);
        v.addView(top);
        v.addView(Ui.spacer(this, 12));

        FrameLayout stage = new FrameLayout(this);
        previewImage = new ZoomImageView(this);
        previewImage.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        previewImage.setOnSwipe(new ZoomImageView.OnSwipe() {
            @Override public void onSwipe(float dx, float dy) {
                swipePreview(dx, dy);
            }
        });
        stage.addView(previewImage);
        previewVideo = new VideoView(this);
        FrameLayout.LayoutParams vlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT);
        vlp.gravity = Gravity.CENTER;
        previewVideo.setLayoutParams(vlp);
        previewVideo.setVisibility(View.GONE);
        final float[] videoDown = new float[2];
        previewVideo.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View view, android.view.MotionEvent e) {
                if (e.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) {
                    videoDown[0] = e.getX();
                    videoDown[1] = e.getY();
                } else if (e.getActionMasked() == android.view.MotionEvent.ACTION_UP) {
                    float dx = e.getX() - videoDown[0];
                    float dy = e.getY() - videoDown[1];
                    if (Math.abs(dx) > Theme.dp(MainActivity.this, 64)) {
                        swipePreview(dx, dy);
                    } else if (Math.abs(dx) < Theme.dp(MainActivity.this, 12)
                            && Math.abs(dy) < Theme.dp(MainActivity.this, 12)) {
                        togglePreviewPlay();
                    }
                }
                return true;
            }
        });
        previewVideo.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
            @Override public void onPrepared(MediaPlayer mp) {
                if (previewView == null) return;
                previewStatus.setVisibility(View.GONE);
                previewVideo.start();
                updatePreviewPlayBtn();
                ui.removeCallbacks(previewTick);
                ui.post(previewTick);
            }
        });
        previewVideo.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override public void onCompletion(MediaPlayer mp) {
                updatePreviewPlayBtn();
                updatePreviewProgress();
            }
        });
        previewVideo.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override public boolean onError(MediaPlayer mp, int what, int extra) {
                if (previewStatus != null) {
                    previewStatus.setText("无法播放此视频（格式可能不受支持），仍可勾选发送。");
                    previewStatus.setVisibility(View.VISIBLE);
                }
                updatePreviewPlayBtn();
                return true;
            }
        });
        stage.addView(previewVideo);
        previewStatus = Ui.text(this, "", 13, Theme.DARK_DIM, Theme.body());
        previewStatus.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.gravity = Gravity.CENTER;
        previewStatus.setLayoutParams(slp);
        stage.addView(previewStatus);
        previewPrevBtn = previewChip("‹");
        previewPrevBtn.setTextSize(22);
        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.gravity = Gravity.CENTER_VERTICAL | Gravity.START;
        previewPrevBtn.setLayoutParams(plp);
        previewPrevBtn.setOnClickListener(x ->
                showPreviewAt(MediaLibrary.previewPrev(previewIndex, previewList.size())));
        stage.addView(previewPrevBtn);
        previewNextBtn = previewChip("›");
        previewNextBtn.setTextSize(22);
        FrameLayout.LayoutParams nlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.gravity = Gravity.CENTER_VERTICAL | Gravity.END;
        previewNextBtn.setLayoutParams(nlp);
        previewNextBtn.setOnClickListener(x ->
                showPreviewAt(MediaLibrary.previewNext(previewIndex, previewList.size())));
        stage.addView(previewNextBtn);
        v.addView(stage, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        v.addView(Ui.spacer(this, 12));

        previewVideoControls = Ui.row(this);
        previewPlayBtn = previewChip("▶ 播放");
        previewPlayBtn.setOnClickListener(x -> togglePreviewPlay());
        previewVideoControls.addView(previewPlayBtn);
        previewVideoControls.addView(Ui.hspacer(this, 10));
        previewSeek = new SeekBar(this);
        previewSeek.setMax(1000);
        previewSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress,
                                                    boolean fromUser) {
                if (fromUser && previewVideo != null) {
                    int dur = previewVideo.getDuration();
                    if (dur > 0) {
                        previewTime.setText(previewClock(progress * (long) dur / 1000)
                                + " / " + previewClock(dur));
                    }
                }
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {
                previewScrubbing = true;
            }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                previewScrubbing = false;
                if (previewVideo != null) {
                    int dur = previewVideo.getDuration();
                    if (dur > 0) {
                        previewVideo.seekTo((int) (bar.getProgress() * (long) dur / 1000));
                    }
                }
                updatePreviewProgress();
            }
        });
        previewVideoControls.addView(previewSeek, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        previewVideoControls.addView(Ui.hspacer(this, 10));
        previewTime = Ui.mono(this, "0:00 / --:--", 12, Theme.DARK_DIM);
        previewVideoControls.addView(previewTime);
        previewVideoControls.setVisibility(View.GONE);
        v.addView(previewVideoControls);
        previewAudioBar = new AudioPreview.Bar(this);
        previewAudioBar.view.setVisibility(View.GONE);
        v.addView(previewAudioBar.view);
        v.addView(Ui.spacer(this, 10));

        previewTitle = Ui.text(this, "", 15, Theme.DARK_TEXT, Theme.body());
        previewTitle.setMaxLines(1);
        previewTitle.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        v.addView(previewTitle);
        v.addView(Ui.spacer(this, 4));
        previewMeta = Ui.mono(this, "", 11, Theme.DARK_DIM);
        previewMeta.setMaxLines(2);
        v.addView(previewMeta);

        previewView = v;
        root.addView(v, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private String previewClock(long ms) {
        return ms <= 0 ? "0:00" : MediaLibrary.formatDuration(ms);
    }

    private void swipePreview(float dx, float dy) {
        int target = MediaLibrary.previewIndexForSwipe(previewIndex,
                previewList.size(), dx, dy, Theme.dp(this, 64));
        if (target >= 0 && target != previewIndex) showPreviewAt(target);
    }

    private void showPreviewAt(int index) {
        int clamped = MediaLibrary.clampPreviewIndex(index, previewList.size());
        if (clamped < 0 || previewView == null) return;
        previewIndex = clamped;
        final MediaEntry e = previewList.get(clamped);
        final int gen = ++previewGen;
        releasePreviewMedia();
        previewCounter.setText((clamped + 1) + " / " + previewList.size());
        previewPrevBtn.setAlpha(clamped > 0 ? 1f : 0.35f);
        previewNextBtn.setAlpha(clamped < previewList.size() - 1 ? 1f : 0.35f);
        previewTitle.setText(e.name);
        StringBuilder meta = new StringBuilder();
        meta.append(e.kind == null ? "" : e.kind.label);
        meta.append(" · ").append(Fmt.bytes(e.size));
        if (e.dateSec > 0) {
            meta.append(" · ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm",
                    Locale.US).format(new Date(e.dateSec * 1000L)));
        }
        if (e.isVideo()) {
            meta.append(" · ▶ ").append(MediaLibrary.formatDuration(e.durationMs));
        }
        String where = e.relativePath != null && !e.relativePath.isEmpty()
                ? e.relativePath : e.bucket;
        if (where != null && !where.isEmpty()) meta.append(" · ").append(where);
        previewMeta.setText(meta.toString());
        updatePreviewSelectBtn();
        AudioPreview.stop();
        if (e.kind == null) {
            // Recording preview: big glyph + inline player.
            previewImage.setVisibility(View.GONE);
            previewVideo.setVisibility(View.GONE);
            previewVideoControls.setVisibility(View.GONE);
            previewStatus.setText("♪ 录音预览");
            previewStatus.setTextSize(28);
            previewStatus.setVisibility(View.VISIBLE);
            previewAudioBar.view.setVisibility(View.VISIBLE);
            final String key = e.uri.toString();
            previewAudioBar.bind(key, e.durationMs, () -> {
                if (!AudioPreview.toggle(this, key, e.uri)) {
                    toast("无法播放此录音");
                }
                previewAudioBar.refresh(e.durationMs);
            });
            AudioPreview.setListener((k, playing, pos, dur) -> ui.post(() -> {
                if (previewAudioBar != null) previewAudioBar.refresh(e.durationMs);
                if (pickerAudioBar != null) pickerAudioBar.refresh(0);
            }));
        } else if (e.isVideo()) {
            previewAudioBar.view.setVisibility(View.GONE);
            previewStatus.setTextSize(13);
            previewImage.setVisibility(View.GONE);
            previewVideo.setVisibility(View.VISIBLE);
            previewVideoControls.setVisibility(View.VISIBLE);
            previewSeek.setProgress(0);
            previewTime.setText("0:00 / " + previewClock(e.durationMs));
            previewStatus.setText("正在加载视频…");
            previewStatus.setVisibility(View.VISIBLE);
            updatePreviewPlayBtn();
            try {
                previewVideo.setVideoURI(e.uri);
            } catch (Exception ex) {
                previewStatus.setText("无法播放此视频，仍可勾选发送。");
            }
        } else {
            previewAudioBar.view.setVisibility(View.GONE);
            previewStatus.setTextSize(13);
            previewVideo.setVisibility(View.GONE);
            previewVideoControls.setVisibility(View.GONE);
            previewImage.setVisibility(View.VISIBLE);
            previewImage.setBitmap(null);
            previewStatus.setText("正在加载照片…");
            previewStatus.setVisibility(View.VISIBLE);
            new Thread(new Runnable() {
                @Override public void run() {
                    Bitmap bmp = null;
                    String error = null;
                    try {
                        bmp = decodePreviewBitmap(e);
                    } catch (Exception ex) {
                        error = ex.getMessage();
                    }
                    final Bitmap fBmp = bmp;
                    final String fError = error;
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (gen != previewGen || previewView == null) {
                                if (fBmp != null) fBmp.recycle();
                                return;
                            }
                            if (fBmp != null) {
                                Bitmap old = previewBitmap;
                                previewBitmap = fBmp;
                                previewImage.setBitmap(fBmp);
                                if (old != null && old != fBmp) old.recycle();
                                previewStatus.setVisibility(View.GONE);
                            } else {
                                previewStatus.setText("无法解码此照片"
                                        + (fError == null ? "" : "：" + fError)
                                        + "，仍可勾选发送。");
                                previewStatus.setVisibility(View.VISIBLE);
                            }
                        }
                    });
                }
            }, "media-preview").start();
        }
    }

    /**
     * Decodes a photo sampled to screen size on a background thread, so a
     * 100MP original never lands in memory at full resolution. Retries
     * with a larger sample on OOM; applies EXIF rotation when available.
     */
    private Bitmap decodePreviewBitmap(MediaEntry e) throws Exception {
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        int reqW = Math.max(dm.widthPixels, dm.heightPixels);
        int reqH = reqW;
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        InputStream in = getContentResolver().openInputStream(e.uri);
        if (in == null) throw new Exception("无法打开文件");
        try {
            BitmapFactory.decodeStream(in, null, bounds);
        } finally {
            in.close();
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw new Exception("不是可解码的图片");
        }
        int sample = MediaLibrary.sampleSizeFor(
                bounds.outWidth, bounds.outHeight, reqW, reqH);
        Bitmap bmp = null;
        for (int attempt = 0; attempt < 3 && bmp == null; attempt++) {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            InputStream stream = getContentResolver().openInputStream(e.uri);
            if (stream == null) throw new Exception("无法打开文件");
            try {
                bmp = BitmapFactory.decodeStream(stream, null, opts);
            } catch (OutOfMemoryError oom) {
                bmp = null;
            } finally {
                stream.close();
            }
            sample *= 2;
        }
        if (bmp == null) throw new Exception("内存不足");
        int rotation = previewExifRotation(e);
        if (rotation != 0) {
            Matrix m = new Matrix();
            m.postRotate(rotation);
            Bitmap rotated = Bitmap.createBitmap(
                    bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
            if (rotated != bmp) {
                bmp.recycle();
                bmp = rotated;
            }
        }
        return bmp;
    }

    private int previewExifRotation(MediaEntry e) {
        try {
            ExifInterface exif = null;
            if (e.dataPath != null && new File(e.dataPath).canRead()) {
                exif = new ExifInterface(e.dataPath);
            } else if (Build.VERSION.SDK_INT >= 24) {
                InputStream in = getContentResolver().openInputStream(e.uri);
                if (in == null) return 0;
                try {
                    exif = new ExifInterface(in);
                } finally {
                    in.close();
                }
            }
            if (exif == null) return 0;
            int orientation = exif.getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            switch (orientation) {
                case ExifInterface.ORIENTATION_ROTATE_90: return 90;
                case ExifInterface.ORIENTATION_ROTATE_180: return 180;
                case ExifInterface.ORIENTATION_ROTATE_270: return 270;
                default: return 0;
            }
        } catch (Exception ignored) {
            return 0;
        }
    }

    private void togglePreviewSelect() {
        if (previewIndex < 0 || previewIndex >= previewList.size()) return;
        MediaEntry e = previewList.get(previewIndex);
        String key = e.uri.toString();
        if (mediaSelected.remove(key) == null) mediaSelected.put(key, e);
        updatePreviewSelectBtn();
        updateMediaBar();
    }

    private void updatePreviewSelectBtn() {
        if (previewSelectBtn == null || previewIndex < 0
                || previewIndex >= previewList.size()) return;
        boolean on = mediaSelected.containsKey(
                previewList.get(previewIndex).uri.toString());
        previewSelectBtn.setText(on ? "☑ 已选" : "☐ 勾选");
        previewSelectBtn.setTextColor(on ? Theme.NEON : Theme.DARK_TEXT);
    }

    private void togglePreviewPlay() {
        if (previewVideo == null) return;
        if (previewVideo.isPlaying()) previewVideo.pause();
        else previewVideo.start();
        updatePreviewPlayBtn();
        ui.removeCallbacks(previewTick);
        ui.post(previewTick);
    }

    private void updatePreviewPlayBtn() {
        if (previewPlayBtn == null) return;
        boolean playing = previewVideo != null && previewVideo.isPlaying();
        previewPlayBtn.setText(playing ? "❚❚ 暂停" : "▶ 播放");
    }

    private void updatePreviewProgress() {
        if (previewVideo == null || previewSeek == null || previewScrubbing) return;
        int dur = previewVideo.getDuration();
        int pos = previewVideo.getCurrentPosition();
        if (dur > 0) {
            previewSeek.setProgress((int) (pos * 1000L / dur));
            previewTime.setText(previewClock(pos) + " / " + previewClock(dur));
        }
    }

    /** Stops video playback and frees the decoded photo, keeping the shell. */
    private void releasePreviewMedia() {
        ui.removeCallbacks(previewTick);
        if (previewVideo != null) {
            try {
                previewVideo.stopPlayback();
            } catch (Exception ignored) { }
        }
        if (previewImage != null) previewImage.setBitmap(null);
        if (previewBitmap != null) {
            previewBitmap.recycle();
            previewBitmap = null;
        }
    }

    private void closePreview() {
        closePreview(true);
    }

    private void closePreview(boolean syncList) {
        previewGen++;
        releasePreviewMedia();
        if (previewView != null && root != null) root.removeView(previewView);
        previewView = null;
        previewImage = null;
        previewVideo = null;
        previewTitle = null;
        previewMeta = null;
        previewCounter = null;
        previewSelectBtn = null;
        previewPrevBtn = null;
        previewNextBtn = null;
        previewStatus = null;
        previewVideoControls = null;
        previewPlayBtn = null;
        previewSeek = null;
        previewTime = null;
        previewList = new ArrayList<>();
        previewIndex = -1;
        if (syncList && mediaListView != null && "media".equals(screen)) {
            renderMediaList();
        }
    }

    // ----------------------------------------------------------- App picker

    /**
     * Custom app picker for one-tap app transfer: choose installed apps,
     * enumerate APK(s) + data directories as ShareBridgeApp/<pkg>/ sources
     * (zero staging, scope gated by send privilege mode), then send through
     * the normal share flow. Receiver installs, then restores.
     */
    private void showAppPicker() {
        appFilter = "";
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header(pickerReturnScene
                        ? "Scene 测试 · 一键传输应用" : "发送 · 一键传输应用",
                () -> {
                    if (pickerReturnScene) {
                        pickerReturnScene = false;
                        showSceneTest();
                    } else showSend();
                }));
        v.addView(Ui.spacer(this, 18));
        v.addView(Ui.eyebrow(this, "APPS — FULL DATA"));
        v.addView(Ui.spacer(this, 10));
        v.addView(Ui.text(this, "选择应用", 26, Theme.TEXT, Theme.display()));
        v.addView(Ui.spacer(this, 6));
        v.addView(Ui.text(this,
                "当前发送权限（" + sendMode.label
                        + (sendMode == PrivilegeMode.ADB ? " · " + adbSource.label : "")
                        + "）包含：" + PrivilegeMode.appTransferScope(levelFor(sendMode))
                        + "。只枚举元数据，传输时直读原文件，不占发送端空间；"
                        + "接收端会先安装再按其权限恢复数据。",
                12, Theme.TEXT_DIM, Theme.body()));
        v.addView(Ui.spacer(this, 14));

        final java.util.concurrent.atomic.AtomicBoolean showSys =
                new java.util.concurrent.atomic.AtomicBoolean(appShowSystem);
        v.addView(compactToggle("显示系统应用", showSys, new Runnable() {
            @Override public void run() {
                appShowSystem = showSys.get();
                renderAppList(null);
            }
        }));
        v.addView(Ui.spacer(this, 8));
        v.addView(compactToggle("包含缓存（cache / code_cache）", appIncludeCache, null));
        if (sendMode != PrivilegeMode.NORMAL) {
            v.addView(Ui.spacer(this, 8));
            v.addView(compactToggle("添加前停止应用（保证数据库一致，会关闭所选应用）",
                    appForceStop, null));
        }
        v.addView(Ui.spacer(this, 14));

        final EditText filterBox = new EditText(this);
        filterBox.setHint("按应用名或包名搜索");
        filterBox.setHintTextColor(Theme.TEXT_MUTE);
        filterBox.setTextColor(Theme.TEXT);
        filterBox.setTextSize(14);
        filterBox.setSingleLine(true);
        filterBox.setBackground(Theme.roundStroke(this, Theme.BG_ELEV, 12, Theme.LINE, 1));
        int fpad = Theme.dp(this, 12);
        filterBox.setPadding(fpad, fpad, fpad, fpad);
        filterBox.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                appFilter = s.toString().trim().toLowerCase(Locale.US);
                renderAppList(null);
            }
            @Override public void afterTextChanged(android.text.Editable s) { }
        });
        v.addView(filterBox);
        v.addView(Ui.spacer(this, 12));

        appListView = Ui.column(this);
        v.addView(appListView);
        v.addView(Ui.spacer(this, 96));

        swap(v);
        buildAppPickerBar();
        if (appsLoaded) {
            renderAppList(null);
        } else {
            renderAppList("正在读取已安装应用…");
            loadApps();
        }
    }

    /** Compact pill switch row (same visual language as toggleRow, denser). */
    private View compactToggle(final String title,
                               final java.util.concurrent.atomic.AtomicBoolean holder,
                               final Runnable onChanged) {
        LinearLayout row = Ui.row(this);
        row.setBackground(Theme.card(this));
        int p = Theme.dp(this, 14);
        row.setPadding(p, Theme.dp(this, 10), p, Theme.dp(this, 10));
        TextView t = Ui.text(this, title, 13, Theme.TEXT, Theme.body());
        row.addView(t, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final TextView track = new TextView(this);
        track.setLayoutParams(new LinearLayout.LayoutParams(Theme.dp(this, 48), Theme.dp(this, 28)));
        track.setClickable(true);
        final Runnable paint = new Runnable() {
            @Override public void run() {
                boolean on = holder.get();
                GradientDrawable d = Theme.round(MainActivity.this,
                        on ? Theme.INK : Theme.SURFACE_HI, 100);
                d.setStroke(Theme.dp(MainActivity.this, 1), on ? Theme.INK : Theme.LINE);
                track.setBackground(d);
                track.setText(on ? "●" : "○");
                track.setTextColor(on ? Theme.ON_INK : Theme.TEXT_MUTE);
                track.setTextSize(11);
                track.setGravity(Gravity.CENTER);
            }
        };
        paint.run();
        track.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                holder.set(!holder.get());
                paint.run();
                if (onChanged != null) onChanged.run();
            }
        });
        row.addView(track);
        return row;
    }

    private void buildAppPickerBar() {
        LinearLayout bar = Ui.row(this);
        bar.setBackground(Theme.roundStroke(this, Theme.SURFACE_HI, 0, Theme.LINE, 1));
        int p = Theme.dp(this, 14);
        bar.setPadding(p, p, p, p);
        appBarText = Ui.text(this, "", 13, Theme.TEXT_DIM, Theme.body());
        bar.addView(appBarText, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bar.addView(Ui.hspacer(this, 10));
        TextView clearSel = Ui.ghost(this, "清空选择");
        clearSel.setOnClickListener(x -> {
            appSelected.clear();
            renderAppList(null);
            updateAppBar();
        });
        bar.addView(clearSel);
        bar.addView(Ui.hspacer(this, 10));
        TextView pack = Ui.button(this, "添加到待发送", Theme.ACCENT, 0xFFFFFFFF);
        pack.setTextSize(15);
        int ph = Theme.dp(this, 18), pv = Theme.dp(this, 12);
        pack.setPadding(ph, pv, ph, pv);
        pack.setOnClickListener(x -> packSelectedApps());
        Ui.press(pack);
        bar.addView(pack);
        LinearLayout bottom = Ui.column(this);
        pickerAudioHost = Ui.column(this);
        pickerAudioHost.setVisibility(View.GONE);
        int hp = Theme.dp(this, 14);
        pickerAudioHost.setPadding(hp, Theme.dp(this, 8), hp, 0);
        bottom.addView(pickerAudioHost);
        bottom.addView(bar);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM;
        root.addView(bottom, lp);
        // Reuse the overlay-bar slot so clear() removes it on navigation.
        rootBrowserBar = bottom;
        updateAppBar();
    }

    private void updateAppBar() {
        if (appBarText != null) appBarText.setText("已选 " + appSelected.size() + " 个应用");
    }

    private void loadApps() {
        new Thread(new Runnable() {
            @Override public void run() {
                final List<AppEntry> loaded = new ArrayList<>();
                try {
                    PackageManager pm = getPackageManager();
                    List<PackageInfo> pkgs = pm.getInstalledPackages(0);
                    for (PackageInfo pi : pkgs) {
                        if (pi.applicationInfo == null) continue;
                        if (getPackageName().equals(pi.packageName)) continue;
                        AppEntry e = new AppEntry();
                        e.pkg = pi.packageName;
                        CharSequence label = pi.applicationInfo.loadLabel(pm);
                        e.label = label == null ? pi.packageName : label.toString();
                        e.versionName = pi.versionName == null ? "" : pi.versionName;
                        e.versionCode = Build.VERSION.SDK_INT >= 28
                                ? pi.getLongVersionCode() : pi.versionCode;
                        e.system = (pi.applicationInfo.flags
                                & ApplicationInfo.FLAG_SYSTEM) != 0;
                        e.sourceDir = pi.applicationInfo.sourceDir;
                        e.splitDirs = pi.applicationInfo.splitSourceDirs;
                        try {
                            e.icon = pi.applicationInfo.loadIcon(pm);
                        } catch (Exception ignored) {
                            e.icon = null;
                        }
                        loaded.add(e);
                    }
                    java.util.Collections.sort(loaded, new java.util.Comparator<AppEntry>() {
                        @Override public int compare(AppEntry a, AppEntry b) {
                            int c = a.label.compareToIgnoreCase(b.label);
                            return c != 0 ? c : a.pkg.compareToIgnoreCase(b.pkg);
                        }
                    });
                } catch (Exception ignored) {
                }
                ui.post(new Runnable() {
                    @Override public void run() {
                        allApps = loaded;
                        appsLoaded = true;
                        if (appListView != null) renderAppList(null);
                    }
                });
            }
        }, "load-apps").start();
    }

    private void renderAppList(String status) {
        if (appListView == null) return;
        appListView.removeAllViews();
        if (status != null) {
            LinearLayout card = Ui.card(this);
            card.addView(Ui.text(this, status, 13, Theme.TEXT_DIM, Theme.body()));
            appListView.addView(card);
            return;
        }
        List<AppEntry> shown = new ArrayList<>();
        for (AppEntry e : allApps) {
            if (e.system && !appShowSystem && !appSelected.contains(e.pkg)) continue;
            if (!appFilter.isEmpty()
                    && !e.label.toLowerCase(Locale.US).contains(appFilter)
                    && !e.pkg.toLowerCase(Locale.US).contains(appFilter)) continue;
            shown.add(e);
        }
        if (shown.isEmpty()) {
            LinearLayout card = Ui.card(this);
            card.addView(Ui.text(this, allApps.isEmpty()
                            ? "没有读到已安装应用"
                            : "没有匹配的应用（系统应用默认隐藏，可打开上方开关）",
                    13, Theme.TEXT_MUTE, Theme.body()));
            appListView.addView(card);
            return;
        }
        final int cap = 300;
        LinearLayout card = Ui.card(this);
        int n = Math.min(shown.size(), cap);
        for (int i = 0; i < n; i++) {
            card.addView(appRow(shown.get(i)));
            if (i < n - 1) card.addView(Ui.hairline(this, Theme.LINE_SOFT));
        }
        appListView.addView(card);
        if (shown.size() > cap) {
            appListView.addView(Ui.spacer(this, 10));
            appListView.addView(Ui.text(this,
                    "仅渲染前 " + cap + " 个（共 " + shown.size() + " 个），用上方搜索过滤。",
                    11, Theme.TEXT_MUTE, Theme.body()));
        }
    }

    private View appRow(final AppEntry e) {
        LinearLayout r = Ui.row(this);
        r.setPadding(0, Theme.dp(this, 8), 0, Theme.dp(this, 8));
        final boolean[] on = {appSelected.contains(e.pkg)};
        final TextView box = Ui.text(this, on[0] ? "☑" : "☐", 20,
                on[0] ? Theme.ACCENT_DEEP : Theme.TEXT_MUTE, Theme.body());
        box.setPadding(Theme.dp(this, 4), Theme.dp(this, 6),
                Theme.dp(this, 10), Theme.dp(this, 6));
        r.addView(box);
        if (e.icon != null) {
            ImageView iv = new ImageView(this);
            int size = Theme.dp(this, 40);
            iv.setLayoutParams(new LinearLayout.LayoutParams(size, size));
            iv.setImageDrawable(e.icon);
            r.addView(iv);
            r.addView(Ui.hspacer(this, 12));
        }
        LinearLayout col = Ui.column(this);
        TextView name = Ui.text(this, e.label, 14, Theme.TEXT, Theme.body());
        name.setMaxLines(1);
        name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        col.addView(name);
        col.addView(Ui.mono(this, e.pkg
                        + (e.versionName.isEmpty() ? "" : " · v" + e.versionName)
                        + (e.system ? " · 系统" : ""),
                11, Theme.TEXT_MUTE));
        r.addView(col, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        r.setClickable(true);
        r.setOnClickListener(x -> {
            if (!appSelected.remove(e.pkg)) appSelected.add(e.pkg);
            boolean now = appSelected.contains(e.pkg);
            box.setText(now ? "☑" : "☐");
            box.setTextColor(now ? Theme.ACCENT_DEEP : Theme.TEXT_MUTE);
            updateAppBar();
        });
        return r;
    }

    /** Enumerates the selected apps (zero staging) and appends them to picked. */
    private void packSelectedApps() {
        if (appSelected.isEmpty()) {
            toast("先勾选要传输的应用");
            return;
        }
        // Refuse duplicates already in the send list: a second bundle of the
        // same package would get its meta.json renamed by manifest dedup and
        // the receiver would no longer recognize it.
        final List<AppBundle.PackSpec> specs = new ArrayList<>();
        final List<String> already = new ArrayList<>();
        for (AppEntry e : allApps) {
            if (!appSelected.contains(e.pkg)) continue;
            boolean dup = false;
            for (Source src : picked) {
                if ((AppBundle.BUNDLE_ROOT + "/" + e.pkg + "/" + AppBundle.META_NAME)
                        .equals(src.relPath())) { dup = true; break; }
            }
            if (dup) { already.add(e.label); continue; }
            AppBundle.PackSpec spec = new AppBundle.PackSpec(
                    e.pkg, e.label, e.versionCode, e.versionName);
            if (e.sourceDir != null) spec.apkPaths.add(e.sourceDir);
            if (e.splitDirs != null) {
                for (String split : e.splitDirs) {
                    if (split != null) spec.apkPaths.add(split);
                }
            }
            specs.add(spec);
        }
        if (specs.isEmpty()) {
            toast(already.isEmpty() ? "所选应用读不到安装包路径"
                    : "所选应用已在待发送列表中：" + already);
            return;
        }
        final boolean includeCache = appIncludeCache.get();
        final boolean forceStop = appForceStop.get();
        final PrivilegeMode mode = sendMode;

        // Progress screen (reuses phaseText so stage updates have a home).
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header("发送 · 添加应用", null));
        v.addView(Ui.spacer(this, 40));
        LinearLayout card = Ui.card(this);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.addView(Ui.label(this, "正在枚举应用数据（零暂存）"));
        card.addView(Ui.spacer(this, 14));
        phaseText = Ui.text(this, "准备中…", 14, Theme.TEXT_DIM, Theme.body());
        phaseText.setGravity(Gravity.CENTER);
        card.addView(phaseText);
        card.addView(Ui.spacer(this, 10));
        card.addView(Ui.text(this, "只读取目录元数据，不拷贝数据；文件多时需要一点时间。",
                11, Theme.TEXT_MUTE, Theme.body()));
        v.addView(card);
        swap(v);

        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String err = privShellError(mode);
                    if (err != null) throw new Exception(err);
                    final AppBundle.EnumAppsResult result = AppBundle.enumerateApps(
                            specs, shellFor(mode), mode, levelFor(mode),
                            includeCache, forceStop,
                            new AppBundle.Progress() {
                                @Override public void onStage(final String message) {
                                    ui.post(new Runnable() {
                                        @Override public void run() {
                                            if (phaseText != null) phaseText.setText(message);
                                        }
                                    });
                                }
                            });
                    if (result.packed.isEmpty()) {
                        throw new Exception(result.failures.isEmpty()
                                ? "没有应用添加成功" : result.failures.get(0));
                    }
                    ui.post(new Runnable() {
                        @Override public void run() {
                            picked.addAll(result.sources);
                            pickedDirs.addAll(result.emptyDirs);
                            appSelected.removeAll(result.packed);
                            StringBuilder msg = new StringBuilder();
                            msg.append("已添加 ").append(result.packed.size())
                                    .append(" 个应用 · ").append(result.sources.size())
                                    .append(" 个文件");
                            if (result.skipped > 0) {
                                msg.append("，跳过 ").append(result.skipped)
                                        .append(" 项（链接/特殊文件/缓存）");
                            }
                            if (!result.notes.isEmpty()) {
                                msg.append("；").append(result.notes.get(0));
                                if (result.notes.size() > 1) {
                                    msg.append(" 等 ").append(result.notes.size()).append(" 条提示");
                                }
                            }
                            if (!result.failures.isEmpty()) {
                                msg.append("；失败 ").append(result.failures.size())
                                        .append(" 个：").append(result.failures.get(0));
                            }
                            if (!already.isEmpty()) {
                                msg.append("；已在列表中跳过 ").append(already.size()).append(" 个");
                            }
                            toast(msg.toString());
                            if (pickerReturnScene) {
                                pickerReturnScene = false;
                                showSceneTest();
                            } else showSend();
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            toast("添加失败：" + e.getMessage());
                            showAppPicker();
                        }
                    });
                }
            }
        }, "enumerate-apps").start();
    }

    // ---------------------------------------------------------- Root browser

    /** Privilege mode governing the browser (pick-dir is always Root). */
    private PrivilegeMode browserMode() {
        return rootBrowserPickDir ? PrivilegeMode.ROOT : sendMode;
    }

    /**
     * Full-screen privileged file browser (Root or ADB). Send mode
     * multi-selects files/folders into the send list; pick-dir mode chooses
     * the Root receive directory. Only paths the local user navigates to
     * here are ever handed to the privileged shell.
     */
    private void showRootBrowser(final boolean pickDir) {
        rootBrowserPickDir = pickDir;
        rootBrowserFilter = "";
        clear();
        LinearLayout v = Ui.column(this);
        String who = browserMode() == PrivilegeMode.ROOT ? "Root" : "ADB";
        v.addView(header(pickDir ? "Root 浏览 · 选接收目录" : who + " 浏览手机",
                pickDir ? this::showSettings : this::showSend));
        v.addView(Ui.spacer(this, 18));
        v.addView(Ui.eyebrow(this, "BROWSER — PRIVILEGED"));
        v.addView(Ui.spacer(this, 10));
        v.addView(Ui.text(this, pickDir ? "选择 Root 接收目录" : "用 " + who + " 浏览手机",
                26, Theme.TEXT, Theme.display()));
        v.addView(Ui.spacer(this, 6));
        v.addView(Ui.text(this, pickDir
                        ? "点文件夹进入，到底部点「选此目录」。接收文件会用 su 安装到这里。"
                        : "点文件夹进入，点左侧方框整文件夹勾选；点文件勾选。已选跨目录保留。传输时直读原文件，零暂存。",
                12, Theme.TEXT_DIM, Theme.body()));
        v.addView(Ui.spacer(this, 14));

        // Quick-entry chips, horizontally scrollable on narrow screens.
        HorizontalScrollView quickScroll = new HorizontalScrollView(this);
        quickScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout quick = Ui.row(this);
        final String[] quickPaths = browserMode() == PrivilegeMode.ROOT
                ? new String[]{"/sdcard", "/data/data", "/data/app", "/data/local/tmp", "/"}
                : new String[]{"/sdcard", "/storage/emulated/0/Android/data",
                        "/data/local/tmp", "/data/app", "/"};
        for (final String qp : quickPaths) {
            TextView chip = Ui.chip(this, qp, Theme.ACCENT);
            chip.setTextSize(12);
            int ph = Theme.dp(this, 12), pv = Theme.dp(this, 8);
            chip.setPadding(ph, pv, ph, pv);
            chip.setClickable(true);
            chip.setOnClickListener(x -> loadRootBrowser(qp));
            quick.addView(chip);
            quick.addView(Ui.hspacer(this, 8));
        }
        quickScroll.addView(quick);
        v.addView(quickScroll);
        v.addView(Ui.spacer(this, 14));

        // Current path + parent/refresh.
        LinearLayout pathCard = Ui.card(this);
        rootBrowserPathText = Ui.mono(this, rootBrowserPath, 12, Theme.TEXT_DIM);
        rootBrowserPathText.setTextIsSelectable(true);
        pathCard.addView(rootBrowserPathText);
        pathCard.addView(Ui.spacer(this, 10));
        LinearLayout nav = Ui.row(this);
        TextView up = Ui.ghost(this, "← 上一级");
        up.setOnClickListener(x -> {
            String parent = RootBrowser.parentOf(rootBrowserPath);
            if (parent == null) toast("已经是根目录");
            else loadRootBrowser(parent);
        });
        nav.addView(up, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        nav.addView(Ui.hspacer(this, 10));
        TextView refresh = Ui.ghost(this, "刷新");
        refresh.setOnClickListener(x -> loadRootBrowser(rootBrowserPath));
        nav.addView(refresh, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        pathCard.addView(nav);
        v.addView(pathCard);
        v.addView(Ui.spacer(this, 12));

        // In-directory name filter; re-renders only the list, keeps focus.
        final EditText filterBox = new EditText(this);
        filterBox.setHint("在当前目录内按名称过滤");
        filterBox.setHintTextColor(Theme.TEXT_MUTE);
        filterBox.setTextColor(Theme.TEXT);
        filterBox.setTextSize(14);
        filterBox.setSingleLine(true);
        filterBox.setBackground(Theme.roundStroke(this, Theme.BG_ELEV, 12, Theme.LINE, 1));
        int fpad = Theme.dp(this, 12);
        filterBox.setPadding(fpad, fpad, fpad, fpad);
        filterBox.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                rootBrowserFilter = s.toString().trim().toLowerCase(Locale.US);
                renderRootBrowserList(null);
            }
            @Override public void afterTextChanged(android.text.Editable s) { }
        });
        v.addView(filterBox);
        v.addView(Ui.spacer(this, 12));

        rootBrowserList = Ui.column(this);
        v.addView(rootBrowserList);
        // Room for the overlay bottom bar.
        v.addView(Ui.spacer(this, 96));

        swap(v);
        buildRootBrowserBar();

        String start;
        String savedDir = prefs.getString("root_dir", "");
        if (pickDir && savedDir != null && savedDir.startsWith("/")) {
            start = savedDir;
        } else {
            start = prefs.getString("root_browser_path", "/sdcard");
            if (start == null || !start.startsWith("/")) start = "/sdcard";
        }
        loadRootBrowser(start);
    }

    /** Overlay bottom bar: selection summary + primary action. */
    private void buildRootBrowserBar() {
        LinearLayout bar = Ui.row(this);
        bar.setBackground(Theme.roundStroke(this, Theme.SURFACE_HI, 0, Theme.LINE, 1));
        int p = Theme.dp(this, 14);
        bar.setPadding(p, p, p, p);
        rootBrowserBarText = Ui.text(this, "", 13, Theme.TEXT_DIM, Theme.body());
        rootBrowserBarText.setMaxLines(1);
        rootBrowserBarText.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        bar.addView(rootBrowserBarText, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bar.addView(Ui.hspacer(this, 10));
        if (rootBrowserPickDir) {
            TextView choose = Ui.button(this, "选此目录", Theme.ACCENT, 0xFFFFFFFF);
            choose.setTextSize(15);
            int ph = Theme.dp(this, 18), pv = Theme.dp(this, 12);
            choose.setPadding(ph, pv, ph, pv);
            choose.setOnClickListener(x -> {
                if (!rootBrowserLoadedOk) {
                    toast("等目录加载成功后再选");
                    return;
                }
                prefs.edit().putString("root_dir", rootBrowserPath).apply();
                toast("Root 接收目录已设为 " + rootBrowserPath);
                showSettings();
            });
            Ui.press(choose);
            bar.addView(choose);
        } else {
            TextView clearSel = Ui.ghost(this, "清空选择");
            clearSel.setOnClickListener(x -> {
                rootBrowserSelected.clear();
                renderRootBrowserList(null);
                updateRootBrowserBar();
            });
            bar.addView(clearSel);
            bar.addView(Ui.hspacer(this, 10));
            TextView add = Ui.button(this, "添加到待发送", Theme.ACCENT, 0xFFFFFFFF);
            add.setTextSize(15);
            int ph = Theme.dp(this, 18), pv = Theme.dp(this, 12);
            add.setPadding(ph, pv, ph, pv);
            add.setOnClickListener(x -> {
                if (rootBrowserSelected.isEmpty()) {
                    toast("先勾选文件或文件夹");
                    return;
                }
                addRootPaths(new ArrayList<>(rootBrowserSelected), true);
            });
            Ui.press(add);
            bar.addView(add);
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM;
        root.addView(bar, lp);
        rootBrowserBar = bar;
        updateRootBrowserBar();
    }

    private void updateRootBrowserBar() {
        if (rootBrowserBarText == null) return;
        rootBrowserBarText.setText(rootBrowserPickDir
                ? rootBrowserPath
                : "已选 " + rootBrowserSelected.size() + " 项");
    }

    /** Loads a directory in the background; first load may pop the su dialog. */
    private void loadRootBrowser(final String path) {
        final int gen = ++rootBrowserGen;
        rootBrowserPath = path;
        rootBrowserLoadedOk = false;
        if (rootBrowserPathText != null) rootBrowserPathText.setText(path);
        updateRootBrowserBar();
        renderRootBrowserList(browserMode() == PrivilegeMode.ROOT
                ? "正在用 Root 读取…（首次可能弹授权框）"
                : "正在用 ADB 读取…");
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String err = privShellError(browserMode());
                    if (err != null) throw new Exception(err);
                    final RootBrowser.Result r =
                            RootBrowser.list(path, shellFor(browserMode()));
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (gen != rootBrowserGen || rootBrowserList == null) return;
                            rootBrowserEntries = r.entries;
                            rootBrowserTruncated = r.truncated;
                            rootBrowserLoadedOk = true;
                            prefs.edit().putString("root_browser_path", path).apply();
                            renderRootBrowserList(null);
                            updateRootBrowserBar();
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (gen != rootBrowserGen || rootBrowserList == null) return;
                            rootBrowserEntries = new ArrayList<>();
                            rootBrowserTruncated = false;
                            renderRootBrowserError(e.getMessage());
                        }
                    });
                }
            }
        }, "root-browser").start();
    }

    private void renderRootBrowserError(String message) {
        if (rootBrowserList == null) return;
        rootBrowserList.removeAllViews();
        LinearLayout card = Ui.card(this);
        card.addView(Ui.text(this, "读不了这个目录", 15, Theme.AMBER, Theme.display()));
        card.addView(Ui.spacer(this, 8));
        card.addView(Ui.text(this, message == null ? "未知错误" : message,
                12, Theme.TEXT_DIM, Theme.body()));
        card.addView(Ui.spacer(this, 12));
        LinearLayout row = Ui.row(this);
        TextView retry = Ui.ghost(this, "重试");
        retry.setOnClickListener(x -> loadRootBrowser(rootBrowserPath));
        row.addView(retry, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(Ui.hspacer(this, 10));
        TextView auth = Ui.ghost(this, browserMode() == PrivilegeMode.ROOT
                ? "请求 Root 授权"
                : adbSource == AdbSource.SHIZUKU ? "请求 Shizuku 授权" : "连接 / 配对 ADB");
        auth.setOnClickListener(x -> {
            if (browserMode() == PrivilegeMode.ADB) {
                if (adbSource == AdbSource.SHIZUKU) {
                    String err = shizukuManager().requestPermission();
                    if (err != null) {
                        toast(err);
                        if (!shizukuManager().openShizuku()) {
                            setAdbSource(AdbSource.BUILTIN);
                            toast("已切回内置无线调试，请配对/连接后重试");
                        }
                    }
                } else if (adbManager().status() == AdbShellManager.Status.UNPAIRED) {
                    showAdbPairDialog();
                } else {
                    adbConnectAsync();
                }
                return;
            }
            toast("正在请求 Root 授权…");
            new Thread(new Runnable() {
                @Override public void run() {
                    RootShell.probe(true);
                    ui.post(new Runnable() {
                        @Override public void run() { loadRootBrowser(rootBrowserPath); }
                    });
                }
            }, "root-browser-auth").start();
        });
        row.addView(auth, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(row);
        rootBrowserList.addView(card);
    }

    /** Renders entries (or a status line when {@code status} is non-null). */
    private void renderRootBrowserList(String status) {
        if (rootBrowserList == null) return;
        rootBrowserList.removeAllViews();
        if (status != null) {
            LinearLayout card = Ui.card(this);
            card.addView(Ui.text(this, status, 13, Theme.TEXT_DIM, Theme.body()));
            rootBrowserList.addView(card);
            return;
        }
        List<RootBrowser.Entry> shown = new ArrayList<>();
        for (RootBrowser.Entry e : rootBrowserEntries) {
            if (rootBrowserFilter.isEmpty()
                    || e.name.toLowerCase(Locale.US).contains(rootBrowserFilter)) {
                shown.add(e);
            }
        }
        if (rootBrowserTruncated) {
            rootBrowserList.addView(Ui.text(this,
                    "条目超过 " + RootBrowser.MAX_ENTRIES + " 个，已截断显示；可用上方搜索缩小范围。",
                    11, Theme.AMBER, Theme.body()));
            rootBrowserList.addView(Ui.spacer(this, 10));
        }
        if (shown.isEmpty()) {
            LinearLayout card = Ui.card(this);
            card.addView(Ui.text(this, rootBrowserEntries.isEmpty()
                            ? "空目录" : "没有名称包含「" + rootBrowserFilter + "」的条目",
                    13, Theme.TEXT_MUTE, Theme.body()));
            rootBrowserList.addView(card);
            return;
        }
        final int cap = 500;
        LinearLayout card = Ui.card(this);
        int n = Math.min(shown.size(), cap);
        for (int i = 0; i < n; i++) {
            card.addView(rootBrowserRow(shown.get(i)));
            if (i < n - 1) card.addView(Ui.hairline(this, Theme.LINE_SOFT));
        }
        rootBrowserList.addView(card);
        if (shown.size() > cap) {
            rootBrowserList.addView(Ui.spacer(this, 10));
            rootBrowserList.addView(Ui.text(this,
                    "仅渲染前 " + cap + " 项（共 " + shown.size() + " 项），用上方搜索过滤。",
                    11, Theme.TEXT_MUTE, Theme.body()));
        }
    }

    private View rootBrowserRow(final RootBrowser.Entry e) {
        LinearLayout r = Ui.row(this);
        r.setPadding(0, Theme.dp(this, 8), 0, Theme.dp(this, 8));

        if (!rootBrowserPickDir) {
            final TextView box = Ui.text(this,
                    rootBrowserSelected.contains(e.path) ? "☑" : "☐",
                    20, rootBrowserSelected.contains(e.path) ? Theme.ACCENT_DEEP : Theme.TEXT_MUTE,
                    Theme.body());
            box.setPadding(Theme.dp(this, 4), Theme.dp(this, 6),
                    Theme.dp(this, 10), Theme.dp(this, 6));
            box.setClickable(true);
            box.setOnClickListener(x -> {
                toggleRootBrowserSelection(e.path);
                boolean on = rootBrowserSelected.contains(e.path);
                box.setText(on ? "☑" : "☐");
                box.setTextColor(on ? Theme.ACCENT_DEEP : Theme.TEXT_MUTE);
            });
            r.addView(box);
        }

        TextView glyph = Ui.text(this, e.isDir ? "▸" : "▪", 14,
                e.isDir ? Theme.ACCENT_DEEP : Theme.TEXT_MUTE, Theme.body());
        glyph.setPadding(0, 0, Theme.dp(this, 8), 0);
        r.addView(glyph);

        LinearLayout col = Ui.column(this);
        TextView name = Ui.text(this, e.name, 14, Theme.TEXT, Theme.body());
        name.setMaxLines(1);
        name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        col.addView(name);
        StringBuilder meta = new StringBuilder();
        meta.append(e.isDir ? "文件夹" : Fmt.bytes(e.size));
        if (e.isLink) meta.append(" · 链接");
        if (e.mtime > 0) {
            meta.append(" · ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                    .format(new Date(e.mtime)));
        }
        col.addView(Ui.mono(this, meta.toString(), 11, Theme.TEXT_MUTE));
        r.addView(col, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (e.isDir) {
            TextView chev = Ui.text(this, "›", 18, Theme.TEXT_MUTE, Theme.body());
            chev.setPadding(Theme.dp(this, 8), 0, Theme.dp(this, 2), 0);
            r.addView(chev);
        }

        if (rootBrowserPickDir && !e.isDir) r.setAlpha(0.45f);
        r.setClickable(true);
        r.setOnClickListener(x -> {
            if (e.isDir) {
                loadRootBrowser(e.path);
            } else if (rootBrowserPickDir) {
                toast("选目录模式：点文件夹进入，底部点「选此目录」");
            } else {
                toggleRootBrowserSelection(e.path);
                renderRootBrowserList(null);
            }
        });
        return r;
    }

    private void toggleRootBrowserSelection(String path) {
        if (!rootBrowserSelected.remove(path)) rootBrowserSelected.add(path);
        updateRootBrowserBar();
    }

    /** Human path for the confirm screen: logical destination, not the temp staging dir. */
    private String displaySavePath(TransferEngine.Pull p) {
        if (pullRootTarget != null) return pullRootTarget;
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
        if (req == REQ_EXPORT_LOG) {
            if (res == RESULT_OK && data != null && data.getData() != null) {
                exportLogTo(data.getData());
            }
            return;
        }
        if ((req == REQ_REMOTE_UPLOAD || req == REQ_REMOTE_UPLOAD_FOLDER)
                && res == RESULT_OK && data != null) {
            handleRemoteUploadPick(req, data);
            return;
        }
        if ((req == REQ_SAVE_GLOBAL || req == REQ_SAVE_ONCE) && res == RESULT_OK && data != null) {
            applyPickedFolder(req, data);
            return;
        }
        if (req == REQ_PICK_FOLDER && res == RESULT_OK && data != null && data.getData() != null) {
            final Uri tree = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(tree,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) { }
            toast("正在展开文件夹…");
            new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        final FolderExpander.Result r =
                                FolderExpander.expandTree(getContentResolver(), tree);
                        ui.post(new Runnable() {
                            @Override public void run() {
                                picked.addAll(r.sources);
                                pickedDirs.addAll(r.emptyDirs);
                                toast("已添加 " + r.sources.size() + " 个文件"
                                        + (r.emptyDirs.isEmpty() ? "" : "、" + r.emptyDirs.size() + " 个空目录")
                                        + (r.skipped > 0 ? "，跳过 " + r.skipped + " 项" : ""));
                                if (pickerReturnScene) {
                                    pickerReturnScene = false;
                                    showSceneTest();
                                } else {
                                    showSend();
                                }
                            }
                        });
                    } catch (final Exception e) {
                        ui.post(new Runnable() {
                            @Override public void run() {
                                toast("展开文件夹失败：" + e.getMessage());
                            }
                        });
                    }
                }
            }, "expand-folder").start();
            return;
        }
        if (req != REQ_PICK || res != RESULT_OK || data == null) return;
        int before = picked.size();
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
        if (picked.size() == before) toast("没有选中任何文件");
        if (pickerReturnScene) {
            pickerReturnScene = false;
            showSceneTest();
        } else {
            showSend();
        }
    }

    private void startShare() {
        if (sceneActive) {
            toast("Scene 测试进行中，与普通会话互斥，请先结束 Scene 测试");
            return;
        }
        sceneFinished = false;
        sceneSending = false;
        // Re-read saved custom hotspot credentials so edits made on the
        // settings screen (or a previous process) always take effect,
        // for normal send, connect-only and AI start_share alike.
        directSsid = prefs.getString("direct_custom_ssid", "");
        if (directSsid == null) directSsid = "";
        directPassword = prefs.getString("direct_custom_pass", "");
        if (directPassword == null) directPassword = "";
        // Empty share is allowed: connect-only session for remote files.
        if (sendTransport.isDirect()) {
            String credError = directCredentialError();
            if (credError != null) {
                toast(credError);
                return;
            }
            if (Build.VERSION.SDK_INT < 26) {
                toast("Direct 发送需要 Android 8.0 以上，已切回 LAN");
                sendTransport = TransportMode.LAN;
                prefs.edit().putString("send_transport", "lan").apply();
                beginShare();
                return;
            }
            ensureDirectPermissions(new Runnable() {
                @Override public void run() { startDirectShare(); }
            });
            return;
        }
        beginShare();
    }

    /** Direct send: open the hotspot first, share only once it is up. */
    private void startDirectShare() {
        directStartCancelled = false;
        showDirectStarting();
        final PrivilegeMode mode = sendMode;
        final String band = directBand;
        final int bw = directBandwidth;
        final boolean wpa3 = directWpa3;
        final String customSsid = directSsid;
        final String customPass = directPassword;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    PrivShell shell = null;
                    if (mode != PrivilegeMode.NORMAL) {
                        String err = privShellError(mode);
                        if (err != null) throw new Exception(err);
                        shell = shellFor(mode);
                    }
                    final DirectHotspot.Session session = DirectHotspot.startSender(
                            MainActivity.this, shell, band, bw, wpa3,
                            customSsid, customPass);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (directStartCancelled) {
                                directSession = session;
                                stopDirectSenderAsync();
                                showSend();
                                return;
                            }
                            directSession = session;
                            residualSsid = null;
                            beginShare();
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (!directStartCancelled) {
                                showDirectFailed(e.getMessage());
                            }
                        }
                    });
                }
            }
        }, "direct-start").start();
    }

    private void showDirectStarting() {
        screen = "send";
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header("发送 · Direct", () -> {
            directStartCancelled = true;
            showSend();
        }));
        v.addView(Ui.spacer(this, 40));
        LinearLayout card = Ui.card(this);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.addView(Ui.label(this, "正在开启热点"));
        card.addView(Ui.spacer(this, 12));
        phaseText = Ui.text(this,
                "开热点会断开本机 Wi-Fi；接收端连上后自动发现会话。",
                13, Theme.TEXT_DIM, Theme.body());
        phaseText.setGravity(Gravity.CENTER);
        card.addView(phaseText);
        v.addView(card);
        v.addView(Ui.spacer(this, 26));
        TextView cancel = Ui.ghost(this, "取消");
        cancel.setOnClickListener(x -> {
            directStartCancelled = true;
            showSend();
        });
        v.addView(cancel);
        swap(v);
    }

    private void showDirectFailed(String msg) {
        screen = "send";
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header("发送 · Direct", this::showSend));
        v.addView(Ui.spacer(this, 40));
        LinearLayout card = Ui.card(this);
        card.addView(Ui.text(this, "热点开启失败", 20, Theme.AMBER, Theme.display()));
        card.addView(Ui.spacer(this, 10));
        card.addView(Ui.text(this, msg == null ? "未知错误" : msg,
                13, Theme.TEXT_DIM, Theme.body()));
        card.addView(Ui.spacer(this, 8));
        card.addView(Ui.text(this,
                "常见原因：系统热点已开、定位服务关闭、权限未授予、运营商限制。"
                        + "可重试，或切到 LAN 继续发送。",
                12, Theme.TEXT_MUTE, Theme.body()));
        v.addView(card);
        v.addView(Ui.spacer(this, 22));
        TextView retry = Ui.button(this, "重试开热点", Theme.ACCENT, 0xFFFFFFFF);
        retry.setOnClickListener(x -> startDirectShare());
        Ui.press(retry);
        v.addView(retry);
        v.addView(Ui.spacer(this, 10));
        TextView lan = Ui.ghost(this, "切到 LAN 发送");
        lan.setOnClickListener(x -> {
            sendTransport = TransportMode.LAN;
            prefs.edit().putString("send_transport", "lan").apply();
            beginShare();
        });
        v.addView(lan);
        v.addView(Ui.spacer(this, 10));
        TextView back = Ui.ghost(this, "返回发送页");
        back.setOnClickListener(x -> showSend());
        v.addView(back);
        swap(v);
    }

    private void beginShare() {
        // The kept session still owns TCP 47777 and the Direct hotspot; a new
        // share would fail to bind while it lives.
        if (remoteSessionAlive()) endRemoteSession();
        String code = Fmt.randomCode();
        TransferEngine.Share s;
        try {
            s = new TransferEngine.Share(new ArrayList<>(picked), deviceName, code,
                    TransferEngine.PORT, new ShareUi());
            s.setDirs(new ArrayList<>(pickedDirs));
            s.setRemoteProvider(remoteProvider(true));
        } catch (Exception e) {
            toast("无法建立会话: " + e.getMessage());
            return;
        }
        share = s;
        // Our own discovery socket also binds UDP 47777 and would steal
        // unicast probes meant for the share's probe responder.
        stopDiscovery();
        shareThread = new Thread(s, "share");
        shareThread.setDaemon(true);
        shareThread.start();
        showShareWaiting(s);
    }

    private final class ShareUi implements TransferEngine.Listener {
        @Override public void onState(String phase, String detail) {
            ui.post(() -> {
                if ("peer-request".equals(phase)) {
                    showPeerApproval(detail);
                    return;
                }
                if ("remote-ready".equals(phase)) {
                    toast("对方远程文件已开放，可在传输页进入「远程文件」");
                    return;
                }
                if ("remote-ended".equals(phase)) {
                    toast("对方已断开，远程会话结束");
                    if ("remote".equals(screen)) showHome();
                    return;
                }
                if (sceneActive && sceneSending) {
                    sceneStageLabel = SceneTest.stageForPhase(phase).label;
                    if (phaseText != null) {
                        phaseText.setText(detail == null || detail.isEmpty()
                                ? sceneStageLabel : detail);
                    }
                    if (("verifying".equals(phase)
                            || "transferring".equals(phase)) && dial == null) {
                        showTransfer(false);
                    }
                    return;
                }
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
                if (!remoteSessionAlive()) {
                    stopDirectSenderAsync();
                    closeSendShell();
                    startDiscovery();
                }
                showResult(ok, msg, false);
            });
        }
    }

    /** Sender-side approval: manifest/token go out only after this dialog. */
    private void showPeerApproval(String detail) {
        final TransferEngine.Share s = share;
        if (s == null) return;
        String name = detail;
        String ip = "";
        int bar = detail.lastIndexOf('|');
        if (bar >= 0) {
            name = detail.substring(0, bar);
            ip = detail.substring(bar + 1);
        }
        new AlertDialog.Builder(this)
                .setTitle("设备请求连接")
                .setMessage(name + (ip.isEmpty() ? "" : "（" + ip + "）")
                        + "\n\n批准后才会把文件清单发给对方。60 秒内未操作将自动拒绝。")
                .setPositiveButton("批准", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { s.approvePeer(); }
                })
                .setNegativeButton("拒绝", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { s.rejectPeer(); }
                })
                .setOnCancelListener(new DialogInterface.OnCancelListener() {
                    @Override public void onCancel(DialogInterface d) { s.rejectPeer(); }
                })
                .show();
        if (phaseText != null) phaseText.setText("等待你批准 " + name + " 的连接…");
    }

    private void showShareWaiting(TransferEngine.Share s) {
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header("发送 · 等待连接", () -> {
            if (s != null) s.cancel();
            stopDirectSenderAsync();
            closeSendShell();
            showHome();
        }));
        v.addView(Ui.spacer(this, 34));

        LinearLayout card = Ui.card(this);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.addView(Ui.label(this, "配对码"));
        card.addView(Ui.spacer(this, 10));

        final String[] code = {null};
        // code is captured from the share object via reflection-free accessor
        TextView big = Ui.text(this, s.code(), 44, Theme.ACCENT_DEEP, Theme.mono());
        big.setLetterSpacing(0.22f);
        big.setGravity(Gravity.CENTER);
        card.addView(big);

        card.addView(Ui.spacer(this, 12));
        String ip = directSession != null && directSession.ip != null
                ? directSession.ip : Fmt.localIpv4();
        TextView addr = Ui.text(this, (ip == null ? "无局域网地址" : ip + " : " + s.port),
                13, Theme.TEXT_DIM, Theme.mono());
        addr.setGravity(Gravity.CENTER);
        card.addView(addr);
        v.addView(card);

        if (directSession != null) {
            v.addView(Ui.spacer(this, 16));
            LinearLayout hs = Ui.darkCard(this);
            hs.setGravity(Gravity.CENTER_HORIZONTAL);
            TextView hsLabel = Ui.label(this,
                    directSession.method == DirectHotspot.Method.WIFI_P2P
                            ? "Wi-Fi Direct 组 · 让接收端连接"
                            : "Direct 热点 · 让接收端连接");
            hsLabel.setTextColor(Theme.DARK_DIM);
            hs.addView(hsLabel);
            hs.addView(Ui.spacer(this, 10));
            TextView ssidText = Ui.text(this, directSession.ssid,
                    24, Theme.DARK_TEXT, Theme.mono());
            ssidText.setGravity(Gravity.CENTER);
            hs.addView(ssidText);
            hs.addView(Ui.spacer(this, 6));
            TextView passText = Ui.text(this, "密码  " + directSession.passphrase,
                    20, Theme.NEON, Theme.mono());
            passText.setGravity(Gravity.CENTER);
            passText.setLetterSpacing(0.08f);
            hs.addView(passText);
            hs.addView(Ui.spacer(this, 10));
            TextView link = Ui.mono(this, directSession.linkLabel(),
                    11, Theme.DARK_DIM);
            link.setGravity(Gravity.CENTER);
            hs.addView(link);
            hs.addView(Ui.spacer(this, 8));
            // Only claim "custom" when the running hotspot really uses it;
            // a fallback already explains itself through fallbackNote, so
            // stay silent then instead of contradicting it.
            String credNote;
            if (directSession.customName || directSession.customPass) {
                credNote = "本次使用自定义" + (directSession.customName && directSession.customPass
                        ? "名称和密码" : directSession.customName ? "名称" : "密码");
            } else if (directSession.fallbackNote != null
                    && !directSession.fallbackNote.isEmpty()) {
                credNote = null;
            } else {
                credNote = "本次为随机名称和密码 · 可在发送页 Direct 配置或设置里改成自定义";
            }
            if (credNote != null) {
                TextView credText = Ui.text(this, credNote, 11, Theme.DARK_DIM, Theme.body());
                credText.setGravity(Gravity.CENTER);
                hs.addView(credText);
            }
            v.addView(hs);
        }

        v.addView(Ui.spacer(this, 16));
        LinearLayout qrCard = Ui.card(this);
        qrCard.setGravity(Gravity.CENTER_HORIZONTAL);
        qrCard.addView(Ui.label(this, "扫码连接"));
        qrCard.addView(Ui.spacer(this, 10));
        ImageView qrImg = new ImageView(this);
        int qrSize = Theme.dp(this, 220);
        qrImg.setLayoutParams(new LinearLayout.LayoutParams(qrSize, qrSize));
        Bitmap qrBmp = makeQrBitmap(s);
        if (qrBmp != null) qrImg.setImageBitmap(qrBmp);
        qrCard.addView(qrImg);
        qrCard.addView(Ui.spacer(this, 8));
        qrCard.addView(Ui.text(this,
                "接收端点「扫码连接」扫这里即可直连（仍需你批准对方设备）",
                12, Theme.TEXT_MUTE, Theme.body()));
        v.addView(qrCard);

        v.addView(Ui.spacer(this, 22));

        LinearLayout pulse = Ui.row(this);
        View dot = new View(this);
        GradientDrawable dd = Theme.round(this, Theme.GREEN, 100);
        dot.setBackground(dd);
        dot.setLayoutParams(new LinearLayout.LayoutParams(Theme.dp(this, 8), Theme.dp(this, 8)));
        pulse.addView(dot);
        pulse.addView(Ui.hspacer(this, 10));
        phaseText = Ui.text(this, directSession != null
                        ? "热点已开启，等待接收端加入并连接…"
                        : "正在局域网广播，等待接收端…",
                13, Theme.TEXT_DIM, Theme.body());
        pulse.addView(phaseText);
        pulse.setGravity(Gravity.CENTER);
        v.addView(pulse);

        dot.animate().alpha(0.25f).setDuration(700).setStartDelay(0).withEndAction(
                new Runnable() { @Override public void run() { dot.animate().alpha(1f).setDuration(700).withEndAction(this).start(); } }
        ).start();

        v.addView(Ui.spacer(this, 26));
        v.addView(Ui.text(this,
                directSession != null
                        ? "接收端打开 ShareBridge → 接收 → Direct，填上面的热点名与密码连接；"
                                + "发现会话后仍需你批准对方设备。"
                        : "接收端打开 ShareBridge → 接收，点选这个会话连接；连接后需要你批准对方设备。也可以让对方输入你的 IP 与上面的配对码。",
                12, Theme.TEXT_MUTE, Theme.body()));

        v.addView(Ui.spacer(this, 26));
        TextView stop = Ui.ghost(this, "取消分享");
        stop.setOnClickListener(x -> {
            s.cancel();
            stopDirectSenderAsync();
            closeSendShell();
            showHome();
        });
        v.addView(stop);

        swap(v);
    }

    // ---------------------------------------------------------------- receive

    private void showReceive() {
        screen = "receive";
        startDiscovery();
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header("接收", this::showHome));
        v.addView(Ui.spacer(this, 26));
        v.addView(Ui.eyebrow(this, "02 — RECEIVE"));
        v.addView(Ui.spacer(this, 10));
        v.addView(Ui.text(this, "接收文件", 28, Theme.TEXT, Theme.display()));
        v.addView(Ui.spacer(this, 8));
        v.addView(Ui.text(this, "选择附近的分享（发送端需批准你的设备），或输入发送端 IP 与配对码。",
                13, Theme.TEXT_DIM, Theme.body()));
        v.addView(Ui.spacer(this, 16));
        v.addView(privilegeCard(false, this::showReceive));
        v.addView(Ui.spacer(this, 16));
        v.addView(transportCard(false, this::showReceive));
        v.addView(Ui.spacer(this, 16));

        LinearLayout near = Ui.card(this);
        LinearLayout head = Ui.row(this);
        head.addView(Ui.label(this, "附近的分享"));
        head.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        TextView rescan = Ui.mono(this, "刷新", 11, Theme.ACCENT_DEEP);
        rescan.setClickable(true);
        rescan.setOnClickListener(x -> { discovered.clear(); restartDiscovery(); showReceive(); });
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
            near.addView(Ui.mono(this, recvTransport.isDirect()
                            ? (directBound ? "已连热点，等待发送端广播…"
                                    : "先在上方连接发送端热点")
                            : "保持两台设备在同一 Wi-Fi",
                    11, Theme.TEXT_MUTE));
        } else {
            for (int i = 0; i < live.size(); i++) {
                final Discovered d = live.get(i);
                LinearLayout r = Ui.row(this);
                r.setPadding(0, Theme.dp(this, 10), 0, Theme.dp(this, 10));
                LinearLayout col = Ui.column(this);
                col.addView(Ui.text(this, d.name, 14, Theme.TEXT, Theme.display()));
                col.addView(Ui.mono(this, d.count + " 个文件 · " + d.host,
                        11, Theme.TEXT_MUTE));
                r.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                TextView go = Ui.chip(this, "连接", Theme.ACCENT);
                go.setClickable(true);
                go.setOnClickListener(x -> connect(d.host, d.port, "", d.name));
                r.addView(go);
                near.addView(r);
                if (i < live.size() - 1) near.addView(Ui.hairline(this, Theme.LINE_SOFT));
            }
        }
        v.addView(near);

        v.addView(Ui.spacer(this, 16));
        TextView scan = Ui.button(this, "扫码连接", Theme.ACCENT, 0xFFFFFFFF);
        scan.setOnClickListener(x -> ensureCameraThenScan());
        Ui.press(scan);
        v.addView(scan);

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
        if (recvTransport.isDirect() && directGateway != null) {
            hostBox.setText(directGateway);
        }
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


    /** Receiver Direct: join sender hotspot, bind process, await beacon. */
    private void joinDirectReceiver() {
        if (Build.VERSION.SDK_INT < 29) {
            toast("Android 10 以下请手动连热点后用 LAN 模式接收");
            return;
        }
        final String ssid = directSsidBox == null ? ""
                : directSsidBox.getText().toString().trim();
        final String pass = directPassBox == null ? ""
                : directPassBox.getText().toString().trim();
        if (ssid.isEmpty()) { toast("请输入发送端热点名"); return; }
        if (pass.length() < 8) { toast("热点密码至少 8 位"); return; }
        prefs.edit().putString("direct_ssid", ssid)
                .putString("direct_pass", pass).apply();
        ensureDirectPermissions(new Runnable() {
            @Override public void run() {
                directJoinRetriedWpa3 = false;
                directP2pTried = false;
                joinDirectReceiverNow(ssid, pass, false);
            }
        });
    }

    /** Shared success path for P2P-group and hotspot joins. */
    private void onDirectJoined(final String ssid, final String gatewayGuess,
                                final boolean viaP2p) {
        ui.post(new Runnable() {
            @Override public void run() {
                directBound = true;
                directJoinedSsid = ssid;
                // Sockets created before bindProcessToNetwork keep the old
                // network; recreate discovery so probes/beacons use the
                // hotspot. This was a Direct-mode connect failure cause.
                restartDiscovery();
                AppLog.i("direct", "已加入" + (viaP2p ? " Wi-Fi Direct 组" : "热点")
                        + (gatewayGuess == null ? "" : " · 发送端 " + gatewayGuess));
                directGateway = gatewayGuess;
                setDirectRecvStatus(
                        "已连接" + (viaP2p ? " Wi-Fi Direct 组 " : "热点 ")
                                + ssid + "，正在搜索发送端…"
                                + (gatewayGuess == null ? ""
                                        : "（发送端 " + gatewayGuess + "）"),
                        Theme.GREEN);
                startDirectProbes();
                if (qrPending != null) {
                    final ConnectQr.Payload qr = qrPending;
                    qrPending = null;
                    ui.postDelayed(new Runnable() {
                        @Override public void run() {
                            if (directBound && pull == null) connectQr(qr);
                        }
                    }, 800);
                }
                // Beacon timeout: manual-IP escape hatch.
                ui.postDelayed(new Runnable() {
                    @Override public void run() {
                        if (directBound && pull == null
                                && ("receive".equals(screen)
                                        || (sceneActive && !sceneSending))) {
                            setDirectRecvStatus(
                                    "已连通但未发现发送端广播。可在下方手动配对填发送端 IP"
                                            + (directGateway == null ? ""
                                                    : " " + directGateway)
                                            + " 与发送端配对码。",
                                    Theme.AMBER);
                        }
                    }
                }, 12_000);
            }
        });
    }

    private void joinDirectReceiverNow(final String ssid, final String pass,
                                       final boolean wpa3) {
        leaveDirectReceiver();
        discovered.clear();
        // DIRECT- SSID: join as a Wi-Fi Direct group first, fall back
        // to the WifiNetworkSpecifier hotspot path on failure.
        if (!directP2pTried
                && DirectConfig.receiverPlan(Build.VERSION.SDK_INT, ssid)
                        == DirectConfig.ReceiverPlan.P2P_THEN_SPECIFIER) {
            directP2pTried = true;
            setDirectRecvStatus("正在加入 Wi-Fi Direct 组 " + ssid + "…",
                    Theme.TEXT_DIM);
            try {
                directP2pJoin = DirectHotspot.joinP2p(this, ssid, pass,
                        new DirectHotspot.JoinListener() {
                            @Override public void onJoined(
                                    android.net.Network network,
                                    String gatewayGuess) {
                                onDirectJoined(ssid, gatewayGuess, true);
                            }

                            @Override public void onJoinFailed(
                                    final String message) {
                                AppLog.w("direct", "Wi-Fi Direct 加入失败，回退热点方式: "
                                        + message);
                                ui.post(new Runnable() {
                                    @Override public void run() {
                                        setDirectRecvStatus(
                                                "Wi-Fi Direct 加入失败（" + message
                                                        + "），改用热点方式重试…",
                                                Theme.TEXT_DIM);
                                        joinDirectReceiverNow(ssid, pass, false);
                                    }
                                });
                            }

                            @Override public void onLost() { }
                        });
            } catch (Exception e) {
                String msg = DirectConfig.joinFailureText(e);
                AppLog.w("direct", "Wi-Fi Direct 加入异常，回退热点方式: " + msg);
                setDirectRecvStatus(msg + "，改用热点方式重试…", Theme.TEXT_DIM);
                joinDirectReceiverNow(ssid, pass, false);
            }
            return;
        }
        setDirectRecvStatus("正在加入热点 " + ssid + "（系统弹窗请确认）…", Theme.TEXT_DIM);
        try {
            directJoinCallback = DirectHotspot.join(this, ssid, pass, wpa3,
                    new DirectHotspot.JoinListener() {
                        @Override public void onJoined(
                                final android.net.Network network,
                                final String gatewayGuess) {
                            onDirectJoined(ssid, gatewayGuess, false);
                        }

                        @Override public void onJoinFailed(final String message) {
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    if (!directJoinRetriedWpa3 && !wpa3
                                            && !DirectConfig.joinFailedForPermission(message)) {
                                        // Sender may be WPA3-only (e.g. 6GHz):
                                        // retry once with the SAE specifier.
                                        directJoinRetriedWpa3 = true;
                                        setDirectRecvStatus(
                                                "WPA2 加入失败，改用 WPA3 重试…",
                                                Theme.TEXT_DIM);
                                        joinDirectReceiverNow(ssid, pass, true);
                                        return;
                                    }
                                    leaveDirectReceiver();
                                    AppLog.w("direct", message);
                                    setDirectRecvStatus(message, Theme.AMBER);
                                    toast(message);
                                }
                            });
                        }

                        @Override public void onLost() {
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    if (pull == null) {
                                        leaveDirectReceiver();
                                        setDirectRecvStatus(
                                                "热点连接已断开，可重新连接。", Theme.AMBER);
                                    }
                                }
                            });
                        }
                    });
        } catch (Exception e) {
            String msg = DirectConfig.joinFailureText(e);
            AppLog.w("direct", msg);
            leaveDirectReceiver();
            setDirectRecvStatus(msg, Theme.AMBER);
            toast(msg);
        }
    }

    private void connect(String host, int port, String code, String senderName) {
        if (sceneActive) {
            toast("Scene 测试进行中，与普通会话互斥，请先结束 Scene 测试");
            return;
        }
        sceneFinished = false;
        sceneSending = false;
        if (remoteSessionAlive()) endRemoteSession();
        perTransferDir = null;
        pullRootTarget = null;
        pullStageDir = null;
        pullBundlePkgs = new ArrayList<>();
        pullBundleRestore.set(true);
        pullBundleRestoreActive = false;
        File dest;
        if (rootReceiveReady()) {
            // Root receive: land in app staging first, su-install on success.
            pullRootTarget = prefs.getString("root_dir", "");
            File ext = getExternalFilesDir(null);
            pullStageDir = new File(new File(ext == null ? getFilesDir() : ext, "root-recv"),
                    System.currentTimeMillis() + "-" + System.nanoTime());
            pullStageDir.mkdirs();
            dest = pullStageDir;
            lastLogicalSaveDir = new File(pullRootTarget);
        } else {
            dest = resolveReceiveDir(null);
        }
        TransferEngine.Pull p = new TransferEngine.Pull(host, port, code, dest, deviceName, connSetting, new PullUi());
        p.setRemoteProvider(remoteProvider(false));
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
                // The sender ended a kept session. Without this branch the
                // notice only reached whatever phaseText happened to be live,
                // so a user sitting in the remote browser never found out.
                else if ("remote-ended".equals(phase)) {
                    toast("发送端已断开，远程会话结束");
                    if ("remote".equals(screen)) showHome();
                    else refreshScreen();
                }
                else if ("remote-ready".equals(phase)) {
                    if (phaseText != null) phaseText.setText(detail);
                }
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
        @Override public void onFinished(final boolean ok, final String msg) {
            ui.post(() -> {
                // QR payload may list several sender IPs; if connecting to
                // one failed before the manifest, try the next.
                if (!ok && pull != null && !pull.manifestReady()
                        && !qrHostsLeft.isEmpty()) {
                    String next = qrHostsLeft.poll();
                    AppLog.w("qr", "连接失败，尝试下一个发送端 IP " + next);
                    connect(next, qrPort, qrCode, qrName);
                    return;
                }
                qrHostsLeft.clear();
                if (!sceneSending && (sceneActive || sceneFinished)
                        && pull != null && pull.sceneMode()) {
                    if (ok && pullBundleRestoreActive && pullStageDir != null
                            && !pullBundlePkgs.isEmpty()) {
                        // Scene one-tap apps: install + restore inside the
                        // section state machine, then build the report.
                        restoreAppBundles(msg);
                        return;
                    }
                    if (ok) exportReceived();
                    finishScene(ok, msg, false);
                    return;
                }
                lastResult = msg;
                if (!remoteSessionAlive()) leaveDirectReceiver();
                if (ok && pullBundleRestoreActive && pullStageDir != null) {
                    restoreAppBundles(msg);
                    return;
                }
                if (ok && pullRootTarget != null && pullStageDir != null) {
                    installRootReceived(msg);
                    return;
                }
                if (ok) exportReceived();
                showResult(ok, msg, true);
            });
        }
    }

    /** su-installs the staged receive into the locally preset Root directory. */
    private void installRootReceived(final String baseMsg) {
        final String target = pullRootTarget;
        final File stage = pullStageDir;
        if (phaseText != null) phaseText.setText("正在用 Root 安装到 " + target + " …");
        new Thread(new Runnable() {
            @Override public void run() {
                StringBuilder cmd = new StringBuilder();
                cmd.append("mkdir -p ").append(RootShell.quote(target));
                cmd.append(" && cp -a ").append(RootShell.quote(stage.getAbsolutePath() + "/."))
                        .append(" ").append(RootShell.quote(target + "/"));
                // Make only this transfer's top-level entries world-readable.
                File[] kids = stage.listFiles();
                if (kids != null) {
                    for (File k : kids) {
                        cmd.append(" && chmod -R a+rX ")
                                .append(RootShell.quote(target + "/" + k.getName()));
                    }
                }
                final RootShell.Result r = RootShell.exec(cmd.toString());
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (r.ok()) {
                            SelfTest.cleanup(stage);
                            String msg = baseMsg + "\n已用 Root 安装到 " + target;
                            lastResult = msg;
                            showResult(true, msg, true);
                            pullRootTarget = null;
                            pullStageDir = null;
                        } else {
                            String msg = baseMsg + "\nRoot 安装失败（" + r.describe()
                                    + "），文件保留在暂存目录：" + stage.getAbsolutePath();
                            lastResult = msg;
                            showResult(false, msg, true);
                        }
                    }
                });
            }
        }, "root-install").start();
    }

    /**
     * App-bundle receive, gated by receive privilege mode. Every mode is
     * strictly per app: install this app, immediately place its data
     * directories into position, then the next app.
     * NORMAL = system installer confirmation, then external dirs placed
     * directly when "all files access" is granted (internal cannot be);
     * ADB = silent install + external dirs; ROOT / Shizuku uid0 = all dirs.
     * The bundle tree is kept (staging or save destination) whenever
     * anything was not placed, and its path is reported.
     */
    private void restoreAppBundles(final String baseMsg) {
        if (sceneActive && sceneAppCount > 0
                && sceneAppSkippedPkgs.size() >= sceneAppCount) {
            AppBundle.RestoreResult r = new AppBundle.RestoreResult();
            r.skippedApps = sceneAppSkippedPkgs.size();
            for (String pkg : sceneAppSkippedPkgs) {
                r.lines.add(pkg + "：同版本已安装，整包跳过");
            }
            sceneAppResult = r;
            pullBundleRestoreActive = false;
            pullStageDir = null;
            finishScene(true, baseMsg, false);
            return;
        }
        final File stage = pullStageDir;
        final PrivilegeMode mode = recvMode;
        if (phaseText != null) {
            phaseText.setText(mode == PrivilegeMode.NORMAL
                    ? "正在通过系统安装器逐个安装，装好直接放置数据目录…"
                    : "正在逐个安装应用，装好直接放置数据目录…");
        }
        final AppBundle.Progress progress = new AppBundle.Progress() {
            @Override public void onStage(final String message) {
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (phaseText != null) phaseText.setText(message);
                        if (sceneActive) {
                            sceneStageLabel = message.contains("放置")
                                    ? SceneTest.Stage.RESTORING.label
                                    : SceneTest.Stage.INSTALLING.label;
                            SceneTransferService.update(MainActivity.this,
                                    "Scene 测试 · 接收",
                                    sceneStageLabel + " " + message, -1);
                        }
                    }
                });
            }
        };
        if (sceneActive) {
            sceneStageLabel = SceneTest.Stage.INSTALLING.label;
            SceneTransferService.update(this, "Scene 测试 · 接收",
                    sceneStageLabel, -1);
        }
        new Thread(new Runnable() {
            @Override public void run() {
                final AppBundle.RestoreResult result;
                if (mode == PrivilegeMode.NORMAL) {
                    result = installBundlesNormal(stage, progress);
                } else {
                    String err = privShellError(mode);
                    if (err != null) {
                        result = new AppBundle.RestoreResult();
                        result.allOk = false;
                        result.keepStaging = true;
                        result.lines.add(err + "，未安装、未放置数据目录");
                    } else {
                        java.util.Set<String> only = null;
                        if (sceneActive) {
                            only = new java.util.LinkedHashSet<>(pullBundlePkgs);
                            only.removeAll(sceneAppSkippedPkgs);
                        }
                        result = AppBundle.restoreAll(stage, shellFor(mode), mode,
                                levelFor(mode), progress, only);
                    }
                }
                AppLog.i("app", "应用安装与数据放置结束 · 模式 " + mode
                        + " · " + (result.allOk ? "全部成功" : "有未完成项")
                        + (result.keepStaging ? " · 数据包已保留" : ""));
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (sceneActive) {
                            result.skippedApps = sceneAppSkippedPkgs.size();
                            sceneAppResult = result;
                            pullBundleRestoreActive = false;
                            // Stable staging stays for next session's
                            // file-level diff / resume; do not delete.
                            pullStageDir = null;
                            sceneStageLabel = SceneTest.Stage.VERIFY_DONE.label;
                            finishScene(result.allOk, baseMsg, false);
                            return;
                        }
                        String msg = baseMsg + "\n" + result.text();
                        if (result.allOk && !result.keepStaging) {
                            SelfTest.cleanup(stage);
                            msg += "\n应用已逐个安装，数据目录已直接放到对应位置"
                                    + "（逐应用明细见上）。";
                            lastResult = msg;
                            showResult(true, msg, true);
                            pullStageDir = null;
                            pullBundleRestoreActive = false;
                        } else {
                            msg += "\n未放置的数据包保留在："
                                    + (result.keepPath != null ? result.keepPath
                                            : stage.getAbsolutePath());
                            lastResult = msg;
                            showResult(result.allOk, msg, true);
                            if (result.keepPath != null) {
                                // Bundle tree already moved to the save
                                // destination; staging holds nothing else
                                // we still need.
                                SelfTest.cleanup(stage);
                                pullStageDir = null;
                                pullBundleRestoreActive = false;
                            } else if (result.allOk) {
                                pullStageDir = null;
                                pullBundleRestoreActive = false;
                            }
                        }
                    }
                });
            }
        }, "app-bundle-restore").start();
    }

    /**
     * NORMAL-mode bundle handling, strictly per app: PackageInstaller
     * session (base + splits, user confirms in the system UI), and on
     * success immediately place the external data directories into
     * position when "all files access" is granted. Internal data cannot
     * be placed at this level. Anything not placed keeps the bundle tree,
     * moved to the user-visible save destination with its path reported.
     */
    private AppBundle.RestoreResult installBundlesNormal(
            File stage, AppBundle.Progress progress) {
        AppBundle.RestoreResult result = new AppBundle.RestoreResult();
        List<AppBundle.BundleInfo> bundles;
        try {
            bundles = AppBundle.listBundles(stage);
        } catch (Exception e) {
            result.allOk = false;
            result.keepStaging = true;
            result.lines.add("应用数据包无效：" + e.getMessage());
            return result;
        }
        if (bundles.isEmpty()) {
            result.allOk = false;
            result.lines.add("未找到应用数据包");
            return result;
        }
        final boolean allFiles = Storage.hasAllFilesAccess(this);
        boolean anythingKept = false;
        for (AppBundle.BundleInfo bundle : bundles) {
            if (sceneActive && (!pullBundlePkgs.contains(bundle.meta.pkg)
                    || sceneAppSkippedPkgs.contains(bundle.meta.pkg))) {
                result.skippedApps++;
                continue;
            }
            String label = bundle.meta.label == null || bundle.meta.label.isEmpty()
                    ? bundle.meta.pkg : bundle.meta.label;
            try {
                List<File> apks = bundle.apkFiles();
                if (progress != null) {
                    progress.onStage("正在安装 " + label + "（" + bundle.meta.pkg
                            + "），请在系统安装器中确认…");
                }
                String error = installViaPackageInstaller(bundle.meta.pkg, apks);
                if (error != null) {
                    // Install failed: skip this app's data placement, keep
                    // the bundle, continue with the next app.
                    result.allOk = false;
                    anythingKept = true;
                    result.installFail++;
                    result.restoreFail++;
                    result.lines.add(label + "（" + bundle.meta.pkg + "）：安装失败 - "
                            + error + "；数据目录未放置，数据包保留");
                    continue;
                }
                result.installOk++;
                result.lines.add(label + "（" + bundle.meta.pkg + "）：安装成功"
                        + (apks.size() > 1
                                ? "（含 " + (apks.size() - 1) + " 个 split）" : ""));
                boolean hasExternal = false;
                boolean hasInternal = false;
                for (String dir : AppBundle.DIR_NAMES) {
                    if (!Boolean.TRUE.equals(bundle.meta.dirs.get(dir))) continue;
                    if (PrivilegeMode.isInternalBundleDir(dir)) hasInternal = true;
                    else hasExternal = true;
                }
                boolean placedAny = false;
                boolean notPlacedAny = false;
                if (allFiles && hasExternal) {
                    AppBundle.PlacementResult placed =
                            AppBundle.placeExternalDirsNormal(bundle, progress);
                    placedAny = !placed.placed.isEmpty();
                    notPlacedAny = !placed.notPlaced.isEmpty() || hasInternal;
                    result.lines.addAll(placed.lines);
                    result.lines.add("  已放置：" + (placed.placed.isEmpty()
                            ? "（无外部数据目录）" : joinLines(placed.placed)));
                    if (!placed.notPlaced.isEmpty()) {
                        anythingKept = true;
                        result.lines.add("  未放置：" + joinLines(placed.notPlaced)
                                + "，数据包保留");
                    }
                } else {
                    if (hasExternal) {
                        anythingKept = true;
                        result.lines.add("  未放置：外部数据目录（未授予"
                                + "「所有文件访问」，普通权限写不了 Android/data、"
                                + "obb 等位置；授权后可直接放置，或切 ADB/Root "
                                + "接收），数据包保留");
                    } else {
                        result.lines.add("  已放置：（无外部数据目录）");
                    }
                    if (hasInternal) {
                        anythingKept = true;
                        result.lines.add("  未放置：internal-data/user-de"
                                + "（普通权限放不了内部数据，需 Root 或 "
                                + "Shizuku uid0），数据包保留");
                    }
                    notPlacedAny = hasExternal || hasInternal;
                }
                if (!notPlacedAny) result.restoreOk++;
                else if (placedAny) result.restorePartial++;
                else result.restoreFail++;
            } catch (Exception e) {
                result.allOk = false;
                anythingKept = true;
                result.installFail++;
                result.restoreFail++;
                result.lines.add(label + "（" + bundle.meta.pkg + "）：安装失败 - "
                        + e.getMessage() + "；数据目录未放置，数据包保留");
            }
        }
        if (anythingKept && sceneActive) {
            result.keepStaging = true;
            result.lines.add("  未放置的数据包保留在 Scene 暂存目录："
                    + stage.getAbsolutePath());
        } else if (anythingKept) {
            // Keep the bundle tree where the user can find it.
            try {
                File destRoot = resolveReceiveDir(perTransferDir);
                File src = new File(stage, AppBundle.BUNDLE_ROOT);
                File dst = new File(destRoot, AppBundle.BUNDLE_ROOT);
                File moved = src.isDirectory() ? moveTree(src, dst) : null;
                if (moved != null) {
                    result.keepPath = moved.getAbsolutePath();
                    result.lines.add("  未放置的数据包已保存到 " + result.keepPath);
                } else {
                    result.keepStaging = true;
                }
            } catch (Exception e) {
                result.keepStaging = true;
            }
        }
        return result;
    }

    private static String joinLines(List<String> parts) {
        StringBuilder b = new StringBuilder();
        for (String p : parts) {
            if (b.length() > 0) b.append("；");
            b.append(p);
        }
        return b.toString();
    }

    /** Moves src to dst (renamed on collision); returns actual dst or null. */
    private File moveTree(File src, File dst) {
        if (dst.exists()) {
            dst = new File(dst.getParentFile(),
                    dst.getName() + "-" + System.currentTimeMillis());
        }
        if (src.renameTo(dst)) return dst;
        // Cross-filesystem fallback: copy then delete.
        try {
            copyTree(src, dst);
            SelfTest.cleanup(src);
            return dst;
        } catch (Exception e) {
            return null;
        }
    }

    private void copyTree(File src, File dst) throws Exception {
        if (src.isDirectory()) {
            if (!dst.isDirectory() && !dst.mkdirs()) {
                throw new Exception("无法创建目录 " + dst);
            }
            File[] kids = src.listFiles();
            if (kids != null) {
                for (File k : kids) copyTree(k, new File(dst, k.getName()));
            }
            return;
        }
        InputStream in = new FileInputStream(src);
        try {
            java.io.OutputStream out = new java.io.FileOutputStream(dst);
            try {
                byte[] buf = new byte[128 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            } finally {
                out.close();
            }
        } finally {
            in.close();
        }
        dst.setLastModified(src.lastModified());
    }

    /**
     * One PackageInstaller session for base+splits. Blocks the calling
     * (background) thread until the system reports a result; the user
     * confirmation activity is launched from the result receiver.
     * Returns null on success, an error message otherwise.
     */
    private String installViaPackageInstaller(String pkg, List<File> apks) {
        android.content.pm.PackageInstaller installer =
                getPackageManager().getPackageInstaller();
        android.content.pm.PackageInstaller.SessionParams params =
                new android.content.pm.PackageInstaller.SessionParams(
                        android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        try {
            params.setAppPackageName(pkg);
        } catch (Exception ignored) {
        }
        int sessionId;
        try {
            sessionId = installer.createSession(params);
        } catch (Exception e) {
            return "无法创建安装会话：" + e.getMessage();
        }
        final CountDownLatch done = new CountDownLatch(1);
        final String[] outcome = new String[1];
        final String action = "com.sharebridge.app.INSTALL_RESULT." + sessionId;
        android.content.BroadcastReceiver receiver =
                new android.content.BroadcastReceiver() {
                    @Override public void onReceive(Context context, Intent intent) {
                        int status = intent.getIntExtra(
                                android.content.pm.PackageInstaller.EXTRA_STATUS, -1);
                        if (status == android.content.pm.PackageInstaller
                                .STATUS_PENDING_USER_ACTION) {
                            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                            if (confirm != null) {
                                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                try {
                                    startActivity(confirm);
                                } catch (Exception e) {
                                    outcome[0] = "无法打开系统安装确认：" + e.getMessage();
                                    done.countDown();
                                }
                            }
                            return;
                        }
                        if (status == android.content.pm.PackageInstaller.STATUS_SUCCESS) {
                            outcome[0] = null;
                        } else {
                            String message = intent.getStringExtra(
                                    android.content.pm.PackageInstaller.EXTRA_STATUS_MESSAGE);
                            outcome[0] = message == null
                                    ? "系统安装器状态 " + status : message;
                        }
                        done.countDown();
                    }
                };
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(receiver, new android.content.IntentFilter(action),
                        Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(receiver, new android.content.IntentFilter(action));
            }
        } catch (Exception e) {
            return "无法注册安装结果接收：" + e.getMessage();
        }
        android.content.pm.PackageInstaller.Session session = null;
        try {
            session = installer.openSession(sessionId);
            for (File apk : apks) {
                java.io.OutputStream out =
                        session.openWrite(apk.getName(), 0, apk.length());
                InputStream in = new FileInputStream(apk);
                try {
                    byte[] buf = new byte[128 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    session.fsync(out);
                } finally {
                    in.close();
                    out.close();
                }
            }
            Intent resultIntent = new Intent(action);
            resultIntent.setPackage(getPackageName());
            int flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) {
                flags |= android.app.PendingIntent.FLAG_MUTABLE;
            }
            android.app.PendingIntent pending = android.app.PendingIntent
                    .getBroadcast(this, sessionId, resultIntent, flags);
            session.commit(pending.getIntentSender());
            session.close();
            session = null;
            if (!done.await(10, TimeUnit.MINUTES)) return "等待系统安装确认超时";
            return outcome[0];
        } catch (Exception e) {
            return e.getMessage();
        } finally {
            if (session != null) {
                try { session.abandon(); } catch (Exception ignored) { }
            }
            try { unregisterReceiver(receiver); } catch (Exception ignored) { }
        }
    }

    private void showPullConnecting(String host, String code, String senderName) {
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header(sceneActive ? "Scene 接收 · 连接中" : "接收 · 连接中", () -> {
            if (sceneActive) { cancelScene(); return; }
            if (pull != null) pull.cancel(); leaveDirectReceiver(); showReceive();
        }));
        v.addView(Ui.spacer(this, 40));

        LinearLayout card = Ui.card(this);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.addView(Ui.label(this, "正在握手"));
        card.addView(Ui.spacer(this, 14));
        card.addView(Ui.text(this, senderName, 18, Theme.TEXT, Theme.display()));
        card.addView(Ui.spacer(this, 6));
        card.addView(Ui.mono(this, code == null || code.isEmpty() ? host : host + " : " + code, 12, Theme.TEXT_MUTE));
        v.addView(card);

        v.addView(Ui.spacer(this, 24));
        phaseText = Ui.text(this, "等待发送端批准…", 13, Theme.TEXT_DIM, Theme.body());
        phaseText.setGravity(Gravity.CENTER);
        v.addView(phaseText);

        v.addView(Ui.spacer(this, 26));
        TextView cancel = Ui.ghost(this, "取消");
        cancel.setOnClickListener(x -> {
            if (sceneActive) { cancelScene(); return; }
            if (pull != null) pull.cancel(); leaveDirectReceiver(); showReceive();
        });
        v.addView(cancel);

        swap(v);
    }

    /**
     * One-tap receive-privilege switch from the bundle confirm card (e.g.
     * internal data present but current level cannot place it). Persists
     * like the receive screen selector, re-arms the default-on install+
     * place toggle, and re-renders the confirm card.
     */
    private void switchRecvModeFromConfirm(PrivilegeMode mode) {
        recvMode = mode;
        prefs.edit().putString("recv_privilege", mode.prefValue).apply();
        pullBundleRestore.set(true);
        showConfirm();
    }

    /** Local versionCode for pkg, or -1 when not installed. */
    private long installedVersionCode(String pkg) {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(pkg, 0);
            return Build.VERSION.SDK_INT >= 28
                    ? pi.getLongVersionCode() : pi.versionCode;
        } catch (Exception e) {
            return -1;
        }
    }

    private boolean bundleHasDataDirs(String pkg, List<String> rels,
                                      TransferEngine.Pull p) {
        List<String> all = new ArrayList<>(rels);
        for (String d : p.dirs) all.add(Fmt.unescape(d));
        java.util.Set<String> dirs =
                AppBundle.bundleDirsFromRels(all).get(pkg);
        return dirs != null && !dirs.isEmpty();
    }

    /**
     * Scene app diff at accept time: same-version apps the decision
     * skips are excluded wholesale (no bytes move); the rest transfer
     * at file-level diff granularity in the stable staging dir.
     */
    private void armSceneAppSkip(TransferEngine.Pull p) {
        sceneAppResult = null;
        sceneAppSkippedPkgs.clear();
        sceneAppCount = pullBundlePkgs.size();
        java.util.Map<String, TransferEngine.SceneApp> announced =
                new java.util.HashMap<>();
        for (TransferEngine.SceneApp a : p.sceneApps) announced.put(a.pkg, a);
        List<String> rels = new ArrayList<>();
        for (TransferEngine.Item it : p.items) rels.add(Fmt.unescape(it.rel));
        List<String> prefixes = new ArrayList<>();
        for (String pkg : pullBundlePkgs) {
            TransferEngine.SceneApp a = announced.get(pkg);
            long localVc = installedVersionCode(pkg);
            boolean hasData = a != null ? a.hasDataDirs()
                    : bundleHasDataDirs(pkg, rels, p);
            SceneTest.AppDiff diff = SceneTest.decideApp(localVc >= 0,
                    Math.max(0, localVc), a == null ? 0 : a.versionCode,
                    hasData, sceneSkipSameVersion.get());
            if (SceneTest.appSkipsTransfer(diff)) {
                sceneAppSkippedPkgs.add(pkg);
                prefixes.add(AppBundle.BUNDLE_ROOT + "/" + pkg + "/");
                AppLog.i("scene", "整包跳过应用 " + pkg + " · "
                        + SceneTest.appDiffLabel(diff));
            }
        }
        p.setSceneSkipPrefixes(prefixes);
    }

    private void showConfirm() {
        screen = "confirm";
        clear();
        final TransferEngine.Pull p = pull;
        if (p == null) { showReceive(); return; }
        LinearLayout v = Ui.column(this);
        v.addView(header(sceneActive ? "Scene 接收 · 确认" : "接收 · 确认", () -> {
            if (sceneActive) { p.reject(); cancelScene(); return; }
            p.reject(); leaveDirectReceiver(); showReceive();
        }));
        v.addView(Ui.spacer(this, 26));
        v.addView(Ui.eyebrow(this, "RECEIVE — CONFIRM"));
        v.addView(Ui.spacer(this, 10));

        v.addView(Ui.text(this, p.senderName, 24, Theme.TEXT, Theme.display()));
        v.addView(Ui.spacer(this, 6));
        v.addView(Ui.mono(this, "想要发送 " + p.items.size() + " 个文件 · " + Fmt.bytes(p.total())
                        + (p.dirs.isEmpty() ? "" : " · 含 " + p.dirs.size() + " 个空目录"),
                13, Theme.TEXT_DIM));
        v.addView(Ui.spacer(this, 20));

        LinearLayout list = Ui.card(this);
        int shown = Math.min(p.items.size(), 12);
        for (int i = 0; i < shown; i++) {
            TransferEngine.Item it = p.items.get(i);
            LinearLayout r = Ui.row(this);
            r.setPadding(0, Theme.dp(this, 6), 0, Theme.dp(this, 6));
            TextView n = Ui.text(this, Fmt.unescape(it.rel), 13, Theme.TEXT, Theme.body());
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

        // App-bundle detection: ShareBridgeApp/<pkg>/meta.json in the manifest.
        List<String> rels = new ArrayList<>();
        for (TransferEngine.Item it : p.items) rels.add(Fmt.unescape(it.rel));
        pullBundlePkgs = AppBundle.bundlePackagesFromRels(rels);
        final boolean isBundle = !pullBundlePkgs.isEmpty();
        if (isBundle) {
            // Which data directories the bundles actually carry (empty-dir
            // entries included), so placement limits can be flagged here,
            // before receiving - not after the transfer.
            List<String> dirRels = new ArrayList<>(rels);
            for (String d : p.dirs) dirRels.add(Fmt.unescape(d));
            boolean bundleHasInternal = false;
            boolean bundleHasExternal = false;
            for (java.util.Set<String> dirs
                    : AppBundle.bundleDirsFromRels(dirRels).values()) {
                for (String d : dirs) {
                    if (PrivilegeMode.isInternalBundleDir(d)) bundleHasInternal = true;
                    else bundleHasExternal = true;
                }
            }
            final boolean hasInternal = bundleHasInternal;
            final boolean hasExternal = bundleHasExternal;
            final boolean allFiles = Storage.hasAllFilesAccess(this);

            v.addView(Ui.spacer(this, 16));
            LinearLayout bundle = Ui.card(this);
            bundle.addView(Ui.text(this, sceneActive
                            ? "Scene 一键传输应用" : "应用全数据传输",
                    16, Theme.AMBER, Theme.display()));
            bundle.addView(Ui.spacer(this, 8));
            if (sceneActive) {
                // Manifest-stage per-app diff: transfer or skip, and why.
                java.util.Map<String, TransferEngine.SceneApp> announced =
                        new java.util.HashMap<>();
                for (TransferEngine.SceneApp a : p.sceneApps) {
                    announced.put(a.pkg, a);
                }
                for (String pkg : pullBundlePkgs) {
                    TransferEngine.SceneApp a = announced.get(pkg);
                    long localVc = installedVersionCode(pkg);
                    boolean hasData = a != null ? a.hasDataDirs()
                            : bundleHasDataDirs(pkg, rels, p);
                    SceneTest.AppDiff diff = SceneTest.decideApp(
                            localVc >= 0, Math.max(0, localVc),
                            a == null ? 0 : a.versionCode, hasData,
                            sceneSkipSameVersion.get());
                    String name = a != null && !a.label.isEmpty()
                            ? a.label + "（" + pkg + "）" : pkg;
                    String ver = a == null ? "对方版本未知"
                            : "对方 v" + a.versionName + "（" + a.versionCode + "）"
                                    + (localVc >= 0
                                            ? " · 本机 versionCode " + localVc
                                            : " · 本机未安装");
                    bundle.addView(Ui.text(this, name, 13, Theme.TEXT,
                            Theme.body()));
                    bundle.addView(Ui.mono(this, ver, 11, Theme.TEXT_MUTE));
                    bundle.addView(Ui.text(this, SceneTest.appDiffLabel(diff),
                            12, SceneTest.appSkipsTransfer(diff)
                                    ? Theme.GREEN : Theme.TEXT_DIM,
                            Theme.body()));
                    bundle.addView(Ui.spacer(this, 6));
                }
                bundle.addView(compactToggle(
                        "同版本已安装的应用整包跳过（不传数据差异）",
                        sceneSkipSameVersion, this::showConfirm));
                bundle.addView(Ui.spacer(this, 6));
                bundle.addView(Ui.text(this,
                        "默认关：同版本应用仍按文件级差异传输（相同文件哈希跳过，"
                                + "只传变化文件），保证数据一致；开启后同版本应用"
                                + "整包跳过，速度最快但数据差异不搬。",
                        11, Theme.TEXT_MUTE, Theme.body()));
                bundle.addView(Ui.spacer(this, 8));
            } else {
                for (String pkg : pullBundlePkgs) {
                    bundle.addView(Ui.mono(this, pkg, 12, Theme.TEXT_DIM));
                    bundle.addView(Ui.spacer(this, 2));
                }
            }
            bundle.addView(Ui.spacer(this, 6));
            int recvLevel = levelFor(recvMode);
            String scopeText;
            String toggleLabel;
            if (recvLevel >= 2) {
                scopeText = "接收权限 " + (recvMode == PrivilegeMode.ADB
                        ? "ADB · 外置 Shizuku（uid=0，Root 级）" : "Root")
                        + "：逐个应用先静默安装 APK，装好立即把全部数据目录放到"
                        + "对应位置（obb、Android/data、/data/user/0 等），会覆盖"
                        + "本机同名应用现有数据；覆盖前备份到 "
                        + "/storage/emulated/0/ShareBridgeBackup/。";
                toggleLabel = recvMode == PrivilegeMode.ADB
                        ? "安装后直接放置全部数据（Shizuku Root）"
                        : "安装后直接放置全部数据（Root）";
            } else if (recvLevel == 1) {
                scopeText = "接收权限 ADB：逐个应用先静默安装 APK，装好立即把 "
                        + "obb / Android/data / media 放到对应位置（覆盖前尽力备份）；"
                        + "内部数据（/data/user/0）放不了，保留在暂存目录并报告路径。";
                toggleLabel = "安装后直接放置外部数据（ADB）";
            } else if (allFiles) {
                scopeText = "接收权限普通：逐个应用用系统安装器确认安装，装好立即把 "
                        + "obb / Android/data / media 直接放到对应位置（已授予"
                        + "「所有文件访问」，覆盖前尽力备份）；内部数据"
                        + "（/data/user/0）普通权限放不了，需 Root 或 Shizuku uid0。";
                toggleLabel = "安装后直接放置外部数据（普通）";
            } else {
                scopeText = "接收权限普通：用系统安装器确认安装 APK；未授予"
                        + "「所有文件访问」，外部数据目录（obb / Android/data / "
                        + "media）也无法直接放置，只能保存数据包。授予后即可"
                        + "安装完直接放好；内部数据需 Root 或 Shizuku uid0。";
                toggleLabel = "用系统安装器安装（数据只保存）";
            }
            bundle.addView(Ui.text(this, scopeText, 12, Theme.AMBER, Theme.body()));
            bundle.addView(Ui.spacer(this, 12));

            // Permission shortfall, flagged up front with a one-tap way out.
            boolean internalBlocked = hasInternal && recvLevel < 2;
            boolean externalBlocked = hasExternal && recvLevel == 0 && !allFiles;
            if (internalBlocked || externalBlocked) {
                String warn;
                if (internalBlocked && externalBlocked) {
                    warn = "注意：这批应用含内部数据和外部数据目录，当前权限"
                            + "都放不了。切到 Root 接收（或 ADB · 外置 Shizuku "
                            + "以 Root 运行 uid0）才能安装完直接全部放好；只授权"
                            + "「所有文件访问」也只能放外部目录。";
                } else if (internalBlocked) {
                    warn = "注意：这批应用含内部数据（/data/user/0），当前权限"
                            + "放不了，传完只会保留在暂存目录。切到 Root 接收"
                            + "（或 ADB · 外置 Shizuku 以 Root 运行 uid0）才能"
                            + "安装完直接把内部数据放好。";
                } else {
                    warn = "注意：这批应用含外部数据目录，未授予「所有文件访问」"
                            + "时普通权限放不了。授权后即可安装完直接放好，"
                            + "或切到 ADB / Root 接收。";
                }
                bundle.addView(Ui.text(this, warn, 12, Theme.RED, Theme.body()));
                bundle.addView(Ui.spacer(this, 10));
                LinearLayout switchRow = Ui.row(this);
                if (recvMode != PrivilegeMode.ROOT) {
                    TextView toRoot = Ui.ghost(this, "切到 Root 接收");
                    toRoot.setOnClickListener(x ->
                            switchRecvModeFromConfirm(PrivilegeMode.ROOT));
                    switchRow.addView(toRoot, new LinearLayout.LayoutParams(0,
                            ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                    switchRow.addView(Ui.hspacer(this, 10));
                }
                if (recvMode != PrivilegeMode.ADB) {
                    TextView toAdb = Ui.ghost(this, "切到 ADB 接收");
                    toAdb.setOnClickListener(x ->
                            switchRecvModeFromConfirm(PrivilegeMode.ADB));
                    switchRow.addView(toAdb, new LinearLayout.LayoutParams(0,
                            ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                }
                bundle.addView(switchRow);
                if (externalBlocked && Build.VERSION.SDK_INT >= 30) {
                    bundle.addView(Ui.spacer(this, 8));
                    TextView grant = Ui.ghost(this,
                            "授予「所有文件访问」（授权后可直接放置外部目录）");
                    grant.setOnClickListener(x -> openAllFilesAccessSettings());
                    bundle.addView(grant);
                }
                bundle.addView(Ui.spacer(this, 12));
            }

            boolean privReady = recvMode == PrivilegeMode.NORMAL
                    || (recvMode == PrivilegeMode.ROOT && RootShell.isGranted())
                    || (recvMode == PrivilegeMode.ADB && adbSource == AdbSource.BUILTIN
                            && adbManager().status() == AdbShellManager.Status.CONNECTED)
                    || (recvMode == PrivilegeMode.ADB && adbSource == AdbSource.SHIZUKU
                            && shizukuManager().status()
                                    == ShizukuShellManager.Status.GRANTED);
            if (privReady) {
                bundle.addView(compactToggle(toggleLabel, pullBundleRestore, null));
                bundle.addView(Ui.spacer(this, 6));
                bundle.addView(Ui.text(this,
                        "默认开启：安装完直接把数据目录放到对应位置。"
                                + "关掉则只把数据包文件保存到下方位置，不安装、不放置。",
                        11, Theme.TEXT_MUTE, Theme.body()));
                if (recvMode == PrivilegeMode.ADB && internalBlocked) {
                    // Let the user switch the ADB source to Shizuku (uid0)
                    // without leaving the confirm screen.
                    bundle.addView(Ui.spacer(this, 8));
                    addAdbActions(bundle);
                }
            } else if (recvMode == PrivilegeMode.ROOT) {
                // Toggle stays armed (default on); accepting before granting
                // still falls back to save-only in the accept handler.
                bundle.addView(Ui.text(this,
                        "Root 未授权：现在接收将只保存数据包文件。先请求授权，"
                                + "授权后默认开启「安装后直接放置全部数据」。",
                        12, Theme.TEXT_DIM, Theme.body()));
                bundle.addView(Ui.spacer(this, 10));
                TextView auth = Ui.ghost(this, "请求 Root 授权");
                auth.setOnClickListener(x -> {
                    toast("正在请求 Root 授权…");
                    new Thread(new Runnable() {
                        @Override public void run() {
                            RootShell.probe(true);
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    if (pull != null && pull.manifestReady()) {
                                        if (RootShell.isGranted()) {
                                            pullBundleRestore.set(true);
                                        }
                                        showConfirm();
                                    }
                                }
                            });
                        }
                    }, "bundle-auth").start();
                });
                bundle.addView(auth);
            } else {
                // ADB not connected: offer pair/connect; restore attempt will
                // also auto-connect, so keep the toggle available.
                bundle.addView(compactToggle(toggleLabel, pullBundleRestore, null));
                bundle.addView(Ui.spacer(this, 8));
                addAdbActions(bundle);
            }
            v.addView(bundle);
        }

        v.addView(Ui.spacer(this, 16));
        LinearLayout where = Ui.card(this);
        where.addView(Ui.label(this, "将保存到"));
        where.addView(Ui.spacer(this, 8));
        final boolean rootRecv = pullRootTarget != null && !isBundle;
        final TextView whereText = Ui.mono(this,
                isBundle ? "安装恢复时先落应用暂存区；关闭上方开关则保存到 " + displaySavePath(p)
                        : rootRecv ? "Root 接收 → " + pullRootTarget : displaySavePath(p),
                11, rootRecv ? Theme.AMBER : Theme.TEXT_DIM);
        whereText.setTextIsSelectable(true);
        where.addView(whereText);
        if (rootRecv) {
            where.addView(Ui.spacer(this, 8));
            where.addView(Ui.text(this,
                    "警告：已开启 Root 接收。文件先落应用暂存区，传输成功后用 su 安装到上面的目录（本机预设，对端不能更改）。",
                    11, Theme.AMBER, Theme.body()));
        }
        where.addView(Ui.spacer(this, 10));
        TextView change = Ui.ghost(this, perTransferDir == null ? "本次更改保存位置" : "已选本次目录 · 点击更改");
        if (rootRecv || sceneActive) change.setVisibility(View.GONE);
        change.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View x) {
                pickFolder(REQ_SAVE_ONCE);
            }
        });
        where.addView(change);
        if (!rootRecv && !isBundle && !Storage.hasAllFilesAccess(this)) {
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
            if (isBundle && pullBundleRestore.get()
                    && (recvMode != PrivilegeMode.ROOT || RootShell.isGranted())) {
                // Bundle restore: land in app staging, install + restore after.
                // Takes precedence over the preset Root-receive directory.
                // Scene uses a stable staging dir so file-level diff skip
                // and .part resume hit across sessions.
                File ext = getExternalFilesDir(null);
                File stageBase = new File(ext == null ? getFilesDir() : ext,
                        sceneActive ? "scene-app-stage" : "root-recv");
                pullStageDir = sceneActive ? stageBase : new File(stageBase,
                        System.currentTimeMillis() + "-" + System.nanoTime());
                pullStageDir.mkdirs();
                p.saveDir = pullStageDir;
                pullRootTarget = null;
                pullBundleRestoreActive = true;
                if (sceneActive) armSceneAppSkip(p);
            } else if (isBundle) {
                if (sceneActive) armSceneAppSkip(p);
                // Save-only: normal destination, no Root-receive install either.
                pullBundleRestoreActive = false;
                if (pullRootTarget != null) {
                    pullRootTarget = null;
                    pullStageDir = null;
                    p.saveDir = resolveReceiveDir(perTransferDir);
                }
            }
            p.accept();
            showTransfer(true);
        });
        Ui.press(ok);
        v.addView(ok);
        v.addView(Ui.spacer(this, 10));
        TextView no = Ui.ghost(this, "拒绝");
        no.setOnClickListener(x -> {
            if (sceneActive) { p.reject(); cancelScene(); return; }
            p.reject(); leaveDirectReceiver(); showReceive();
        });
        v.addView(no);

        swap(v);
    }

    // --------------------------------------------------------------- transfer

    private void showTransfer(boolean receiving) {
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header(sceneActive
                ? (receiving ? "Scene 接收中" : "Scene 发送中")
                : (receiving ? "接收中" : "发送中"), () -> {
            if (sceneActive) { cancelScene(); return; }
            if (receiving && pull != null) pull.cancel();
            if (!receiving && share != null) { share.cancel(); closeSendShell(); }
            stopDirectSenderAsync();
            leaveDirectReceiver();
            showHome();
        }));
        v.addView(Ui.spacer(this, 16));

        LinearLayout sheet = Ui.darkCard(this);
        dial = new DialView(this);
        dial.setLayoutParams(Ui.lpMatch(Theme.dp(this, 260)));
        dial.setState(0f, "0%", receiving ? "接收" : "发送");
        sheet.addView(dial);

        LinearLayout meta = Ui.row(this);
        meta.setGravity(Gravity.CENTER);
        speedText = Ui.mono(this, "—", 14, Theme.NEON);
        meta.addView(speedText);
        meta.addView(Ui.hspacer(this, 14));
        TextView sep = Ui.text(this, "·", 14, Theme.DARK_DIM, Theme.body());
        meta.addView(sep);
        meta.addView(Ui.hspacer(this, 14));
        etaText = Ui.mono(this, "—", 14, Theme.DARK_DIM);
        meta.addView(etaText);
        sheet.addView(meta);

        String linkLabel = null;
        if (!receiving && directSession != null) {
            linkLabel = directSession.linkLabel();
        } else if (receiving && directBound && directJoinedSsid != null) {
            linkLabel = "Direct · 已连接热点 " + directJoinedSsid;
        }
        if (linkLabel != null) {
            sheet.addView(Ui.spacer(this, 8));
            TextView link = Ui.mono(this, linkLabel, 11, Theme.DARK_DIM);
            link.setGravity(Gravity.CENTER);
            sheet.addView(link);
        }

        sheet.addView(Ui.spacer(this, 18));
        segBar = new SegmentBar(this);
        segBar.setOnDark(true);
        segBar.setLayoutParams(Ui.lpMatch(Theme.dp(this, 8)));
        sheet.addView(segBar);

        sheet.addView(Ui.spacer(this, 14));
        phaseText = Ui.text(this, "准备中…", 12, Theme.DARK_DIM, Theme.mono());
        phaseText.setGravity(Gravity.CENTER);
        sheet.addView(phaseText);
        v.addView(sheet);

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
        filePctText = Ui.mono(this, "0%", 13, Theme.ACCENT_DEEP);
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
        TextView remoteBtn = Ui.button(this, "远程文件（浏览对方目录）",
                Theme.ACCENT, 0xFFFFFFFF);
        remoteBtn.setOnClickListener(x -> openRemoteBrowser());
        Ui.press(remoteBtn);
        v.addView(remoteBtn);
        v.addView(Ui.spacer(this, 10));
        TextView cancel = Ui.ghost(this, sceneActive
                ? "取消 Scene 测试（保留 .part 可续传）"
                : receiving ? "取消接收" : "取消发送");
        cancel.setOnClickListener(x -> {
            if (sceneActive) { cancelScene(); return; }
            if (receiving && pull != null) pull.cancel();
            if (!receiving && share != null) { share.cancel(); closeSendShell(); }
            stopDirectSenderAsync();
            leaveDirectReceiver();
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
                    if (sceneActive) {
                        long total = receiving
                                ? (pull == null ? 0 : pull.total())
                                : (share == null ? 0 : share.total());
                        long done = st.bytes.get();
                        int pct = total <= 0 ? -1
                                : (int) Math.min(100, done * 100 / total);
                        if (phaseText != null) {
                            phaseText.setText(sceneStageLabel + " · "
                                    + Fmt.speed(sp) + " · " + Fmt.pct(done, total));
                        }
                        SceneTransferService.update(MainActivity.this,
                                receiving ? "Scene 测试 · 接收" : "Scene 测试 · 发送",
                                sceneStageLabel + " · " + Fmt.speed(sp)
                                        + " · " + Fmt.bytes(done) + " / "
                                        + Fmt.bytes(total),
                                pct);
                    } else if (phaseText != null && activeItems.size() > 1) {
                        int done = 0;
                        for (TransferEngine.Item it : activeItems) if (it.verified) done++;
                        if (done > 0) phaseText.setText(done + " / " + activeItems.size() + " 个已完成");
                    }
                }
                ui.postDelayed(this, sceneActive ? 1000 : 220);
            }
        };
        ui.postDelayed(ticker, sceneActive ? 1000 : 220);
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
        if (phaseText != null && conns > 0 && !sceneActive) {
            phaseText.setText(conns + " 条连接并行传输");
        }
    }

    // ----------------------------------------------------------------- result

    private void showResult(boolean ok, String msg, boolean receiving) {
        stopTicker();
        boolean keepRemote = remoteSessionAlive();
        if (!keepRemote) {
            stopDirectSenderAsync();
            leaveDirectReceiver();
        }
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

        if (ok && receiving && pullBundlePkgs.isEmpty()) {
            v.addView(Ui.spacer(this, 18));
            LinearLayout where = Ui.card(this);
            where.addView(Ui.label(this, "保存目录"));
            where.addView(Ui.spacer(this, 8));
            final String dir = pull == null ? saveRoot
                    : (pullRootTarget != null ? pullRootTarget : pull.saveDir.getAbsolutePath());
            where.addView(Ui.mono(this, dir, 11, Theme.TEXT_DIM));
            where.addView(Ui.spacer(this, 12));
            TextView open = Ui.ghost(this, "打开目录");
            open.setOnClickListener(x -> openPath(dir));
            where.addView(open);
            v.addView(where);
        }

        if (keepRemote) {
            v.addView(Ui.spacer(this, 18));
            LinearLayout remoteCard = Ui.card(this);
            remoteCard.addView(Ui.label(this, "远程文件"));
            remoteCard.addView(Ui.spacer(this, 8));
            RemoteFiles.Peer peer = currentPeerRemote();
            remoteCard.addView(Ui.text(this,
                    "连接保持中：可互相浏览、下载、上传对方"
                            + (peer == null ? "" : "（" + peer.label + "）")
                            + "可访问的目录，不再逐项确认。",
                    12, Theme.TEXT_DIM, Theme.body()));
            remoteCard.addView(Ui.spacer(this, 12));
            TextView openRemote = Ui.button(this, "打开远程文件",
                    Theme.ACCENT, 0xFFFFFFFF);
            openRemote.setOnClickListener(x -> openRemoteBrowser());
            Ui.press(openRemote);
            remoteCard.addView(openRemote);
            remoteCard.addView(Ui.spacer(this, 10));
            TextView endBtn = Ui.ghost(this, "结束会话（断开连接）");
            endBtn.setOnClickListener(x -> {
                endRemoteSession();
                showHome();
            });
            remoteCard.addView(endBtn);
            v.addView(remoteCard);
        }

        v.addView(Ui.spacer(this, 30));
        TextView again = Ui.button(this, keepRemote ? "返回首页（保持连接）" : "返回首页",
                Theme.SURFACE_HI, Theme.TEXT);
        again.setOnClickListener(x -> showHome());
        Ui.press(again);
        v.addView(again);

        if (!keepRemote) {
            share = null;
            pull = null;
        }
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

    /**
     * Copies received files into the shared Downloads collection (API 29+),
     * recursing so folder structure survives in RELATIVE_PATH. Root receives
     * never come through here (they install via su instead).
     */
    private void exportReceived() {
        TransferEngine.Pull p = pull;
        if (p == null || Build.VERSION.SDK_INT < 29) return;
        if (pullRootTarget != null || pullBundleRestoreActive) return;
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
                    exportTree(root, root, rel);
                } catch (Exception ignored) {
                }
            }
        }, "export").start();
    }

    private void exportTree(File root, File dir, String relBase) throws Exception {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) {
                exportTree(root, f, relBase);
                continue;
            }
            if (!f.isFile() || f.getName().endsWith(".part")) continue;
            // Preserve the sub-directory structure under the export root.
            String parentRel = "";
            File parent = f.getParentFile();
            if (parent != null && !parent.equals(root)) {
                String rp = root.getAbsolutePath();
                String pp = parent.getAbsolutePath();
                if (pp.startsWith(rp + "/")) parentRel = pp.substring(rp.length() + 1);
            }
            String relPath = parentRel.isEmpty() ? relBase : relBase + "/" + parentRel;
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Downloads.DISPLAY_NAME, f.getName());
            cv.put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream");
            cv.put(MediaStore.Downloads.RELATIVE_PATH, relPath);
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
    }


    // ---------------------------------------------------------- Scene test
    //
    // 独立板块，完全对标 Scene FastShare 供实测（参数见 SceneTest）。
    // 不影响普通发送/接收默认行为；与普通会话互斥；共用协议 v2 配对
    // 批准与远程互读。发送复用待发送列表，接收落盘 Downloads/ShareBridge。

    private boolean sceneActive;
    private boolean sceneSending;
    private boolean sceneFinished;
    private int sceneBandwidth;
    private String scenePassphrase = "";
    private String sceneStageLabel = "";
    private String sceneReportText;
    private boolean pickerReturnScene;
    /** Scene app transfer: skip same-version apps wholesale (opt-in). */
    private final java.util.concurrent.atomic.AtomicBoolean sceneSkipSameVersion =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    /** Outcome of the scene app install/restore, folded into the report. */
    private AppBundle.RestoreResult sceneAppResult;
    private int sceneAppCount;
    private final java.util.Set<String> sceneAppSkippedPkgs =
            new java.util.LinkedHashSet<>();
    /** Passphrase inputs shown in both the send and receive cards; kept
     *  in sync so whichever card the user is looking at has the 暗号 box
     *  right there (previously it sat in a separate card far above the
     *  receive card, and users typed the 暗号 into the 热点名 box). */
    private final java.util.List<EditText> scenePassBoxes =
            new java.util.ArrayList<>();
    private boolean scenePassSyncing;
    private EditText sceneSsidBox;

    private boolean sceneMutexBlocked() {
        if (remoteSessionAlive()) {
            toast("已有保持中的远程会话，请先结束会话再开始 Scene 测试");
            return true;
        }
        if (share != null || pull != null) {
            toast("已有传输会话进行中，Scene 测试与普通会话互斥");
            return true;
        }
        return false;
    }

    private void showSceneTest() {
        screen = "scene";
        clear();
        scenePassBoxes.clear();
        sceneSsidBox = null;
        LinearLayout v = Ui.column(this);
        v.addView(header("Scene 测试 · 实验/对标", this::showHome));
        v.addView(Ui.spacer(this, 26));
        v.addView(Ui.eyebrow(this, "03 — SCENE TEST"));
        v.addView(Ui.spacer(this, 10));
        v.addView(Ui.text(this, "Scene 测试", 28, Theme.TEXT, Theme.display()));
        v.addView(Ui.spacer(this, 8));
        v.addView(Ui.text(this,
                "实验板块：参数完全对标 Scene FastShare（Direct 热点、5GHz、WPA2、"
                        + "8 workers 拉取、只传差异、可续传），供两台设备实测对比。"
                        + "不改变普通发送/接收的默认行为；与普通会话互斥。",
                13, Theme.TEXT_DIM, Theme.body()));
        v.addView(Ui.spacer(this, 8));
        v.addView(Ui.text(this,
                "提示：发送端需要关闭 Wi-Fi 和蓝牙，热点才能达到全速；两台靠近。",
                12, Theme.AMBER, Theme.body()));

        if (sceneActive) {
            v.addView(Ui.spacer(this, 16));
            LinearLayout running = Ui.card(this);
            running.addView(Ui.label(this, "Scene 测试进行中"));
            running.addView(Ui.spacer(this, 8));
            running.addView(Ui.text(this,
                    (sceneSending ? "发送" : "接收") + " · " + sceneStageLabel
                            + "。离开界面也会继续传（前台服务保活）。",
                    12, Theme.TEXT_DIM, Theme.body()));
            running.addView(Ui.spacer(this, 12));
            TextView open = Ui.button(this, "打开传输页", Theme.ACCENT, 0xFFFFFFFF);
            open.setOnClickListener(x -> {
                if (sceneSending && share != null) showTransfer(false);
                else if (!sceneSending && pull != null) showTransfer(true);
                else toast("会话正在建立…");
            });
            Ui.press(open);
            running.addView(open);
            running.addView(Ui.spacer(this, 10));
            TextView cancel = Ui.ghost(this, "取消 Scene 测试");
            cancel.setOnClickListener(x -> cancelScene());
            running.addView(cancel);
            v.addView(running);
        }

        // 对标参数表：逐项明示 Scene 值。
        v.addView(Ui.spacer(this, 16));
        LinearLayout params = Ui.card(this);
        params.addView(Ui.label(this, "对标参数（默认值即 Scene 值）"));
        params.addView(Ui.spacer(this, 10));
        for (String[] row : SceneTest.parameterRows()) {
            params.addView(specRow(row[0], row[1]));
        }
        v.addView(params);

        // 带宽：发送方向用。暗号输入在发送/接收两卡顶部各一份并同步，
        // 避免用户在接收卡只看到热点名框、把暗号填错框。
        v.addView(Ui.spacer(this, 16));
        LinearLayout cfg = Ui.card(this);
        cfg.addView(Ui.text(this, "带宽", 15, Theme.TEXT, Theme.display()));
        cfg.addView(Ui.spacer(this, 10));
        cfg.addView(Ui.label(this, "带宽（Scene：Auto 默认，解析回退 80MHz）"));
        cfg.addView(Ui.spacer(this, 8));
        ChoiceRow bwRow = new ChoiceRow(this, SceneTest.BANDWIDTH_LABELS,
                SceneTest.bandwidthIndex(sceneBandwidth));
        bwRow.setOnPick(new ChoiceRow.OnPick() {
            @Override public void onPick(int index, String label) {
                sceneBandwidth = SceneTest.bandwidthFromIndex(index);
                prefs.edit().putInt("scene_bandwidth", sceneBandwidth).apply();
            }
        });
        cfg.addView(bwRow);
        cfg.addView(Ui.spacer(this, 8));
        cfg.addView(Ui.text(this,
                "带宽尽力真下发：特权档先试隐藏 SoftApConfiguration 指定信道/带宽，"
                        + "再用 cmd wifi -b 5 -f 请求 DFS 信道；cmd wifi 无带宽参数，"
                        + "失败或宽度不可控时明示回退系统决定，不假装已强制。"
                        + "普通档 P2P 请求 5GHz，信道/带宽由系统决定。",
                11, Theme.TEXT_MUTE, Theme.body()));
        v.addView(cfg);

        // 发送方向：复用待发送列表。
        v.addView(Ui.spacer(this, 16));
        v.addView(privilegeCard(true, this::showSceneTest));
        v.addView(Ui.spacer(this, 16));
        LinearLayout sendCard = Ui.card(this);
        sendCard.addView(Ui.text(this, "Scene 发送", 15, Theme.TEXT, Theme.display()));
        sendCard.addView(Ui.spacer(this, 12));
        addScenePassphraseField(sendCard);
        sendCard.addView(Ui.spacer(this, 12));
        long pickedTotal = 0;
        for (Source src : picked) pickedTotal += src.size();
        sendCard.addView(Ui.text(this,
                picked.isEmpty()
                        ? "待发送列表为空。在这里选文件，或去发送页选媒体/应用后再回来（共用同一待发送列表）。"
                        : "待发送 " + picked.size() + " 个文件 · " + Fmt.bytes(pickedTotal)
                                + (pickedDirs.isEmpty() ? ""
                                        : " · " + pickedDirs.size() + " 个空目录"),
                12, Theme.TEXT_DIM, Theme.body()));
        sendCard.addView(Ui.spacer(this, 12));
        LinearLayout pickRow = Ui.row(this);
        TextView pickFile = Ui.button(this, "选择文件", Theme.SURFACE_HI, Theme.TEXT);
        pickFile.setOnClickListener(x -> { pickerReturnScene = true; openPicker(); });
        Ui.press(pickFile);
        pickRow.addView(pickFile, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        pickRow.addView(Ui.hspacer(this, 10));
        TextView pickDir = Ui.button(this, "选择文件夹", Theme.SURFACE_HI, Theme.TEXT);
        pickDir.setOnClickListener(x -> { pickerReturnScene = true; openFolderPicker(); });
        Ui.press(pickDir);
        pickRow.addView(pickDir, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        sendCard.addView(pickRow);
        sendCard.addView(Ui.spacer(this, 10));
        // One-tap app transfer, Scene style: same picker, same bundle,
        // but carried by the Scene session below.
        java.util.Set<String> pickedApps = new java.util.LinkedHashSet<>();
        long pickedAppBytes = 0;
        for (Source src : picked) {
            String pkg = AppBundle.bundlePackageOfRel(src.relPath());
            if (pkg != null) pickedApps.add(pkg);
            if (src.relPath().startsWith(AppBundle.BUNDLE_ROOT + "/")) {
                pickedAppBytes += src.size();
            }
        }
        int sendLevel = levelFor(sendMode);
        String sceneAppLabel = sendLevel >= 2 ? "一键传输应用（全数据）"
                : sendLevel == 1 ? "一键传输应用（安装包+外部数据）"
                : "一键传输应用（安装包）";
        TextView pickApp = Ui.button(this, pickedApps.isEmpty()
                        ? sceneAppLabel
                        : sceneAppLabel + " · 已选 " + pickedApps.size()
                                + " 个应用 · 预估 " + Fmt.bytes(pickedAppBytes),
                Theme.ACCENT, 0xFFFFFFFF);
        pickApp.setOnClickListener(x -> {
            pickerReturnScene = true;
            showAppPicker();
        });
        Ui.press(pickApp);
        sendCard.addView(pickApp);
        sendCard.addView(Ui.spacer(this, 8));
        sendCard.addView(Ui.text(this,
                "当前发送档位（" + sendMode.label + "）能搬："
                        + PrivilegeMode.appTransferScope(sendLevel)
                        + "。缓存默认不含，添加前停止应用默认开（选择器内可改）；"
                        + "接收端同版本应用只传差异文件，装好立刻还原数据。",
                11, Theme.TEXT_MUTE, Theme.body()));
        sendCard.addView(Ui.spacer(this, 10));
        TextView goSend = Ui.button(this, "开始 Scene 发送（开 Direct 热点）",
                Theme.ACCENT, 0xFFFFFFFF);
        goSend.setOnClickListener(x -> startSceneSend());
        Ui.press(goSend);
        sendCard.addView(goSend);
        v.addView(sendCard);

        // 接收方向：暗号派生热点，落盘 Downloads/ShareBridge。
        v.addView(Ui.spacer(this, 16));
        v.addView(privilegeCard(false, this::showSceneTest));
        v.addView(Ui.spacer(this, 16));
        LinearLayout recvCard = Ui.card(this);
        recvCard.addView(Ui.text(this, "Scene 接收", 15, Theme.TEXT, Theme.display()));
        recvCard.addView(Ui.spacer(this, 8));
        recvCard.addView(Ui.text(this,
                "填与发送端相同的暗号即可：热点名/密码自动派生，加入后自动发现并连接"
                        + "（发送端仍需批准你的设备）。文件落盘 Downloads/ShareBridge，"
                        + "同名同大小同哈希自动跳过，中断后重连只补缺失 chunk。"
                        + "对方发应用时在这里一键完成：校验差异、传输、逐个安装、"
                        + "装好立刻还原数据目录与软链，当前接收档位（"
                        + recvMode.label + "）能还原："
                        + PrivilegeMode.appTransferScope(levelFor(recvMode))
                        + (recvMode == PrivilegeMode.NORMAL
                                ? "；普通档安装需在系统安装器逐个确认。" : "。"),
                12, Theme.TEXT_DIM, Theme.body()));
        recvCard.addView(Ui.spacer(this, 12));
        addScenePassphraseField(recvCard);
        recvCard.addView(Ui.spacer(this, 14));
        recvCard.addView(Ui.label(this,
                "热点名（可选，一般留空；仅发送端回退系统热点时按其屏幕填）"));
        recvCard.addView(Ui.spacer(this, 8));
        sceneSsidBox = directInput("一般留空，勿填暗号", "", false);
        recvCard.addView(sceneSsidBox);
        recvCard.addView(Ui.spacer(this, 12));
        TextView goRecv = Ui.button(this, "开始 Scene 接收（加入热点）",
                Theme.ACCENT, 0xFFFFFFFF);
        goRecv.setOnClickListener(x -> startSceneReceive());
        Ui.press(goRecv);
        recvCard.addView(goRecv);
        v.addView(recvCard);

        if (sceneReportText != null) {
            v.addView(Ui.spacer(this, 16));
            LinearLayout last = Ui.card(this);
            last.addView(Ui.label(this, "上次 Scene 测试报告"));
            last.addView(Ui.spacer(this, 8));
            TextView rep = Ui.mono(this, sceneReportText, 11, Theme.TEXT_DIM);
            rep.setTextIsSelectable(true);
            last.addView(rep);
            last.addView(Ui.spacer(this, 10));
            TextView copy = Ui.ghost(this, "复制测试报告");
            copy.setOnClickListener(x -> copySceneReport());
            last.addView(copy);
            v.addView(last);
        }

        swap(v);
    }

    private void copySceneReport() {
        if (sceneReportText == null) return;
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText(
                    "ShareBridge Scene 测试报告", sceneReportText));
            toast("测试报告已复制");
        } catch (Exception e) {
            toast("复制失败：" + e.getMessage());
        }
    }

    /** One synced 暗号 input + live status line, added at the top of both
     *  the send and receive cards. Editing either updates the shared
     *  value, persists it, mirrors into the other box and refreshes the
     *  character count / derived hotspot preview. */
    private void addScenePassphraseField(LinearLayout card) {
        card.addView(Ui.label(this, "暗号（两端相同，4–10 字，发送/接收共用）"));
        card.addView(Ui.spacer(this, 8));
        final EditText box = directInput("如 ab12（两端填一样）",
                scenePassphrase, false);
        card.addView(box);
        final TextView status = Ui.text(this, "", 11, Theme.TEXT_MUTE,
                Theme.body());
        card.addView(Ui.spacer(this, 6));
        card.addView(status);
        scenePassBoxes.add(box);
        final Runnable refresh = new Runnable() {
            @Override public void run() {
                String pass = box.getText().toString().trim();
                status.setText(SceneTest.passphraseStatus(pass));
                status.setTextColor(SceneTest.passphraseError(pass) == null
                        ? Theme.TEXT_MUTE : Theme.AMBER);
            }
        };
        box.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence c, int a, int b, int d) { }
            @Override public void onTextChanged(CharSequence c, int a, int b, int d) { }
            @Override public void afterTextChanged(android.text.Editable e) {
                if (scenePassSyncing) { refresh.run(); return; }
                String pass = e.toString().trim();
                scenePassphrase = pass;
                prefs.edit().putString("scene_passphrase", pass).apply();
                scenePassSyncing = true;
                try {
                    for (EditText other : scenePassBoxes) {
                        if (other != box
                                && !other.getText().toString().equals(e.toString())) {
                            other.setText(e.toString());
                            other.setSelection(other.getText().length());
                        }
                    }
                } finally {
                    // A throw here must not latch the guard on: that would
                    // silently turn every later edit into a no-op mirror.
                    scenePassSyncing = false;
                }
                refresh.run();
            }
        });
        refresh.run();
    }

    private String scenePassphraseOrToast() {
        String pass = scenePassphrase == null ? "" : scenePassphrase.trim();
        for (EditText box : scenePassBoxes) {
            String text = box.getText().toString().trim();
            if (!text.isEmpty()) { pass = text; break; }
        }
        String err = SceneTest.passphraseError(pass);
        if (err != null) {
            // The exact confusion from the field: 暗号 typed into the
            // optional 热点名 box while the 暗号 box stayed empty.
            String ssid = sceneSsidBox == null ? ""
                    : sceneSsidBox.getText().toString().trim();
            if (pass.isEmpty() && !ssid.isEmpty()) {
                toast("暗号为空：请填卡片上方的暗号框（热点名框一般留空，"
                        + "不要把暗号填在那里）");
            } else {
                toast(err);
            }
            return null;
        }
        scenePassphrase = pass;
        prefs.edit().putString("scene_passphrase", pass).apply();
        return pass;
    }

    private void requestSceneNotifPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        != PackageManager.PERMISSION_GRANTED) {
            try {
                requestPermissions(
                        new String[]{"android.permission.POST_NOTIFICATIONS"}, 52);
            } catch (Exception ignored) { }
        }
    }

    private void startSceneSend() {
        if (sceneActive) { toast("Scene 测试进行中"); return; }
        if (sceneMutexBlocked()) return;
        final String pass = scenePassphraseOrToast();
        if (pass == null) return;
        if (picked.isEmpty() && pickedDirs.isEmpty()) {
            toast("待发送列表为空，先选文件");
            return;
        }
        if (Build.VERSION.SDK_INT < 26) {
            toast("Scene 发送需要 Android 8.0 以上（Direct 热点）");
            return;
        }
        requestSceneNotifPermission();
        ensureDirectPermissions(new Runnable() {
            @Override public void run() { startSceneSendNow(pass); }
        });
    }

    private void startSceneSendNow(final String pass) {
        sceneAppResult = null;
        sceneAppCount = 0;
        sceneAppSkippedPkgs.clear();
        sceneActive = true;
        sceneSending = true;
        sceneFinished = false;
        sceneStageLabel = SceneTest.Stage.STARTING_AP.label;
        screen = "scene";
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header("Scene 发送 · starting_ap", () -> cancelScene()));
        v.addView(Ui.spacer(this, 40));
        LinearLayout card = Ui.card(this);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.addView(Ui.label(this, "starting_ap"));
        card.addView(Ui.spacer(this, 12));
        phaseText = Ui.text(this, SceneTest.Stage.STARTING_AP.label
                        + "\nDirect 热点 · 5GHz · WPA2 · 带宽 "
                        + SceneTest.bandwidthLabel(sceneBandwidth)
                        + "\n发送端关闭 Wi-Fi 和蓝牙才全速",
                13, Theme.TEXT_DIM, Theme.body());
        phaseText.setGravity(Gravity.CENTER);
        card.addView(phaseText);
        v.addView(card);
        v.addView(Ui.spacer(this, 26));
        TextView cancel = Ui.ghost(this, "取消");
        cancel.setOnClickListener(x -> cancelScene());
        v.addView(cancel);
        swap(v);
        SceneTransferService.start(this, "Scene 测试 · 发送",
                SceneTest.Stage.STARTING_AP.label, -1);

        final PrivilegeMode mode = sendMode;
        final int bw = sceneBandwidth;
        final String ssid = SceneTest.ssidFor(pass);
        final String hotspotPass = SceneTest.hotspotPassword(pass);
        directStartCancelled = false;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    PrivShell shell = null;
                    if (mode != PrivilegeMode.NORMAL) {
                        String err = privShellError(mode);
                        if (err != null) throw new Exception(err);
                        shell = shellFor(mode);
                    }
                    final DirectHotspot.Session session =
                            DirectHotspot.startSenderScene(MainActivity.this,
                                    shell, bw, ssid, hotspotPass);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (directStartCancelled || !sceneActive) {
                                directSession = session;
                                stopDirectSenderAsync();
                                return;
                            }
                            directSession = session;
                            residualSsid = null;
                            beginSceneShare(pass);
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (sceneActive) {
                                finishScene(false,
                                        "热点开启失败：" + e.getMessage(), true);
                            }
                        }
                    });
                }
            }
        }, "scene-direct-start").start();
    }

    private void beginSceneShare(String pass) {
        TransferEngine.Share s;
        try {
            s = new TransferEngine.Share(new ArrayList<>(picked), deviceName,
                    pass, TransferEngine.PORT, new ShareUi());
            s.setDirs(new ArrayList<>(pickedDirs));
            s.setSceneMode(true);
            s.setRemoteProvider(remoteProvider(true));
        } catch (Exception e) {
            finishScene(false, "无法建立会话：" + e.getMessage(), true);
            return;
        }
        share = s;
        stopDiscovery();
        shareThread = new Thread(s, "scene-share");
        shareThread.setDaemon(true);
        shareThread.setPriority(Thread.MAX_PRIORITY - 1);
        shareThread.start();
        sceneStageLabel = SceneTest.Stage.STANDBY.label;
        showSceneWaiting(pass);
    }

    private void showSceneWaiting(String pass) {
        screen = "scene";
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header("Scene 发送 · 等待连接", () -> cancelScene()));
        v.addView(Ui.spacer(this, 26));
        v.addView(Ui.text(this, SceneTest.Stage.STANDBY.label,
                24, Theme.TEXT, Theme.display()));
        v.addView(Ui.spacer(this, 8));
        v.addView(Ui.text(this,
                "接收端打开 ShareBridge → Scene 测试 → 填相同暗号 → 开始 Scene 接收。"
                        + "连接后需要你在这里批准对方设备。发送端关闭 Wi-Fi 和蓝牙才全速。",
                12, Theme.TEXT_DIM, Theme.body()));
        if (directSession != null) {
            v.addView(Ui.spacer(this, 16));
            LinearLayout hs = Ui.darkCard(this);
            hs.setGravity(Gravity.CENTER_HORIZONTAL);
            TextView hsLabel = Ui.label(this, "Direct 热点 · 5GHz · WPA2 · 带宽 "
                    + SceneTest.bandwidthLabel(sceneBandwidth));
            hsLabel.setTextColor(Theme.DARK_DIM);
            hs.addView(hsLabel);
            hs.addView(Ui.spacer(this, 10));
            TextView ssidText = Ui.text(this, directSession.ssid,
                    22, Theme.DARK_TEXT, Theme.mono());
            ssidText.setGravity(Gravity.CENTER);
            hs.addView(ssidText);
            hs.addView(Ui.spacer(this, 6));
            TextView passText = Ui.text(this, "热点密码  " + directSession.passphrase,
                    18, Theme.NEON, Theme.mono());
            passText.setGravity(Gravity.CENTER);
            hs.addView(passText);
            hs.addView(Ui.spacer(this, 8));
            TextView codeText = Ui.mono(this, "暗号（配对码）  " + pass
                            + (SceneTest.passwordWasDerived(pass)
                                    ? " · 热点密码已派生补齐" : ""),
                    12, Theme.DARK_DIM);
            codeText.setGravity(Gravity.CENTER);
            hs.addView(codeText);
            hs.addView(Ui.spacer(this, 10));
            TextView link = Ui.mono(this, directSession.linkLabel(),
                    11, Theme.DARK_DIM);
            link.setGravity(Gravity.CENTER);
            hs.addView(link);
            if (directSession.sceneNote != null
                    && !directSession.sceneNote.isEmpty()) {
                hs.addView(Ui.spacer(this, 8));
                TextView note = Ui.text(this, directSession.sceneNote,
                        11, Theme.DARK_DIM, Theme.body());
                note.setGravity(Gravity.CENTER);
                hs.addView(note);
            }
            String ip = directSession.ip != null
                    ? directSession.ip : Fmt.localIpv4();
            if (ip != null) {
                hs.addView(Ui.spacer(this, 8));
                TextView addr = Ui.mono(this, ip + " : " + TransferEngine.PORT,
                        12, Theme.DARK_DIM);
                addr.setGravity(Gravity.CENTER);
                hs.addView(addr);
            }
            v.addView(hs);
        }
        v.addView(Ui.spacer(this, 20));
        phaseText = Ui.text(this, "等待接收端加入热点并连接…",
                13, Theme.TEXT_DIM, Theme.body());
        phaseText.setGravity(Gravity.CENTER);
        v.addView(phaseText);
        v.addView(Ui.spacer(this, 26));
        TextView cancel = Ui.ghost(this, "取消 Scene 发送");
        cancel.setOnClickListener(x -> cancelScene());
        v.addView(cancel);
        swap(v);
        SceneTransferService.update(this, "Scene 测试 · 发送",
                SceneTest.Stage.STANDBY.label, -1);
    }

    private void startSceneReceive() {
        if (sceneActive) { toast("Scene 测试进行中"); return; }
        if (sceneMutexBlocked()) return;
        final String pass = scenePassphraseOrToast();
        if (pass == null) return;
        if (Build.VERSION.SDK_INT < 29) {
            toast("Android 10 以下请手动连热点后用普通接收");
            return;
        }
        final String override = sceneSsidBox == null ? ""
                : sceneSsidBox.getText().toString().trim();
        requestSceneNotifPermission();
        ensureDirectPermissions(new Runnable() {
            @Override public void run() {
                sceneActive = true;
                sceneSending = false;
                sceneFinished = false;
                sceneStageLabel = SceneTest.Stage.STANDBY.label;
                showSceneReceiveWaiting(pass);
                SceneTransferService.start(MainActivity.this,
                        "Scene 测试 · 接收", "正在加入发送端热点…", -1);
                directJoinRetriedWpa3 = false;
                directP2pTried = false;
                String ssid = override.isEmpty()
                        ? SceneTest.ssidFor(pass) : override;
                joinDirectReceiverNow(ssid,
                        SceneTest.hotspotPassword(pass), false);
            }
        });
    }

    private void showSceneReceiveWaiting(final String pass) {
        screen = "scene";
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header("Scene 接收 · 等待连接", () -> cancelScene()));
        v.addView(Ui.spacer(this, 26));
        v.addView(Ui.text(this, SceneTest.Stage.STANDBY.label,
                24, Theme.TEXT, Theme.display()));
        v.addView(Ui.spacer(this, 8));
        v.addView(Ui.text(this,
                "正在加入发送端热点（系统弹窗请确认），发现会话后自动连接，"
                        + "发送端批准后校验文件差异。落盘 Downloads/ShareBridge。",
                12, Theme.TEXT_DIM, Theme.body()));
        v.addView(Ui.spacer(this, 16));
        LinearLayout card = Ui.card(this);
        directRecvStatus = Ui.text(this, "正在加入热点…",
                13, Theme.TEXT_DIM, Theme.body());
        card.addView(directRecvStatus);
        card.addView(Ui.spacer(this, 10));
        card.addView(Ui.mono(this, "暗号  " + pass + " · 热点 "
                + SceneTest.ssidFor(pass), 12, Theme.TEXT_MUTE));
        v.addView(card);
        v.addView(Ui.spacer(this, 16));
        LinearLayout manual = Ui.card(this);
        manual.addView(Ui.label(this, "手动连接（自动发现失败时）"));
        manual.addView(Ui.spacer(this, 10));
        final EditText hostBox = directInput("发送端 IP（如 192.168.43.1）",
                directGateway == null ? "" : directGateway, false);
        manual.addView(hostBox);
        manual.addView(Ui.spacer(this, 12));
        TextView connect = Ui.button(this, "按暗号连接", Theme.SURFACE_HI, Theme.TEXT);
        connect.setOnClickListener(x -> {
            String h = hostBox.getText().toString().trim();
            if (h.isEmpty()) { toast("请输入发送端 IP"); return; }
            connectScene(h, TransferEngine.PORT, "对端设备");
        });
        Ui.press(connect);
        manual.addView(connect);
        v.addView(manual);
        v.addView(Ui.spacer(this, 26));
        TextView cancel = Ui.ghost(this, "取消 Scene 接收");
        cancel.setOnClickListener(x -> cancelScene());
        v.addView(cancel);
        swap(v);
    }

    private void connectScene(String host, int port, String senderName) {
        if (pull != null) return;
        perTransferDir = null;
        pullRootTarget = null;
        pullStageDir = null;
        pullBundlePkgs = new ArrayList<>();
        pullBundleRestoreActive = false;
        File[] logical = new File[1];
        File dest = Storage.resolve(this,
                Storage.defaultDir().getAbsolutePath(), logical);
        lastLogicalSaveDir = logical[0];
        TransferEngine.Pull p = new TransferEngine.Pull(host, port,
                scenePassphrase, dest, deviceName, SceneTest.WORKERS,
                new PullUi());
        p.setSceneMode(true);
        p.setRemoteProvider(remoteProvider(false));
        pull = p;
        pullThread = new Thread(p, "scene-pull");
        pullThread.setDaemon(true);
        pullThread.setPriority(Thread.MAX_PRIORITY - 1);
        pullThread.start();
        sceneStageLabel = SceneTest.Stage.CONFIRMING.label;
        showPullConnecting(host, scenePassphrase, senderName);
    }

    /** Cancels the scene session and releases hotspot/locks/service. */
    private void cancelScene() {
        directStartCancelled = true;
        if (sceneSending && share != null) {
            share.cancel();
            finishScene(false, "已取消（接收端 .part 位图保留，可续传）", true);
            return;
        }
        if (!sceneSending && pull != null) {
            // Pull normally reports through onFinished, which builds the
            // report; .part + bitmap stay on disk for resume. Cancel
            // during connect suppresses that callback, so guarantee it.
            pull.cancel();
            ui.postDelayed(new Runnable() {
                @Override public void run() {
                    if (sceneActive && !sceneFinished) {
                        finishScene(false,
                                "已取消（.part 位图保留，重连可续传）", false);
                    }
                }
            }, 1500);
            return;
        }
        sceneActive = false;
        SceneTransferService.stop(this);
        stopDirectSenderAsync();
        leaveDirectReceiver();
        closeSendShell();
        startDiscovery();
        showSceneTest();
    }

    private String sceneLinkActual(boolean sending) {
        StringBuilder b = new StringBuilder();
        if (sending && directSession != null) {
            b.append(directSession.description == null ? ""
                    : directSession.description);
            String freq = DirectConfig.frequencyLabel(
                    directSession.frequencyMhz);
            if (freq != null) b.append(" · 实际 ").append(freq);
            else if (directSession.requestedFreqMhz > 0) {
                b.append(" · 请求信道 ").append(directSession.requestedFreqMhz)
                        .append("MHz（ch")
                        .append(SceneTest.channelOfFreq(
                                directSession.requestedFreqMhz))
                        .append("），实际频段/带宽读不到");
            } else {
                b.append(" · 实际频段/信道/带宽读不到");
            }
            if (directSession.ip != null) {
                b.append(" · ").append(directSession.ip);
            }
            return b.toString();
        }
        try {
            WifiManager wm = (WifiManager) getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm != null && wm.getConnectionInfo() != null) {
                android.net.wifi.WifiInfo info = wm.getConnectionInfo();
                int freq = info.getFrequency();
                String label = DirectConfig.frequencyLabel(freq);
                if (label != null) {
                    b.append("实际 ").append(label)
                            .append(" · ch").append(SceneTest.channelOfFreq(freq));
                } else {
                    b.append("实际频段/信道读不到");
                }
                int link = info.getLinkSpeed();
                if (link > 0) b.append(" · 协商速率 ").append(link).append("Mbps");
                b.append(" · 实际带宽读不到（系统未提供）");
                return b.toString();
            }
        } catch (Exception ignored) { }
        return "";
    }

    /** Builds the report, releases scene resources, shows the result page. */
    private void finishScene(boolean ok, String msg, boolean sending) {
        if (sceneFinished) return;
        sceneFinished = true;
        stopTicker();
        SceneTest.Report r = new SceneTest.Report();
        r.sending = sending;
        r.ok = ok;
        r.message = msg == null ? "" : msg;
        r.bandwidthPrefMhz = sceneBandwidth;
        r.workers = SceneTest.WORKERS;
        r.linkActual = sceneLinkActual(sending);
        String degraded = SceneTransferService.degradedNote();
        if (sending && share != null) {
            r.totalBytes = share.total();
            r.movedBytes = share.stats().bytes.get();
            r.skippedBytes = share.sceneSkippedBytes();
            r.resumedBytes = share.sceneResumedBytes();
            r.fileCount = share.items.size();
            r.seconds = share.sceneElapsedSeconds();
            SceneTest.SpeedCurve curve = share.sceneCurve();
            r.peakBps = curve.peakBps();
            long target = Math.max(0, r.totalBytes - r.skippedBytes
                    - r.resumedBytes);
            r.avg10Bps = curve.avgBpsAtFraction(target, 0.10);
            r.avg50Bps = curve.avgBpsAtFraction(target, 0.50);
            r.avg90Bps = curve.avgBpsAtFraction(target, 0.90);
            if (directSession != null) {
                r.bandwidthNote = directSession.sceneNote == null ? ""
                        : directSession.sceneNote;
            }
        } else if (!sending && pull != null) {
            r.totalBytes = pull.total();
            r.movedBytes = pull.sceneMovedBytes();
            r.skippedBytes = pull.sceneSkippedBytes();
            r.resumedBytes = pull.sceneResumedBytes();
            r.fileCount = pull.items.size();
            r.seconds = pull.sceneElapsedSeconds();
            SceneTest.SpeedCurve curve = pull.sceneCurve();
            r.peakBps = curve.peakBps();
            long target = Math.max(0, r.totalBytes - r.skippedBytes
                    - r.resumedBytes);
            r.avg10Bps = curve.avgBpsAtFraction(target, 0.10);
            r.avg50Bps = curve.avgBpsAtFraction(target, 0.50);
            r.avg90Bps = curve.avgBpsAtFraction(target, 0.90);
            r.destDir = lastLogicalSaveDir == null
                    ? Storage.defaultDir().getAbsolutePath()
                    : lastLogicalSaveDir.getAbsolutePath();
            r.bandwidthNote = "接收端不下发带宽，实际宽度由发送端热点决定";
            if (pull.sceneNote() != null && !pull.sceneNote().isEmpty()) {
                degraded = degraded.isEmpty() ? pull.sceneNote()
                        : degraded + "；" + pull.sceneNote();
            }
        }
        if (sending && share != null) {
            r.appCount = share.sceneApps().size();
        } else if (!sending) {
            r.appCount = sceneAppCount;
            if (sceneAppResult != null) {
                r.appInstallOk = sceneAppResult.installOk;
                r.appInstallFail = sceneAppResult.installFail;
                r.appRestoreOk = sceneAppResult.restoreOk;
                r.appRestorePartial = sceneAppResult.restorePartial;
                r.appRestoreFail = sceneAppResult.restoreFail;
                r.appSkipped = sceneAppResult.skippedApps;
                r.appLines = sceneAppResult.text();
            } else if (sceneAppCount > 0) {
                r.appSkipped = sceneAppSkippedPkgs.size();
                r.appLines = "应用数据包已保存，未自动安装还原"
                        + "（确认页开关关闭或权限未就绪）";
            }
        }
        r.degradedNote = degraded;
        sceneReportText = SceneTest.formatReport(r);
        lastResult = sceneReportText;
        AppLog.i("scene", "Scene 测试结束 · " + (ok ? "成功" : "未完成")
                + " · " + msg);
        SceneTransferService.stop(this);
        boolean keepRemote = remoteSessionAlive();
        if (!keepRemote) {
            stopDirectSenderAsync();
            leaveDirectReceiver();
            closeSendShell();
            startDiscovery();
            sceneActive = false;
            share = null;
            pull = null;
        }
        showSceneReport(ok, sending, keepRemote);
    }

    private void showSceneReport(boolean ok, boolean sending,
                                 boolean keepRemote) {
        screen = "scene";
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header("Scene 测试 · 结果", this::showSceneTest));
        v.addView(Ui.spacer(this, 30));
        TextView mark = Ui.text(this, ok ? "✓" : "!", 46,
                ok ? Theme.GREEN : Theme.AMBER, Theme.display());
        mark.setGravity(Gravity.CENTER);
        v.addView(mark);
        v.addView(Ui.spacer(this, 12));
        TextView t = Ui.text(this,
                ok ? "校验完成" : "测试未完成", 22, Theme.TEXT, Theme.display());
        t.setGravity(Gravity.CENTER);
        v.addView(t);
        v.addView(Ui.spacer(this, 20));
        LinearLayout card = Ui.card(this);
        card.addView(Ui.label(this, "测试结果"));
        card.addView(Ui.spacer(this, 10));
        TextView rep = Ui.mono(this, sceneReportText, 12, Theme.TEXT_DIM);
        rep.setTextIsSelectable(true);
        card.addView(rep);
        v.addView(card);
        v.addView(Ui.spacer(this, 16));
        TextView copy = Ui.button(this, "一键复制测试报告",
                Theme.ACCENT, 0xFFFFFFFF);
        copy.setOnClickListener(x -> copySceneReport());
        Ui.press(copy);
        v.addView(copy);
        if (keepRemote) {
            v.addView(Ui.spacer(this, 12));
            LinearLayout remoteCard = Ui.card(this);
            remoteCard.addView(Ui.label(this, "远程文件"));
            remoteCard.addView(Ui.spacer(this, 8));
            remoteCard.addView(Ui.text(this,
                    "连接保持中，可互相浏览、下载、上传；结束会话后释放热点。",
                    12, Theme.TEXT_DIM, Theme.body()));
            remoteCard.addView(Ui.spacer(this, 12));
            TextView openRemote = Ui.button(this, "打开远程文件",
                    Theme.ACCENT, 0xFFFFFFFF);
            openRemote.setOnClickListener(x -> openRemoteBrowser());
            Ui.press(openRemote);
            remoteCard.addView(openRemote);
            remoteCard.addView(Ui.spacer(this, 10));
            TextView endBtn = Ui.ghost(this, "结束会话（断开连接）");
            endBtn.setOnClickListener(x -> {
                endRemoteSession();
                showSceneTest();
            });
            remoteCard.addView(endBtn);
            v.addView(remoteCard);
        }
        v.addView(Ui.spacer(this, 12));
        TextView again = Ui.ghost(this, "返回 Scene 测试板块");
        again.setOnClickListener(x -> showSceneTest());
        v.addView(again);
        v.addView(Ui.spacer(this, 10));
        TextView home = Ui.ghost(this, "返回首页");
        home.setOnClickListener(x -> showHome());
        v.addView(home);
        swap(v);
    }

    // -------------------------------------------------------- remote files

    /**
     * Opens the remote browser for the approved peer. Available once the
     * peer advertised its remote host (sender: after ACCEPT; receiver:
     * right after the manifest, approval already happened).
     */
    private void openRemoteBrowser() {
        RemoteFiles.Peer peer = currentPeerRemote();
        if (peer == null) {
            toast("连接建立后即可远程浏览（等待对方开放）");
            return;
        }
        if (!peer.enabled) {
            toast("对方已关闭「允许远程访问」");
            return;
        }
        // No local allowRemote check here: that switch governs inbound access.
        // Outbound browsing is gated by the peer's own flag (peer.enabled).
        remotePeer = peer;
        remotePath = RemoteFs.homePath(peer.level);
        remoteSelected.clear();
        remoteFilter = "";
        showRemoteBrowser();
        loadRemoteDir(remotePath);
    }

    private void showRemoteBrowser() {
        screen = "remote";
        stopTicker();
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header("远程文件", () -> {
            // Back keeps the session; result/home still offer ending it.
            if (sceneActive && sceneReportText != null) {
                showSceneReport(true, sceneSending, remoteSessionAlive());
            } else if (share != null || pull != null) showResult(true,
                    lastResult == null ? "连接保持中" : lastResult, pull != null);
            else showHome();
        }));
        v.addView(Ui.spacer(this, 14));
        RemoteFiles.Peer peer = remotePeer;
        v.addView(Ui.text(this, peer == null ? "对方设备" : peer.deviceName,
                22, Theme.TEXT, Theme.display()));
        v.addView(Ui.spacer(this, 4));
        v.addView(Ui.text(this, peer == null ? "" : "对方" + peer.label
                        + " · 连接后免确认，上传不覆盖同名文件",
                12, Theme.TEXT_DIM, Theme.body()));
        v.addView(Ui.spacer(this, 12));

        // Breadcrumbs
        HorizontalScrollView crumbScroll = new HorizontalScrollView(this);
        crumbScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout crumbs = Ui.row(this);
        List<String> parts = RemoteFs.breadcrumbs(remotePath);
        for (int i = 0; i < parts.size(); i++) {
            final String target = parts.get(i);
            String label = "/".equals(target) ? "根目录"
                    : target.substring(target.lastIndexOf('/') + 1);
            TextView chip = Ui.chip(this, label,
                    i == parts.size() - 1 ? Theme.ACCENT : Theme.SURFACE_HI);
            chip.setClickable(true);
            chip.setOnClickListener(x -> {
                remotePath = target;
                remoteSelected.clear();
                showRemoteBrowser();
                loadRemoteDir(target);
            });
            crumbs.addView(chip);
            if (i < parts.size() - 1) crumbs.addView(Ui.hspacer(this, 6));
        }
        crumbScroll.addView(crumbs);
        v.addView(crumbScroll);
        v.addView(Ui.spacer(this, 8));
        TextView pathText = Ui.mono(this, remotePath, 11, Theme.TEXT_MUTE);
        pathText.setTextIsSelectable(true);
        v.addView(pathText);
        v.addView(Ui.spacer(this, 12));

        EditText search = new EditText(this);
        search.setHint("搜索当前目录");
        search.setHintTextColor(Theme.TEXT_MUTE);
        search.setTextColor(Theme.TEXT);
        search.setTextSize(14);
        search.setSingleLine(true);
        search.setText(remoteFilter);
        search.setBackground(Theme.roundStroke(this, Theme.BG_ELEV, 12, Theme.LINE, 1));
        int pad = Theme.dp(this, 12);
        search.setPadding(pad, pad, pad, pad);
        search.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                remoteFilter = s.toString();
                renderRemoteRows();
            }
            @Override public void afterTextChanged(android.text.Editable s) { }
        });
        v.addView(search);
        v.addView(Ui.spacer(this, 12));

        LinearLayout actions = Ui.row(this);
        TextView up = Ui.ghost(this, "上一级");
        up.setOnClickListener(x -> {
            String parent = RemoteFs.parentOf(remotePath);
            if (parent == null || (remotePeer != null && remotePeer.level <= 0
                    && !RemoteFs.isWithin(RemoteFs.SHARED_ROOT, parent))) {
                toast("已经是可访问范围的根目录");
                return;
            }
            remotePath = parent;
            remoteSelected.clear();
            showRemoteBrowser();
            loadRemoteDir(parent);
        });
        actions.addView(up, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        actions.addView(Ui.hspacer(this, 8));
        TextView refresh = Ui.ghost(this, "刷新");
        refresh.setOnClickListener(x -> loadRemoteDir(remotePath));
        actions.addView(refresh, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        actions.addView(Ui.hspacer(this, 8));
        TextView upload = Ui.button(this, "上传到此目录", Theme.ACCENT, 0xFFFFFFFF);
        upload.setOnClickListener(x -> showRemoteUploadChoice());
        Ui.press(upload);
        actions.addView(upload, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f));
        v.addView(actions);
        v.addView(Ui.spacer(this, 12));

        remoteStatusText = Ui.mono(this, "", 11, Theme.TEXT_DIM);
        v.addView(remoteStatusText);
        v.addView(Ui.spacer(this, 8));

        LinearLayout card = Ui.card(this);
        remoteListView = Ui.column(this);
        card.addView(remoteListView);
        v.addView(card);
        renderRemoteRows();

        v.addView(Ui.spacer(this, 16));
        TextView download = Ui.button(this, "下载已选", Theme.ACCENT, 0xFFFFFFFF);
        download.setOnClickListener(x -> downloadRemoteSelected());
        Ui.press(download);
        v.addView(download);
        v.addView(Ui.spacer(this, 10));
        TextView cancelBtn = Ui.ghost(this, "取消当前传输");
        cancelBtn.setOnClickListener(x -> {
            remoteCancel.set(true);
            toast("正在取消…");
        });
        v.addView(cancelBtn);
        v.addView(Ui.spacer(this, 10));
        TextView endBtn = Ui.ghost(this, "结束会话（断开连接）");
        endBtn.setOnClickListener(x -> {
            endRemoteSession();
            showHome();
        });
        v.addView(endBtn);

        swap(v);
    }

    private void setRemoteStatus(String text) {
        ui.post(() -> {
            if (remoteStatusText != null) remoteStatusText.setText(text);
        });
    }

    private void loadRemoteDir(final String path) {
        final RemoteFiles.Peer peer = remotePeer;
        if (peer == null) return;
        final int gen = ++remoteGen;
        setRemoteStatus("正在读取 " + path + " …");
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    RemoteFiles.ListResult r = RemoteFiles.list(peer, path);
                    ui.post(() -> {
                        if (gen != remoteGen || !"remote".equals(screen)) return;
                        remoteEntries = r.entries;
                        remotePath = path;
                        setRemoteStatus(r.entries.size() + " 项 · 对方" + r.label);
                        renderRemoteRows();
                    });
                } catch (final Exception e) {
                    ui.post(() -> {
                        if (gen != remoteGen) return;
                        setRemoteStatus("读取失败：" + e.getMessage());
                        toast("远程目录读取失败：" + e.getMessage());
                    });
                }
            }
        }, "remote-list").start();
    }

    private void renderRemoteRows() {
        if (remoteListView == null) return;
        remoteListView.removeAllViews();
        String filter = remoteFilter == null ? "" : remoteFilter.trim().toLowerCase();
        List<RemoteFs.Entry> shown = new ArrayList<>();
        for (RemoteFs.Entry e : remoteEntries) {
            if (filter.isEmpty() || e.name.toLowerCase().contains(filter)) shown.add(e);
        }
        if (shown.isEmpty()) {
            TextView empty = Ui.text(this,
                    remoteEntries.isEmpty() ? "（空目录或尚未加载）" : "没有匹配项",
                    13, Theme.TEXT_MUTE, Theme.body());
            empty.setPadding(0, Theme.dp(this, 10), 0, Theme.dp(this, 10));
            remoteListView.addView(empty);
            return;
        }
        int cap = Math.min(shown.size(), 300);
        for (int i = 0; i < cap; i++) {
            final RemoteFs.Entry e = shown.get(i);
            LinearLayout r = Ui.row(this);
            r.setPadding(0, Theme.dp(this, 9), 0, Theme.dp(this, 9));
            final boolean selected = remoteSelected.contains(e.path);
            TextView check = Ui.text(this, e.isDir ? "▸" : (selected ? "☑" : "☐"),
                    16, selected ? Theme.ACCENT_DEEP : Theme.TEXT_MUTE, Theme.body());
            check.setPadding(0, 0, Theme.dp(this, 10), 0);
            check.setClickable(!e.isDir);
            check.setOnClickListener(x -> {
                if (remoteSelected.contains(e.path)) remoteSelected.remove(e.path);
                else remoteSelected.add(e.path);
                renderRemoteRows();
            });
            r.addView(check);
            TextView icon = Ui.chip(this, e.isDir ? "目录" : fileExtLabel(e.name),
                    e.isDir ? Theme.PASTEL_SAGE : Theme.SURFACE_HI);
            r.addView(icon);
            r.addView(Ui.hspacer(this, 10));
            LinearLayout col = Ui.column(this);
            TextView name = Ui.text(this, e.name + (e.isLink ? "  ↗" : ""),
                    14, Theme.TEXT, Theme.body());
            name.setMaxLines(1);
            name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            col.addView(name);
            String meta = e.isDir ? "目录"
                    : Fmt.bytes(e.size) + (e.mtime > 0
                            ? " · " + new java.text.SimpleDateFormat(
                                    "yyyy-MM-dd HH:mm", java.util.Locale.CHINA)
                                    .format(new java.util.Date(e.mtime)) : "");
            col.addView(Ui.mono(this, meta, 11, Theme.TEXT_MUTE));
            r.addView(col, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            r.setClickable(true);
            r.setOnClickListener(x -> {
                if (e.isDir) {
                    remotePath = e.path;
                    remoteSelected.clear();
                    showRemoteBrowser();
                    loadRemoteDir(e.path);
                } else {
                    List<RemoteFs.Entry> one = new ArrayList<>();
                    one.add(e);
                    downloadRemoteEntries(one);
                }
            });
            remoteListView.addView(r);
            if (i < cap - 1) remoteListView.addView(Ui.hairline(this, Theme.LINE_SOFT));
        }
        if (shown.size() > cap) {
            TextView more = Ui.mono(this,
                    "仅显示前 " + cap + " 项，用搜索缩小范围（共 " + shown.size() + " 项）",
                    11, Theme.TEXT_MUTE);
            more.setPadding(0, Theme.dp(this, 10), 0, Theme.dp(this, 4));
            remoteListView.addView(more);
        }
        if (!remoteSelected.isEmpty()) {
            setRemoteStatus("已选 " + remoteSelected.size() + " 个文件，点「下载已选」");
        }
    }

    private static String fileExtLabel(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return "文件";
        String ext = name.substring(dot + 1).toUpperCase();
        return ext.length() > 5 ? ext.substring(0, 5) : ext;
    }

    private void downloadRemoteSelected() {
        List<RemoteFs.Entry> sel = new ArrayList<>();
        for (RemoteFs.Entry e : remoteEntries) {
            if (!e.isDir && remoteSelected.contains(e.path)) sel.add(e);
        }
        if (sel.isEmpty()) {
            toast("先勾选要下载的文件（点文件可直接下载单个）");
            return;
        }
        downloadRemoteEntries(sel);
    }

    private void downloadRemoteEntries(final List<RemoteFs.Entry> entries) {
        final RemoteFiles.Peer peer = remotePeer;
        if (peer == null) return;
        if (!remoteBusy.compareAndSet(false, true)) {
            toast("已有远程传输在进行");
            return;
        }
        remoteCancel.set(false);
        new Thread(new Runnable() {
            @Override public void run() {
                int ok = 0;
                String firstError = null;
                File destDir = new File(resolveReceiveDir(null),
                        "Remote/" + (RemoteFs.cleanName(peer.deviceName) == null
                                ? "peer" : RemoteFs.cleanName(peer.deviceName)));
                for (final RemoteFs.Entry e : entries) {
                    if (remoteCancel.get()) break;
                    try {
                        setRemoteStatus("下载 " + e.name + " …");
                        RemoteFiles.download(peer, e, destDir,
                                new RemoteFiles.Progress() {
                                    @Override public void onProgress(
                                            long done, long total, double bps) {
                                        setRemoteStatus("下载 " + e.name + " · "
                                                + Fmt.pct(done, total) + " · "
                                                + Fmt.speed(bps));
                                    }
                                }, remoteCancel);
                        ok++;
                    } catch (Exception ex) {
                        if (firstError == null) firstError = ex.getMessage();
                    }
                }
                final int fOk = ok;
                final String fErr = firstError;
                final String destPath = destDir.getAbsolutePath();
                remoteBusy.set(false);
                ui.post(() -> {
                    remoteSelected.clear();
                    renderRemoteRows();
                    if (fErr == null && !remoteCancel.get()) {
                        setRemoteStatus("已下载 " + fOk + " 个文件到 " + destPath);
                        toast("下载完成 · " + fOk + " 个文件");
                    } else {
                        setRemoteStatus("下载 " + fOk + "/" + entries.size()
                                + (fErr == null ? "（已取消）" : " · " + fErr));
                        toast("下载未全部完成：" + (fErr == null ? "已取消" : fErr));
                    }
                });
            }
        }, "remote-download").start();
    }

    private void showRemoteUploadChoice() {
        new AlertDialog.Builder(this)
                .setTitle("上传到对方 " + remotePath)
                .setItems(new CharSequence[]{"选择文件", "选择文件夹"},
                        new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int which) {
                                try {
                                    if (which == 0) {
                                        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                                        i.addCategory(Intent.CATEGORY_OPENABLE);
                                        i.setType("*/*");
                                        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                                        startActivityForResult(i, REQ_REMOTE_UPLOAD);
                                    } else {
                                        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                                        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                                                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                                        startActivityForResult(i, REQ_REMOTE_UPLOAD_FOLDER);
                                    }
                                } catch (Exception e) {
                                    toast("没有可用的文件选择器");
                                }
                            }
                        })
                .show();
    }

    private void handleRemoteUploadPick(int req, Intent data) {
        final RemoteFiles.Peer peer = remotePeer;
        if (peer == null) {
            toast("远程会话已结束");
            return;
        }
        final String targetDir = remotePath;
        if (req == REQ_REMOTE_UPLOAD_FOLDER) {
            final Uri tree = data.getData();
            if (tree == null) return;
            try {
                getContentResolver().takePersistableUriPermission(tree,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) { }
            new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        FolderExpander.Result r =
                                FolderExpander.expandTree(getContentResolver(), tree);
                        uploadRemoteSources(peer, r.sources, targetDir);
                    } catch (final Exception e) {
                        ui.post(() -> toast("展开文件夹失败：" + e.getMessage()));
                    }
                }
            }, "remote-upload-expand").start();
            return;
        }
        final List<Source> sources = new ArrayList<>();
        try {
            if (data.getClipData() != null) {
                int n = data.getClipData().getItemCount();
                for (int i = 0; i < n; i++) {
                    sources.add(new Source.FromUri(getContentResolver(),
                            data.getClipData().getItemAt(i).getUri()));
                }
            } else if (data.getData() != null) {
                sources.add(new Source.FromUri(getContentResolver(), data.getData()));
            }
        } catch (Exception e) {
            toast("无法读取所选文件");
            return;
        }
        if (sources.isEmpty()) {
            toast("没有选中任何文件");
            return;
        }
        new Thread(new Runnable() {
            @Override public void run() {
                uploadRemoteSources(peer, sources, targetDir);
            }
        }, "remote-upload").start();
    }

    /** Uploads sources preserving folder rel paths under the target dir. */
    private void uploadRemoteSources(final RemoteFiles.Peer peer,
                                     final List<Source> sources,
                                     final String targetDir) {
        if (!remoteBusy.compareAndSet(false, true)) {
            ui.post(() -> toast("已有远程传输在进行"));
            return;
        }
        remoteCancel.set(false);
        int ok = 0;
        String firstError = null;
        for (final Source src : sources) {
            if (remoteCancel.get()) break;
            try {
                String rel = src.relPath();
                String parent = "";
                int slash = rel.lastIndexOf('/');
                if (slash > 0) parent = rel.substring(0, slash);
                String dir = parent.isEmpty() ? targetDir
                        : ("/".equals(targetDir) ? "/" + parent
                                : targetDir + "/" + parent);
                setRemoteStatus("上传 " + src.name() + " …");
                RemoteFiles.upload(peer, src, dir, new RemoteFiles.Progress() {
                    @Override public void onProgress(long done, long total, double bps) {
                        setRemoteStatus("上传 " + src.name() + " · "
                                + Fmt.pct(done, total) + " · " + Fmt.speed(bps));
                    }
                }, remoteCancel);
                ok++;
            } catch (Exception e) {
                if (firstError == null) firstError = e.getMessage();
            }
        }
        final int fOk = ok;
        final String fErr = firstError;
        remoteBusy.set(false);
        ui.post(() -> {
            if (fErr == null && !remoteCancel.get()) {
                setRemoteStatus("已上传 " + fOk + " 个文件到对方 " + targetDir);
                toast("上传完成 · " + fOk + " 个文件");
            } else {
                setRemoteStatus("上传 " + fOk + "/" + sources.size()
                        + (fErr == null ? "（已取消）" : " · " + fErr));
                toast("上传未全部完成：" + (fErr == null ? "已取消" : fErr));
            }
            if ("remote".equals(screen)) loadRemoteDir(remotePath);
        });
    }

    // ------------------------------------------------------------ QR connect

    private Bitmap makeQrBitmap(TransferEngine.Share s) {
        try {
            java.util.List<String> hosts = new ArrayList<>();
            if (directSession != null && directSession.ip != null)
                hosts.add(directSession.ip);
            for (Fmt.IfaceAddr ia : Fmt.interfaceIpv4s()) {
                if (!hosts.contains(ia.ip)) hosts.add(ia.ip);
            }
            String payload = ConnectQr.encode(hosts, s.port, s.code(), s.sessionId(),
                    deviceName,
                    directSession != null ? directSession.ssid : null,
                    directSession != null ? directSession.passphrase : null);
            com.google.zxing.common.BitMatrix m = new com.google.zxing.qrcode.QRCodeWriter()
                    .encode(payload, com.google.zxing.BarcodeFormat.QR_CODE, 640, 640);
            Bitmap bmp = Bitmap.createBitmap(640, 640, Bitmap.Config.ARGB_8888);
            for (int y = 0; y < 640; y++) {
                for (int x = 0; x < 640; x++) {
                    bmp.setPixel(x, y, m.get(x, y) ? 0xFF191817 : 0xFFFFFFFF);
                }
            }
            return bmp;
        } catch (Exception e) {
            AppLog.w("qr", "二维码生成失败: " + e.getMessage());
            return null;
        }
    }

    private void ensureCameraThenScan() {
        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.CAMERA)
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
            return;
        }
        showScan();
    }

    private void showScan() {
        screen = "scan";
        clear();
        LinearLayout v = Ui.column(this);
        v.addView(header("接收 · 扫码连接", this::showReceive));
        v.addView(Ui.spacer(this, 20));
        v.addView(Ui.text(this, "扫描发送端等待页上的二维码",
                20, Theme.TEXT, Theme.display()));
        v.addView(Ui.spacer(this, 8));
        v.addView(Ui.text(this,
                "扫码只是省去搜索与输配对码，连接后仍需发送端批准你的设备。"
                        + "Direct 二维码会带热点信息，扫完自动加入热点再连接。",
                13, Theme.TEXT_DIM, Theme.body()));
        v.addView(Ui.spacer(this, 18));
        SurfaceView preview = new SurfaceView(this);
        int size = Theme.dp(this, 320);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        preview.setLayoutParams(lp);
        v.addView(preview);
        v.addView(Ui.spacer(this, 18));
        TextView manual = Ui.ghost(this, "改用手动配对");
        manual.setOnClickListener(x -> showReceive());
        v.addView(manual);
        swap(v);
        startScanCamera(preview);
    }

    private void startScanCamera(final SurfaceView preview) {
        preview.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) {
                try {
                    scanCamera = Camera.open();
                    if (scanCamera == null) throw new Exception("无法打开相机");
                    Camera.Parameters params = scanCamera.getParameters();
                    params.setPreviewFormat(ImageFormat.NV21);
                    java.util.List<Camera.Size> sizes = params.getSupportedPreviewSizes();
                    Camera.Size best = null;
                    for (Camera.Size sz : sizes) {
                        if (sz.width >= 640 && sz.width <= 1920
                                && (best == null || sz.width < best.width)) best = sz;
                    }
                    if (best != null) params.setPreviewSize(best.width, best.height);
                    java.util.List<String> focus = params.getSupportedFocusModes();
                    if (focus != null && focus.contains(
                            Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                        params.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
                    }
                    scanCamera.setParameters(params);
                    scanCamera.setDisplayOrientation(90);
                    scanCamera.setPreviewDisplay(holder);
                    final int pw = scanCamera.getParameters().getPreviewSize().width;
                    final int ph = scanCamera.getParameters().getPreviewSize().height;
                    scanDecoding = true;
                    scanCamera.setPreviewCallback(new Camera.PreviewCallback() {
                        private long lastTry;
                        @Override public void onPreviewFrame(byte[] data, Camera cam) {
                            long now = System.currentTimeMillis();
                            if (!scanDecoding || now - lastTry < 250) return;
                            lastTry = now;
                            String text = decodeQrFrame(data, pw, ph);
                            if (text != null) {
                                scanDecoding = false;
                                ui.post(new Runnable() {
                                    @Override public void run() { onScanned(text); }
                                });
                            }
                        }
                    });
                    scanCamera.startPreview();
                } catch (Exception e) {
                    AppLog.w("qr", "相机启动失败: " + e.getMessage());
                    toast("相机启动失败，可用手动配对连接");
                    showReceive();
                }
            }
            @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int ht) { }
            @Override public void surfaceDestroyed(SurfaceHolder h) { stopScanCamera(); }
        });
    }

    private String decodeQrFrame(byte[] data, int w, int h) {
        // Try as-is, then rotated 90 degrees (portrait preview frames are
        // landscape buffers on most phones).
        String text = decodeQrOnce(data, w, h);
        if (text != null) return text;
        byte[] rotated = new byte[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                rotated[x * h + (h - 1 - y)] = data[y * w + x];
            }
        }
        return decodeQrOnce(rotated, h, w);
    }

    private String decodeQrOnce(byte[] data, int w, int h) {
        try {
            com.google.zxing.PlanarYUVLuminanceSource src =
                    new com.google.zxing.PlanarYUVLuminanceSource(data, w, h, 0, 0, w, h, false);
            com.google.zxing.BinaryBitmap bmp = new com.google.zxing.BinaryBitmap(
                    new com.google.zxing.common.HybridBinarizer(src));
            java.util.Map<com.google.zxing.DecodeHintType, Object> hints =
                    new java.util.EnumMap<>(com.google.zxing.DecodeHintType.class);
            hints.put(com.google.zxing.DecodeHintType.TRY_HARDER, Boolean.TRUE);
            return new com.google.zxing.qrcode.QRCodeReader().decode(bmp, hints).getText();
        } catch (Exception e) {
            return null;
        }
    }

    private void stopScanCamera() {
        scanDecoding = false;
        if (scanCamera != null) {
            try { scanCamera.setPreviewCallback(null); } catch (Exception ignored) { }
            try { scanCamera.stopPreview(); } catch (Exception ignored) { }
            try { scanCamera.release(); } catch (Exception ignored) { }
            scanCamera = null;
        }
    }

    private void onScanned(String text) {
        stopScanCamera();
        final ConnectQr.Payload payload;
        try {
            payload = ConnectQr.decode(text);
        } catch (IllegalArgumentException e) {
            AppLog.w("qr", "扫码解析失败: " + e.getMessage());
            toast(e.getMessage());
            showReceive();
            return;
        }
        AppLog.i("qr", "扫码成功 · " + payload.hosts.size() + " 个候选 IP"
                + (payload.ssid.isEmpty() ? "" : " · Direct 热点"));
        if (!payload.ssid.isEmpty()
                && !(directBound && payload.ssid.equals(directJoinedSsid))) {
            // Join the sender hotspot first; onDirectJoined connects after.
            qrPending = payload;
            recvTransport = TransportMode.DIRECT;
            prefs.edit().putString("recv_transport", "direct")
                    .putString("direct_ssid", payload.ssid)
                    .putString("direct_pass", payload.pass).apply();
            showReceive();
            toast("正在加入发送端热点 " + payload.ssid + "…");
            joinDirectReceiver();
            return;
        }
        connectQr(payload);
    }

    private void connectQr(ConnectQr.Payload payload) {
        qrHostsLeft.clear();
        qrHostsLeft.addAll(payload.hosts);
        qrPort = payload.port;
        qrCode = payload.code;
        qrName = payload.name.isEmpty() ? "对端设备" : payload.name;
        String first = qrHostsLeft.poll();
        if (first == null) { toast("二维码里没有可用的发送端 IP"); return; }
        toast("正在连接 " + qrName + "…");
        connect(first, qrPort, qrCode, qrName);
    }

    // -------------------------------------------------------------- discovery

    /**
     * Discovery listener with self-healing: a dead bind/receive used to be
     * swallowed with discovering stuck true, so the receiver searched
     * forever and never recovered (one cause of "cannot connect" in both
     * LAN and Direct). Now failures are logged and retried, and callers
     * restart discovery after network switches so the socket is created
     * on the current network (bindProcessToNetwork only affects sockets
     * created after binding).
     */
    private void startDiscovery() {
        if (discovering) return;
        discovering = true;
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null && mcastLock == null) {
                mcastLock = wm.createMulticastLock("sharebridge");
                mcastLock.setReferenceCounted(false);
                mcastLock.acquire();
            }
        } catch (Exception e) {
            AppLog.w("discover", "MulticastLock 获取失败: " + e.getMessage());
        }
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                while (discovering) {
                    DatagramSocket ds = null;
                    try {
                        ds = new DatagramSocket(null);
                        ds.setReuseAddress(true);
                        ds.setBroadcast(true);
                        ds.bind(new InetSocketAddress(TransferEngine.PORT));
                        ds.setSoTimeout(2000);
                        beaconSocket = ds;
                        byte[] buf = new byte[1024];
                        while (discovering) {
                            DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                            try {
                                ds.receive(pkt);
                            } catch (java.net.SocketTimeoutException e) {
                                continue;
                            }
                            String text = new String(pkt.getData(), 0, pkt.getLength(), "UTF-8");
                            handleBeacon(text, pkt.getAddress().getHostAddress());
                        }
                    } catch (Exception e) {
                        if (discovering) {
                            AppLog.w("discover", "发现 socket 异常，2 秒后重试: "
                                    + e.getMessage());
                            try { Thread.sleep(2000); }
                            catch (InterruptedException ignored) { }
                        }
                    } finally {
                        if (beaconSocket == ds) beaconSocket = null;
                        if (ds != null) ds.close();
                    }
                }
            }
        }, "discovery");
        t.setDaemon(true);
        t.start();
        startDiscoveryProbes();
    }

    /**
     * Active probing while on the receive screen: broadcast a probe so the
     * sender replies unicast. Covers routers/hotspots that filter the
     * sender's broadcast beacons but pass ours (and vice versa).
     */
    private void startDiscoveryProbes() {
        if (discoveryProbeRunnable != null) return;
        discoveryProbeRunnable = new Runnable() {
            @Override public void run() {
                if (!discovering) { discoveryProbeRunnable = null; return; }
                if ("receive".equals(screen) && pull == null) {
                    DatagramSocket ds = beaconSocket;
                    if (ds != null && !ds.isClosed()) {
                        byte[] probe = DirectConfig.probeBytes();
                        try {
                            for (InetAddress bc : Fmt.allBroadcasts()) {
                                try {
                                    ds.send(new DatagramPacket(probe, probe.length,
                                            bc, TransferEngine.PORT));
                                } catch (Exception ignored) { }
                            }
                            if (directBound && directGateway != null) {
                                ds.send(new DatagramPacket(probe, probe.length,
                                        InetAddress.getByName(directGateway),
                                        TransferEngine.PORT));
                            }
                        } catch (Exception ignored) { }
                    }
                }
                ui.postDelayed(this, 2000);
            }
        };
        ui.post(discoveryProbeRunnable);
    }

    /** Recreates the discovery socket on the current network. */
    private void restartDiscovery() {
        stopDiscovery();
        startDiscovery();
    }

    private void handleBeacon(String s, String host) {
        if (!s.startsWith(TransferEngine.BEACON + "|")) return;
        String[] p = s.split("\\|");
        if (p.length < 5) return;
        try {
            // Prefer an advertised sender IP on one of our subnets over the
            // packet source, which may be an unreachable VPN/cellular addr.
            String chosen = host;
            if (p.length >= 6 && !p[5].isEmpty()) {
                java.util.Set<String> mine = new java.util.HashSet<>();
                for (Fmt.IfaceAddr ia : Fmt.interfaceIpv4s()) mine.add(ia.ip);
                String first = null;
                for (String cand : p[5].split(",")) {
                    if (first == null) first = cand;
                    if (mine.contains(cand)) continue; // our own beacon
                    String prefix = cand.substring(0, cand.lastIndexOf('.') + 1);
                    boolean sameSubnet = false;
                    for (String my : mine) if (my.startsWith(prefix)) sameSubnet = true;
                    if (sameSubnet) { chosen = cand; break; }
                }
                boolean allMine = true;
                for (String cand : p[5].split(",")) {
                    if (!mine.contains(cand)) allMine = false;
                }
                if (allMine) return; // our own beacon heard back
            }
            Discovered d = new Discovered(p[1], Fmt.unescape(p[3]), Integer.parseInt(p[2]), chosen,
                    Integer.parseInt(p[4]));
            boolean changed;
            Discovered old = discovered.get(d.session);
            changed = old == null || !old.name.equals(d.name) || old.count != d.count
                    || !old.host.equals(d.host);
            discovered.put(d.session, d);
            if (old == null) {
                AppLog.i("discover", "发现分享 · " + d.name + "（" + d.host
                        + "）· " + d.count + " 个文件");
            }
            if (directBound && (recvTransport.isDirect()
                            || (sceneActive && !sceneSending))
                    && pull == null
                    && !d.session.equals(directAutoSession)) {
                // Joined the sender hotspot and heard its beacon: connect
                // straight away (sender approval still gates the manifest).
                // A scanned QR payload takes precedence (it carries code).
                if (qrPending != null) return;
                directAutoSession = d.session;
                final Discovered found = d;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (directBound && pull == null) {
                            toast("已发现发送端 " + found.name + "，正在连接…");
                            if (sceneActive && !sceneSending) {
                                connectScene(found.host, found.port, found.name);
                            } else {
                                connect(found.host, found.port, "", found.name);
                            }
                        }
                    }
                });
                return;
            }
            if (changed && !recvTransport.isDirect()) {
                ui.post(new Runnable() {
                    @Override public void run() {
                        if ("receive".equals(screen)) showReceive();
                    }
                });
            }
        } catch (Exception e) {
            AppLog.w("discover", "广播解析失败: " + e.getMessage());
        }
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
        if (discoveryProbeRunnable != null) {
            ui.removeCallbacks(discoveryProbeRunnable);
            discoveryProbeRunnable = null;
        }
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
            paint.setShader(new RadialGradient(w * 0.12f, h * 0.04f, h * 0.55f,
                    0x26F0D9C8, 0x00000000, Shader.TileMode.CLAMP));
            c.drawRect(0, 0, w, h, paint);
            paint.setShader(new RadialGradient(w * 0.98f, h * 0.40f, h * 0.45f,
                    0x1CDCD2EC, 0x00000000, Shader.TileMode.CLAMP));
            c.drawRect(0, 0, w, h, paint);
            paint.setShader(null);
        }
    }
}