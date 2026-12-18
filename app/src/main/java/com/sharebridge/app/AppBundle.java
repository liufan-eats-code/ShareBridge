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
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "One-tap full app transfer" bundle logic: enumerate an installed app's
 * APK(s) plus its data directories as a {@code ShareBridgeApp/<pkg>/} tree
 * of sources for sending (zero staging - bytes stream from the original
 * locations at whatever privilege level the user picked), and on the
 * receiver install the APK first, then restore the data directories the
 * receiver's privilege level may touch.
 *
 * Security model (receiver side is the dangerous direction): everything in a
 * received bundle is peer-controlled. The package name must pass a strict
 * regex, APK names are reduced to a sanitized basename inside the bundle's
 * apk/ directory, data directories are a fixed enum, and every target path
 * is built locally from the validated package name by fixed templates.
 * Nothing from meta.json is ever used as a path or command; shell arguments
 * additionally go through {@link PrivShell#quote(String)}.
 *
 * This class deliberately has no Android imports: meta.json is written and
 * parsed by a small hand-rolled JSON codec so the pure logic can be unit
 * tested on the host JVM (android.jar's org.json is a stub there).
 */
public final class AppBundle {

    public static final String BUNDLE_ROOT = "ShareBridgeApp";
    public static final String META_NAME = "meta.json";

    /** Fixed bundle sub-directories, in restore order. */
    public static final String[] DIR_NAMES = {
            "obb", "external-data", "internal-data", "user-de", "media"
    };

    private static final Pattern PKG_PATTERN = Pattern.compile(
            "^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)*$");

    private AppBundle() {}

    public interface Progress {
        void onStage(String message);
    }

    // ------------------------------------------------------------ validation

    public static boolean isValidPackage(String pkg) {
        return pkg != null && pkg.length() >= 1 && pkg.length() <= 255
                && PKG_PATTERN.matcher(pkg).matches();
    }

    public static boolean isKnownDir(String name) {
        if (name == null) return false;
        for (String d : DIR_NAMES) if (d.equals(name)) return true;
        return false;
    }

    /**
     * Reduces a peer-supplied APK name to a safe basename, or null when it
     * cannot be trusted (path separators, dot segments, non-.apk, odd chars).
     */
    public static String sanitizeApkName(String name) {
        if (name == null) return null;
        String base = name.replace('\\', '/');
        int slash = base.lastIndexOf('/');
        if (slash >= 0) base = base.substring(slash + 1);
        if (base.length() < 5 || base.length() > 128) return null;
        if (!base.toLowerCase(java.util.Locale.US).endsWith(".apk")) return null;
        if (base.startsWith(".")) return null;
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-';
            if (!ok) return null;
        }
        if (base.contains("..")) return null;
        return base;
    }

    /** On-device path a bundle directory maps to; pkg must already validate. */
    public static String targetPathFor(String dirName, String pkg) {
        if (!isValidPackage(pkg)) throw new IllegalArgumentException("bad package: " + pkg);
        if ("obb".equals(dirName)) return "/storage/emulated/0/Android/obb/" + pkg;
        if ("external-data".equals(dirName)) return "/storage/emulated/0/Android/data/" + pkg;
        if ("internal-data".equals(dirName)) return "/data/user/0/" + pkg;
        if ("user-de".equals(dirName)) return "/data/user_de/0/" + pkg;
        if ("media".equals(dirName)) return "/storage/emulated/0/Android/media/" + pkg;
        throw new IllegalArgumentException("unknown bundle dir: " + dirName);
    }

    /** Sender-side source path is the same template as the receiver target. */
    public static String sourcePathFor(String dirName, String pkg) {
        return targetPathFor(dirName, pkg);
    }

    /**
     * Package names of app bundles in a manifest, from unescaped rel paths
     * matching exactly {@code ShareBridgeApp/<pkg>/meta.json}.
     */
    public static List<String> bundlePackagesFromRels(Collection<String> rels) {
        Set<String> out = new LinkedHashSet<>();
        if (rels == null) return new ArrayList<>(out);
        for (String rel : rels) {
            String pkg = bundlePackageOfRel(rel);
            if (pkg != null) out.add(pkg);
        }
        return new ArrayList<>(out);
    }

    public static String bundlePackageOfRel(String rel) {
        if (rel == null) return null;
        String[] parts = rel.split("/");
        if (parts.length != 3) return null;
        if (!BUNDLE_ROOT.equals(parts[0]) || !META_NAME.equals(parts[2])) return null;
        return isValidPackage(parts[1]) ? parts[1] : null;
    }

    /**
     * Data directories each bundle in a manifest carries, from rel paths
     * {@code ShareBridgeApp/<pkg>/<dir>/...} (file items and empty-dir
     * entries alike). Lets the confirm screen warn before receiving when
     * e.g. internal data is present but the receive level cannot place it.
     * Only known dir names and valid packages survive.
     */
    public static Map<String, Set<String>> bundleDirsFromRels(Collection<String> rels) {
        Map<String, Set<String>> out = new LinkedHashMap<>();
        if (rels == null) return out;
        for (String rel : rels) {
            if (rel == null) continue;
            String[] parts = rel.split("/");
            if (parts.length < 3) continue;
            if (!BUNDLE_ROOT.equals(parts[0])) continue;
            if (!isValidPackage(parts[1]) || !isKnownDir(parts[2])) continue;
            Set<String> dirs = out.get(parts[1]);
            if (dirs == null) {
                dirs = new LinkedHashSet<>();
                out.put(parts[1], dirs);
            }
            dirs.add(parts[2]);
        }
        return out;
    }

    // ------------------------------------------------------------------ meta

    public static final class Meta {
        public int format = 1;
        public String pkg = "";
        public String label = "";
        public long versionCode = 0;
        public String versionName = "";
        public final List<String> apks = new ArrayList<>();
        /** dirName -> present on the sender. Only known names survive parse. */
        public final Map<String, Boolean> dirs = new LinkedHashMap<>();
        public boolean includeCache = false;
        public long createdAt = 0;
        public int skipped = 0;
        /** Sender privilege mode pref value (normal/adb/root); informational. */
        public String privilege = "";

        public String toJson() {
            StringBuilder b = new StringBuilder();
            b.append("{\n");
            b.append("  \"format\": ").append(format).append(",\n");
            b.append("  \"package\": ").append(jsonString(pkg)).append(",\n");
            b.append("  \"label\": ").append(jsonString(label)).append(",\n");
            b.append("  \"versionCode\": ").append(versionCode).append(",\n");
            b.append("  \"versionName\": ").append(jsonString(versionName)).append(",\n");
            b.append("  \"apks\": [");
            for (int i = 0; i < apks.size(); i++) {
                if (i > 0) b.append(", ");
                b.append(jsonString(apks.get(i)));
            }
            b.append("],\n");
            b.append("  \"dirs\": {");
            boolean first = true;
            for (Map.Entry<String, Boolean> e : dirs.entrySet()) {
                if (!first) b.append(", ");
                first = false;
                b.append(jsonString(e.getKey())).append(": ")
                        .append(Boolean.TRUE.equals(e.getValue()) ? "true" : "false");
            }
            b.append("},\n");
            b.append("  \"includeCache\": ").append(includeCache).append(",\n");
            b.append("  \"createdAt\": ").append(createdAt).append(",\n");
            b.append("  \"skipped\": ").append(skipped).append(",\n");
            b.append("  \"privilege\": ").append(jsonString(privilege)).append("\n");
            b.append("}\n");
            return b.toString();
        }

        public static Meta parse(String json) throws IOException {
            Object root = new JsonParser(json).parseValue();
            if (!(root instanceof Map)) throw new IOException("meta.json 不是对象");
            Map<?, ?> m = (Map<?, ?>) root;
            Meta meta = new Meta();
            meta.format = (int) asLong(m.get("format"), 0);
            if (meta.format != 1) throw new IOException("不支持的 bundle format: " + meta.format);
            meta.pkg = asString(m.get("package"), "");
            if (!isValidPackage(meta.pkg)) {
                throw new IOException("meta.json 包名不合法: " + meta.pkg);
            }
            meta.label = asString(m.get("label"), meta.pkg);
            meta.versionCode = asLong(m.get("versionCode"), 0);
            meta.versionName = asString(m.get("versionName"), "");
            Object apks = m.get("apks");
            if (apks instanceof List) {
                for (Object o : (List<?>) apks) {
                    if (o instanceof String) meta.apks.add((String) o);
                }
            }
            Object dirs = m.get("dirs");
            if (dirs instanceof Map) {
                for (Map.Entry<?, ?> e : ((Map<?, ?>) dirs).entrySet()) {
                    String name = String.valueOf(e.getKey());
                    // Unknown directory names from a peer are dropped, never used.
                    if (isKnownDir(name)) {
                        meta.dirs.put(name, Boolean.TRUE.equals(e.getValue()));
                    }
                }
            }
            meta.includeCache = Boolean.TRUE.equals(m.get("includeCache"));
            meta.createdAt = asLong(m.get("createdAt"), 0);
            meta.skipped = (int) asLong(m.get("skipped"), 0);
            meta.privilege = asString(m.get("privilege"), "");
            return meta;
        }

        private static String asString(Object o, String def) {
            return o instanceof String ? (String) o : def;
        }

        private static long asLong(Object o, long def) {
            return o instanceof Number ? ((Number) o).longValue() : def;
        }
    }

    private static String jsonString(String s) {
        if (s == null) s = "";
        StringBuilder b = new StringBuilder(s.length() + 2);
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                case '\b': b.append("\\b"); break;
                case '\f': b.append("\\f"); break;
                default:
                    if (c < 0x20) b.append(String.format(java.util.Locale.US, "\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        b.append('"');
        return b.toString();
    }

    /** Minimal JSON parser: objects, arrays, strings, numbers, booleans, null. */
    private static final class JsonParser {
        private final String s;
        private int pos;

        JsonParser(String s) { this.s = s == null ? "" : s; }

        Object parseValue() throws IOException {
            Object v = value();
            ws();
            if (pos != s.length()) throw new IOException("meta.json 尾部有多余内容");
            return v;
        }

        private void ws() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++;
                else break;
            }
        }

        private Object value() throws IOException {
            ws();
            if (pos >= s.length()) throw new IOException("meta.json 意外结束");
            char c = s.charAt(pos);
            if (c == '{') return object();
            if (c == '[') return array();
            if (c == '"') return string();
            if (c == 't') { expect("true"); return Boolean.TRUE; }
            if (c == 'f') { expect("false"); return Boolean.FALSE; }
            if (c == 'n') { expect("null"); return null; }
            return number();
        }

        private void expect(String lit) throws IOException {
            if (!s.startsWith(lit, pos)) throw new IOException("meta.json 格式错误 @" + pos);
            pos += lit.length();
        }

        private Map<String, Object> object() throws IOException {
            Map<String, Object> m = new LinkedHashMap<>();
            pos++; // {
            ws();
            if (pos < s.length() && s.charAt(pos) == '}') { pos++; return m; }
            while (true) {
                ws();
                String key = string();
                ws();
                if (pos >= s.length() || s.charAt(pos) != ':') {
                    throw new IOException("meta.json 缺少 ':'");
                }
                pos++;
                m.put(key, value());
                ws();
                if (pos >= s.length()) throw new IOException("meta.json 对象未结束");
                char c = s.charAt(pos++);
                if (c == '}') return m;
                if (c != ',') throw new IOException("meta.json 对象分隔错误");
            }
        }

        private List<Object> array() throws IOException {
            List<Object> list = new ArrayList<>();
            pos++; // [
            ws();
            if (pos < s.length() && s.charAt(pos) == ']') { pos++; return list; }
            while (true) {
                list.add(value());
                ws();
                if (pos >= s.length()) throw new IOException("meta.json 数组未结束");
                char c = s.charAt(pos++);
                if (c == ']') return list;
                if (c != ',') throw new IOException("meta.json 数组分隔错误");
            }
        }

        private String string() throws IOException {
            if (pos >= s.length() || s.charAt(pos) != '"') {
                throw new IOException("meta.json 期望字符串 @" + pos);
            }
            pos++;
            StringBuilder b = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') return b.toString();
                if (c == '\\') {
                    if (pos >= s.length()) break;
                    char e = s.charAt(pos++);
                    switch (e) {
                        case '"': b.append('"'); break;
                        case '\\': b.append('\\'); break;
                        case '/': b.append('/'); break;
                        case 'b': b.append('\b'); break;
                        case 'f': b.append('\f'); break;
                        case 'n': b.append('\n'); break;
                        case 'r': b.append('\r'); break;
                        case 't': b.append('\t'); break;
                        case 'u':
                            if (pos + 4 > s.length()) throw new IOException("meta.json \\u 转义不完整");
                            try {
                                b.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16));
                            } catch (NumberFormatException ex) {
                                throw new IOException("meta.json \\u 转义不合法");
                            }
                            pos += 4;
                            break;
                        default: throw new IOException("meta.json 未知转义 \\" + e);
                    }
                } else {
                    b.append(c);
                }
            }
            throw new IOException("meta.json 字符串未结束");
        }

        private Number number() throws IOException {
            int start = pos;
            while (pos < s.length() && "-+0123456789.eE".indexOf(s.charAt(pos)) >= 0) pos++;
            if (start == pos) throw new IOException("meta.json 数值错误 @" + pos);
            String text = s.substring(start, pos);
            try {
                if (text.indexOf('.') >= 0 || text.indexOf('e') >= 0 || text.indexOf('E') >= 0) {
                    return Double.valueOf(text);
                }
                return Long.valueOf(text);
            } catch (NumberFormatException e) {
                throw new IOException("meta.json 数值不合法: " + text);
            }
        }
    }

    // ------------------------------------------------- sender: enumeration

    /** What the sender UI collected about one installed app. */
    public static final class PackSpec {
        public final String pkg;
        public final String label;
        public final long versionCode;
        public final String versionName;
        /** Absolute APK paths: base first, then splits. */
        public final List<String> apkPaths = new ArrayList<>();

        public PackSpec(String pkg, String label, long versionCode, String versionName) {
            this.pkg = pkg;
            this.label = label;
            this.versionCode = versionCode;
            this.versionName = versionName;
        }
    }

    public static final class EnumAppsResult {
        public final List<Source> sources = new ArrayList<>();
        public final List<String> emptyDirs = new ArrayList<>();
        public final List<String> packed = new ArrayList<>();
        public final List<String> failures = new ArrayList<>();
        /** Non-fatal scope notes (dirs the privilege level cannot include). */
        public final List<String> notes = new ArrayList<>();
        public int skipped = 0;
    }

    /**
     * Enumerates selected apps into sendable sources <em>without staging
     * copies</em>: APKs and data-directory files stream from their original
     * locations (readable files via sendfile, the rest via privileged dd),
     * and meta.json is an in-memory source. What is included depends on the
     * privilege level:
     * <ul>
     *   <li>normal: APKs, plus external dirs this process can read;</li>
     *   <li>ADB shell: + obb/external-data/media;</li>
     *   <li>Root: + internal-data/user-de.</li>
     * </ul>
     * One app failing never discards the others.
     */
    public static EnumAppsResult enumerateApps(List<PackSpec> specs, PrivShell shell,
                                               PrivilegeMode mode,
                                               boolean includeCache, boolean forceStop,
                                               Progress progress) {
        return enumerateApps(specs, shell, mode, mode.effectiveLevel(),
                includeCache, forceStop, progress);
    }

    /**
     * Like {@link #enumerateApps(List, PrivShell, PrivilegeMode, boolean,
     * boolean, Progress)} with an explicit capability level - ADB mode via
     * Shizuku running as Root (uid 0) enumerates at Root level.
     */
    public static EnumAppsResult enumerateApps(List<PackSpec> specs, PrivShell shell,
                                               PrivilegeMode mode, int level,
                                               boolean includeCache, boolean forceStop,
                                               Progress progress) {
        EnumAppsResult result = new EnumAppsResult();
        for (PackSpec spec : specs) {
            String name = spec.label == null || spec.label.isEmpty() ? spec.pkg : spec.label;
            try {
                if (!isValidPackage(spec.pkg)) throw new Exception("包名不合法: " + spec.pkg);
                enumerateOne(spec, shell, mode, level, includeCache, forceStop,
                        progress, result);
                result.packed.add(spec.pkg);
            } catch (Exception e) {
                result.failures.add(name + "（" + spec.pkg + "）: " + e.getMessage());
            }
        }
        return result;
    }

    private static void enumerateOne(PackSpec spec, PrivShell shell, PrivilegeMode mode,
                                     int level, boolean includeCache, boolean forceStop,
                                     Progress progress, EnumAppsResult result)
            throws Exception {
        String pkg = spec.pkg;
        String bundleRel = BUNDLE_ROOT + "/" + pkg;
        List<Source> sources = new ArrayList<>();
        List<String> emptyDirs = new ArrayList<>();
        int skipped = 0;

        if (forceStop) {
            if (level >= 1 && shell != null) {
                if (progress != null) progress.onStage("停止 " + pkg + " 以保证数据一致…");
                shell.exec("am force-stop " + PrivShell.quote(pkg), 30);
            } else {
                result.notes.add(pkg + "：普通模式无法停止应用，数据一致性不保证");
            }
        }

        Meta meta = new Meta();
        meta.pkg = pkg;
        meta.label = spec.label == null ? pkg : spec.label;
        meta.versionCode = spec.versionCode;
        meta.versionName = spec.versionName == null ? "" : spec.versionName;
        meta.includeCache = includeCache;
        meta.createdAt = System.currentTimeMillis();
        meta.privilege = mode.prefValue;

        // APK(s): base + splits, original file names kept.
        if (progress != null) progress.onStage("提取安装包 " + pkg + "…");
        Set<String> usedNames = new LinkedHashSet<>();
        for (String apkPath : spec.apkPaths) {
            String safe = sanitizeApkName(new File(apkPath).getName());
            if (safe == null || !usedNames.add(safe)) { skipped++; continue; }
            String rel = bundleRel + "/apk/" + safe;
            Source src = sourceForPath(shell, apkPath, rel);
            if (src == null) throw new Exception("安装包不可读: " + apkPath);
            sources.add(src);
            meta.apks.add(safe);
        }
        if (meta.apks.isEmpty()) throw new Exception("没有可提取的安装包");

        // Data directories, gated by privilege level.
        for (String dir : DIR_NAMES) {
            String srcPath = sourcePathFor(dir, pkg);
            String relRoot = bundleRel + "/" + dir;
            if (PrivilegeMode.canAccessBundleDir(level, dir)) {
                if (progress != null) progress.onStage("枚举 " + dir + "（" + pkg + "）…");
                PrivShell.EnumResult er = shell.enumerate(
                        srcPath, relRoot, excludesFor(dir, includeCache));
                meta.dirs.put(dir, er.exists);
                if (!er.exists) continue;
                skipped += er.skipped;
                if (er.partial) {
                    result.notes.add(pkg + " " + dir + "：部分子目录不可读，清单不完整");
                }
                if (er.truncated) {
                    result.notes.add(pkg + " " + dir + "：文件过多，已截断");
                }
                sources.addAll(sourcesForEnum(shell, er));
                emptyDirs.addAll(er.emptyDirs);
            } else if (level == 0 && !PrivilegeMode.isInternalBundleDir(dir)) {
                // Normal mode: include external dirs this process can read.
                File f = new File(srcPath);
                if (f.isDirectory() && f.canRead()) {
                    if (progress != null) progress.onStage("枚举 " + dir + "（" + pkg + "）…");
                    FolderExpander.Result fr = FolderExpander.expandFile(f, relRoot);
                    meta.dirs.put(dir, true);
                    skipped += fr.skipped;
                    sources.addAll(fr.sources);
                    emptyDirs.addAll(fr.emptyDirs);
                } else {
                    meta.dirs.put(dir, false);
                    if (f.exists()) {
                        result.notes.add(pkg + " " + dir + "：普通模式不可读，未包含（需 ADB/Root）");
                    }
                }
            } else {
                meta.dirs.put(dir, false);
                result.notes.add(pkg + " " + dir + "：当前权限不能包含（需 "
                        + (PrivilegeMode.isInternalBundleDir(dir) ? "Root" : "ADB/Root") + "）");
            }
        }

        meta.skipped = skipped;
        byte[] metaBytes = meta.toJson().getBytes("UTF-8");
        sources.add(new Source.FromBytes(metaBytes,
                bundleRel + "/" + META_NAME, meta.createdAt));

        result.sources.addAll(sources);
        result.emptyDirs.addAll(emptyDirs);
        result.skipped += skipped;
    }

    /**
     * Source for one on-device path: sendfile fast path when this process
     * can read it, privileged dd stream otherwise, null when neither works.
     */
    public static Source sourceForPath(PrivShell shell, String path, String rel) {
        File f = new File(path);
        if (f.isFile() && f.canRead()) {
            return new Source.FromFile(f, path, rel);
        }
        if (shell == null) return null;
        PrivShell.EnumEntry st = shell.statOne(path, rel);
        if (st == null || st.isDir) return null;
        return new Source.Privileged(shell, path, st.size, st.mtime, rel);
    }

    /** Converts enumerated entries to sources (readable = sendfile). */
    public static List<Source> sourcesForEnum(PrivShell shell, PrivShell.EnumResult er) {
        List<Source> out = new ArrayList<>();
        for (PrivShell.EnumEntry e : er.files) {
            File f = new File(e.path);
            if (f.isFile() && f.canRead()) {
                out.add(new Source.FromFile(f, e.path, e.rel));
            } else if (shell != null) {
                out.add(new Source.Privileged(shell, e.path, e.size, e.mtime, e.rel));
            }
        }
        return out;
    }

    /** Top-level entries never packed for a bundle directory. */
    static List<String> excludesFor(String dir, boolean includeCache) {
        List<String> ex = new ArrayList<>();
        if ("internal-data".equals(dir) || "user-de".equals(dir)) {
            // lib is a symlink farm the installer recreates; never pack it.
            ex.add("lib");
            if (!includeCache) { ex.add("cache"); ex.add("code_cache"); }
        } else if ("external-data".equals(dir) && !includeCache) {
            ex.add("cache");
        }
        return ex;
    }

    // --------------------------------------------------------------- restoring

    public static final class RestoreResult {
        public boolean allOk = true;
        /** Keep the staging bundle (e.g. internal data not restored in ADB mode). */
        public boolean keepStaging = false;
        /**
         * Where the not-yet-placed bundle tree was saved when it is no
         * longer in staging (normal mode moves it to the save destination);
         * null when it stays in staging or nothing was kept.
         */
        public String keepPath = null;
        public final List<String> lines = new ArrayList<>();
        // Per-app outcome counters for the Scene test report.
        public int installOk;
        public int installFail;
        public int restoreOk;
        public int restorePartial;
        public int restoreFail;
        public int skippedApps;

        public String text() {
            StringBuilder b = new StringBuilder();
            for (String line : lines) {
                if (b.length() > 0) b.append('\n');
                b.append(line);
            }
            return b.toString();
        }
    }

    /** One received bundle on disk: directory + parsed meta. */
    public static final class BundleInfo {
        public final File dir;
        public final Meta meta;
        BundleInfo(File dir, Meta meta) { this.dir = dir; this.meta = meta; }

        /** Validated APK files inside bundle/apk (sanitized basenames only). */
        public List<File> apkFiles() throws Exception {
            File apkDir = new File(dir, "apk");
            List<File> out = new ArrayList<>();
            for (String name : meta.apks) {
                String safe = sanitizeApkName(name);
                if (safe == null) throw new Exception("meta.json 安装包名不合法: " + name);
                File f = new File(apkDir, safe);
                String canon = f.getCanonicalPath();
                if (!canon.startsWith(apkDir.getCanonicalPath() + File.separator)) {
                    throw new Exception("安装包路径越界: " + name);
                }
                if (!f.isFile()) throw new Exception("缺少安装包文件: " + safe);
                out.add(f);
            }
            if (out.isEmpty()) throw new Exception("meta.json 没有安装包");
            return out;
        }
    }

    /** Lists bundles under {@code stageDir/ShareBridgeApp}, meta parsed+checked. */
    public static List<BundleInfo> listBundles(File stageDir) throws Exception {
        File bundleRoot = new File(stageDir, BUNDLE_ROOT);
        File[] kids = bundleRoot.listFiles();
        List<BundleInfo> out = new ArrayList<>();
        if (kids == null) return out;
        List<File> bundles = new ArrayList<>();
        for (File k : kids) if (k.isDirectory()) bundles.add(k);
        java.util.Collections.sort(bundles, new java.util.Comparator<File>() {
            @Override public int compare(File a, File b) {
                return a.getName().compareToIgnoreCase(b.getName());
            }
        });
        for (File bundle : bundles) {
            String dirPkg = bundle.getName();
            if (!isValidPackage(dirPkg)) {
                throw new Exception("包名不合法，已拒绝恢复: " + dirPkg);
            }
            File metaFile = new File(bundle, META_NAME);
            if (!metaFile.isFile()) throw new Exception("缺少 meta.json（" + dirPkg + "）");
            Meta meta = Meta.parse(readText(metaFile));
            if (!dirPkg.equals(meta.pkg)) {
                throw new Exception("meta.json 包名与目录不一致（" + meta.pkg
                        + " ≠ " + dirPkg + "）");
            }
            out.add(new BundleInfo(bundle, meta));
        }
        return out;
    }

    /**
     * Installs and restores every bundle under {@code stageDir/ShareBridgeApp}
     * at the given privilege level (ADB shell or Root; NORMAL uses the
     * system installer in the UI layer instead). Caller keeps staging when
     * {@code allOk} is false or {@code keepStaging} is true.
     */
    public static RestoreResult restoreAll(File stageDir, PrivShell shell,
                                           PrivilegeMode mode, Progress progress) {
        return restoreAll(stageDir, shell, mode, mode.effectiveLevel(), progress);
    }

    /**
     * Like {@link #restoreAll(File, PrivShell, PrivilegeMode, Progress)}
     * with an explicit capability level (Shizuku uid 0 restores as Root).
     */
    public static RestoreResult restoreAll(File stageDir, PrivShell shell,
                                           PrivilegeMode mode, int level,
                                           Progress progress) {
        return restoreAll(stageDir, shell, mode, level, progress, null);
    }

    /**
     * Like {@link #restoreAll(File, PrivShell, PrivilegeMode, int, Progress)}
     * but only bundles whose package is in {@code onlyPkgs} are installed /
     * restored (null = all). Scene app transfer uses a stable staging dir
     * for diff/resume, so bundles left over from earlier sessions must not
     * be reinstalled; skipped packages are counted, not touched.
     */
    public static RestoreResult restoreAll(File stageDir, PrivShell shell,
                                           PrivilegeMode mode, int level,
                                           Progress progress,
                                           java.util.Collection<String> onlyPkgs) {
        RestoreResult result = new RestoreResult();
        if (level < 1 || shell == null) {
            result.allOk = false;
            result.keepStaging = true;
            result.lines.add("当前权限模式不能自动安装恢复，数据包已保存");
            return result;
        }
        List<BundleInfo> bundles;
        try {
            bundles = listBundles(stageDir);
        } catch (Exception e) {
            result.allOk = false;
            result.keepStaging = true;
            result.lines.add("应用数据包无效：" + e.getMessage());
            return result;
        }
        if (bundles.isEmpty()) {
            result.allOk = false;
            result.lines.add("未找到应用数据包（" + BUNDLE_ROOT + " 为空）");
            return result;
        }
        // Strictly per app: install this app, place its data directories
        // into position, only then move on to the next app. One app
        // failing never blocks the others.
        for (BundleInfo bundle : bundles) {
            if (onlyPkgs != null && !onlyPkgs.contains(bundle.meta.pkg)) {
                result.skippedApps++;
                continue;
            }
            try {
                restoreOne(bundle, shell, level, progress, result);
            } catch (Exception e) {
                result.allOk = false;
                result.keepStaging = true;
                result.restoreFail++;
                result.lines.add(bundle.meta.pkg + "：恢复失败 - " + e.getMessage()
                        + "；未完成放置，数据保留在暂存目录");
            }
        }
        return result;
    }

    private static void restoreOne(BundleInfo bundle, PrivShell shell, int level,
                                   Progress progress, RestoreResult result)
            throws Exception {
        Meta meta = bundle.meta;
        String pkg = meta.pkg;
        String label = meta.label == null || meta.label.isEmpty() ? pkg : meta.label;
        List<File> apkFiles = bundle.apkFiles();

        // 1) Install first; data placement only makes sense on top of the
        // app. Install failure skips this app's data placement entirely
        // (staging kept, reported) without affecting the other apps.
        if (progress != null) {
            progress.onStage("正在安装 " + label + "（" + pkg + "）…");
        }
        StringBuilder install = new StringBuilder(
                apkFiles.size() == 1 ? "pm install -r -d --user 0"
                        : "pm install-multiple -r -d --user 0");
        for (File f : apkFiles) install.append(' ').append(PrivShell.quote(f.getAbsolutePath()));
        PrivShell.Result pm = shell.exec(install.toString(), 600);
        if (!pm.stdout.contains("Success")) {
            String detail = pm.stdout.trim();
            if (detail.length() > 300) detail = detail.substring(0, 300);
            result.allOk = false;
            result.keepStaging = true;
            result.installFail++;
            result.restoreFail++;
            AppLog.e("app", pkg + " 安装失败，数据目录未放置");
            result.lines.add(label + "（" + pkg + "）：安装失败"
                    + (detail.isEmpty() ? "（" + pm.describe() + "）" : "：" + detail)
                    + "；数据目录未放置，保留在暂存目录");
            return;
        }
        result.installOk++;
        AppLog.i("app", pkg + " 安装成功（" + apkFiles.size() + " 个 APK）");
        result.lines.add(label + "（" + pkg + "）：安装成功"
                + (apkFiles.size() > 1 ? "（含 " + (apkFiles.size() - 1) + " 个 split）" : ""));

        shell.exec("am force-stop " + PrivShell.quote(pkg), 30);
        int uid = level >= 2 ? appUid(shell, pkg) : -1;
        if (level >= 2 && uid <= 0) {
            result.allOk = false;
            result.keepStaging = true;
            result.restoreFail++;
            result.lines.add("  安装后取不到应用 uid，数据目录未放置，保留在暂存目录");
            return;
        }

        // 2) Back up existing data before overwriting it.
        if (level >= 2) {
            String note = backupInternal(shell, pkg, progress);
            if (note != null) result.lines.add("  " + note);
        } else {
            String note = backupExternal(shell, pkg, meta, progress);
            if (note != null) result.lines.add("  " + note);
        }

        // 3) Place each directory the bundle carries into its real
        // position, right after this app's install.
        List<String> restored = new ArrayList<>();
        List<String> notRestored = new ArrayList<>();
        int skipped = 0;
        boolean restoreconMissing = false;
        for (String dir : DIR_NAMES) {
            if (!Boolean.TRUE.equals(meta.dirs.get(dir))) continue;
            File srcDir = new File(bundle.dir, dir);
            if (!srcDir.isDirectory()) {
                notRestored.add(dir + "（包内缺少该目录）");
                continue;
            }
            if (!PrivilegeMode.canAccessBundleDir(level, dir)) {
                notRestored.add(dir + "（当前权限放不了内部数据，"
                        + "需 Root 或 Shizuku uid0）");
                continue;
            }
            String target = targetPathFor(dir, pkg);
            boolean internal = PrivilegeMode.isInternalBundleDir(dir);
            if (progress != null) {
                progress.onStage("正在放置数据目录 " + dir + " → " + target
                        + "（" + label + "）…");
            }
            PrivShell.Result clear = shell.exec(clearDirScript(target, internal), 600);
            if (!clear.ok()) {
                throw new Exception("清理目标目录失败 " + dir + "：" + clear.describe());
            }
            skipped += copyDirContents(shell, srcDir.getAbsolutePath(), target,
                    new ArrayList<String>());
            if (level >= 2) {
                StringBuilder fix = new StringBuilder();
                fix.append("chown -R ").append(uid).append(':').append(uid).append(' ')
                        .append(PrivShell.quote(target));
                if (internal) {
                    // App-private root stays 700; inner modes come from cp -a.
                    fix.append(" && chmod 700 ").append(PrivShell.quote(target));
                } else {
                    fix.append(" && chmod -R a+rX ").append(PrivShell.quote(target));
                }
                PrivShell.Result fixR = shell.exec(fix.toString(), 600);
                if (!fixR.ok()) {
                    throw new Exception("恢复后权限处理失败 " + dir + "：" + fixR.describe());
                }
                PrivShell.Result rc = shell.exec(
                        "restorecon -R " + PrivShell.quote(target) + " 2>/dev/null", 120);
                if (!rc.ok()) restoreconMissing = true;
            } else {
                // Shell cannot chown/restorecon; external storage ownership is
                // synthetic under FUSE, so a best-effort chmod is all we do.
                shell.exec("chmod -R a+rX " + PrivShell.quote(target)
                        + " 2>/dev/null; true", 120);
            }
            restored.add(dir + " → " + target);
        }

        // Cold-start next launch so the app reads the placed data.
        shell.exec("am force-stop " + PrivShell.quote(pkg), 30);
        result.lines.add("  已放置：" + (restored.isEmpty() ? "（无数据目录）"
                : join(restored, "；"))
                + (skipped > 0 ? "；跳过 " + skipped + " 项（链接/特殊文件）" : "")
                + (restoreconMissing ? "；restorecon 不可用或失败，SELinux 标签未刷新" : "")
                + (level < 2 && !restored.isEmpty()
                        ? "；shell 身份无法修正属主/SELinux（外部目录一般不受影响）" : ""));
        AppLog.i("app", pkg + " 数据目录已放置 " + restored.size() + " 个"
                + (notRestored.isEmpty() ? "" : "，未放置 " + notRestored.size() + " 个"));
        if (notRestored.isEmpty()) result.restoreOk++;
        else if (!restored.isEmpty()) result.restorePartial++;
        else result.restoreFail++;
        if (!notRestored.isEmpty()) {
            result.keepStaging = true;
            result.lines.add("  未放置：" + join(notRestored, "；")
                    + "，数据保留在暂存目录");
        }
    }

    // ------------------------------------------- normal-mode direct placement

    /** Outcome of placing one bundle's external dirs with plain file IO. */
    public static final class PlacementResult {
        /** "dir → /target/path" entries actually placed and verified. */
        public final List<String> placed = new ArrayList<>();
        /** "dir（原因）" entries not placed; staging must be kept. */
        public final List<String> notPlaced = new ArrayList<>();
        /** Extra report lines (backups, skipped links). */
        public final List<String> lines = new ArrayList<>();

        public boolean allPlaced() { return notPlaced.isEmpty(); }
    }

    /**
     * NORMAL-mode placement, called right after the system installer
     * confirms this app: with "all files access" granted, put the external
     * data directories (obb / external-data / media) directly into their
     * real positions using plain file IO - best-effort backup of existing
     * contents first, then clear + copy + per-file size verification.
     * Internal dirs can never be placed this way and are reported as such.
     * Scoped storage may still refuse writes under Android/data or obb on
     * some ROMs; every failure is reported, never faked as placed.
     */
    public static PlacementResult placeExternalDirsNormal(BundleInfo bundle,
                                                          Progress progress) {
        return placeExternalDirsNormal(bundle,
                new File("/storage/emulated/0"), progress);
    }

    /** Storage-root-parameterized variant, for host tests. */
    public static PlacementResult placeExternalDirsNormal(BundleInfo bundle,
                                                          File storageRoot,
                                                          Progress progress) {
        PlacementResult result = new PlacementResult();
        Meta meta = bundle.meta;
        String pkg = meta.pkg;
        String label = meta.label == null || meta.label.isEmpty() ? pkg : meta.label;
        for (String dir : DIR_NAMES) {
            if (!Boolean.TRUE.equals(meta.dirs.get(dir))) continue;
            if (PrivilegeMode.isInternalBundleDir(dir)) {
                result.notPlaced.add(dir + "（普通权限放不了内部数据，"
                        + "需 Root 或 Shizuku uid0）");
                continue;
            }
            File srcDir = new File(bundle.dir, dir);
            if (!srcDir.isDirectory()) {
                result.notPlaced.add(dir + "（包内缺少该目录）");
                continue;
            }
            File target = externalTarget(storageRoot, dir, pkg);
            if (progress != null) {
                progress.onStage("正在放置数据目录 " + dir + " → "
                        + target.getAbsolutePath() + "（" + label + "）…");
            }
            try {
                placeOneExternalDir(srcDir, target, storageRoot, pkg, dir, result);
                result.placed.add(dir + " → " + target.getAbsolutePath());
            } catch (Exception e) {
                result.notPlaced.add(dir + "（放置失败：" + e.getMessage() + "）");
            }
        }
        return result;
    }

    /** External target under a storage root; pkg must already validate. */
    static File externalTarget(File storageRoot, String dirName, String pkg) {
        if (!isValidPackage(pkg)) throw new IllegalArgumentException("bad package: " + pkg);
        if ("obb".equals(dirName)) return new File(storageRoot, "Android/obb/" + pkg);
        if ("external-data".equals(dirName)) {
            return new File(storageRoot, "Android/data/" + pkg);
        }
        if ("media".equals(dirName)) return new File(storageRoot, "Android/media/" + pkg);
        throw new IllegalArgumentException("not an external bundle dir: " + dirName);
    }

    private static void placeOneExternalDir(File srcDir, File target,
                                            File storageRoot, String pkg,
                                            String dir, PlacementResult result)
            throws Exception {
        if (target.exists() && !target.isDirectory()) {
            throw new IOException("目标位置已被同名文件占用：" + target.getAbsolutePath());
        }
        if (target.isDirectory() && isSymlink(target)) {
            throw new IOException("目标目录是符号链接，拒绝写入：" + target.getAbsolutePath());
        }
        // Best-effort backup of whatever is already there.
        String[] existing = target.isDirectory() ? target.list() : null;
        if (existing != null && existing.length > 0) {
            File backup = new File(storageRoot,
                    "ShareBridgeBackup/" + pkg + "-" + backupStamp() + "/" + dir);
            try {
                int[] skipped = new int[1];
                copyContentsPlain(target, backup, skipped);
                result.lines.add("  现有 " + dir + " 已备份到 " + backup.getAbsolutePath());
            } catch (Exception e) {
                result.lines.add("  现有 " + dir + " 备份失败（" + e.getMessage()
                        + "），仍继续放置");
            }
        }
        if (!target.isDirectory() && !target.mkdirs() && !target.isDirectory()) {
            throw new IOException("无法创建目标目录（scoped storage 可能拒绝）："
                    + target.getAbsolutePath());
        }
        clearContentsPlain(target);
        int[] skipped = new int[1];
        copyContentsPlain(srcDir, target, skipped);
        if (skipped[0] > 0) {
            result.lines.add("  " + dir + " 跳过 " + skipped[0] + " 项（链接/特殊文件）");
        }
        verifyPlaced(srcDir, target, dir);
    }

    private static String backupStamp() {
        return new java.text.SimpleDateFormat("yyyyMMdd-HHmmss",
                java.util.Locale.US).format(new java.util.Date());
    }

    /**
     * Symlink test without java.nio (minSdk 21): the canonical path of a
     * link differs from canonical-parent + name.
     */
    private static boolean isSymlink(File f) {
        try {
            File parent = f.getAbsoluteFile().getParentFile();
            if (parent == null) return false;
            String expected = new File(parent.getCanonicalPath(), f.getName())
                    .getPath();
            return !expected.equals(f.getCanonicalPath());
        } catch (IOException e) {
            return true;
        }
    }

    /**
     * Copies contents (incl. hidden) src → dst with plain IO. Symlinks and
     * special files are skipped and counted; any real copy failure throws
     * so the caller reports the directory as not placed.
     */
    private static void copyContentsPlain(File src, File dst, int[] skipped)
            throws IOException {
        if (!dst.isDirectory() && !dst.mkdirs() && !dst.isDirectory()) {
            throw new IOException("无法创建目录 " + dst.getAbsolutePath());
        }
        File[] kids = src.listFiles();
        if (kids == null) {
            throw new IOException("无法读取目录 " + src.getAbsolutePath());
        }
        for (File kid : kids) {
            if (isSymlink(kid)) { skipped[0]++; continue; }
            File out = new File(dst, kid.getName());
            if (kid.isDirectory()) {
                copyContentsPlain(kid, out, skipped);
                out.setLastModified(kid.lastModified());
            } else if (kid.isFile()) {
                copyFilePlain(kid, out);
            } else {
                skipped[0]++;
            }
        }
    }

    private static void copyFilePlain(File src, File dst) throws IOException {
        InputStream in = new FileInputStream(src);
        try {
            java.io.OutputStream out = new java.io.FileOutputStream(dst);
            try {
                byte[] buf = new byte[128 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                out.flush();
            } finally {
                out.close();
            }
        } finally {
            in.close();
        }
        if (dst.length() != src.length()) {
            throw new IOException("拷贝不完整 " + dst.getAbsolutePath()
                    + "（" + dst.length() + "/" + src.length() + " 字节）");
        }
        dst.setLastModified(src.lastModified());
    }

    /** Deletes a directory's contents; links are unlinked, never followed. */
    private static void clearContentsPlain(File dir) throws IOException {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File kid : kids) {
            if (!isSymlink(kid) && kid.isDirectory()) clearContentsPlain(kid);
            if (!kid.delete()) {
                throw new IOException("无法清理目标目录中的 " + kid.getAbsolutePath());
            }
        }
    }

    /** Every regular source file must exist at the target with equal size. */
    private static void verifyPlaced(File src, File dst, String dir)
            throws IOException {
        File[] kids = src.listFiles();
        if (kids == null) throw new IOException("放置后无法核对 " + dir);
        for (File kid : kids) {
            if (isSymlink(kid)) continue;
            File out = new File(dst, kid.getName());
            if (kid.isDirectory()) {
                if (!out.isDirectory()) {
                    throw new IOException("放置核对失败，缺少目录 " + out.getAbsolutePath());
                }
                verifyPlaced(kid, out, dir);
            } else if (kid.isFile()) {
                if (!out.isFile() || out.length() != kid.length()) {
                    throw new IOException("放置核对失败 " + out.getAbsolutePath());
                }
            }
        }
    }

    /** Backs up non-empty internal data (Root); returns a report line or null. */
    private static String backupInternal(PrivShell shell, String pkg, Progress progress) {
        String internalTarget = targetPathFor("internal-data", pkg);
        PrivShell.Result check = shell.exec("[ -d " + PrivShell.quote(internalTarget)
                + " ] && [ -n \"$(ls -A " + PrivShell.quote(internalTarget)
                + " 2>/dev/null)\" ]", 30);
        if (!check.ok()) return null;
        String backupDir = backupRoot(pkg) + "/internal-data";
        String space = backupSpaceNote(shell, internalTarget);
        if (space != null) return space;
        if (progress != null) progress.onStage("备份现有数据（" + pkg + "）…");
        try {
            List<String> ex = new ArrayList<>();
            ex.add("lib");
            copyDirContents(shell, internalTarget, backupDir, ex);
            return "现有数据已备份到 " + backupDir;
        } catch (Exception e) {
            return "备份失败（" + e.getMessage() + "），仍继续恢复";
        }
    }

    /** Best-effort backup of external dirs before ADB-mode overwrite. */
    private static String backupExternal(PrivShell shell, String pkg, Meta meta,
                                         Progress progress) {
        List<String> done = new ArrayList<>();
        for (String dir : DIR_NAMES) {
            if (PrivilegeMode.isInternalBundleDir(dir)) continue;
            if (!Boolean.TRUE.equals(meta.dirs.get(dir))) continue;
            String target = targetPathFor(dir, pkg);
            PrivShell.Result check = shell.exec("[ -d " + PrivShell.quote(target)
                    + " ] && [ -n \"$(ls -A " + PrivShell.quote(target)
                    + " 2>/dev/null)\" ]", 30);
            if (!check.ok()) continue;
            if (progress != null) progress.onStage("备份现有 " + dir + "（" + pkg + "）…");
            try {
                copyDirContents(shell, target, backupRoot(pkg) + "/" + dir,
                        new ArrayList<String>());
                done.add(dir);
            } catch (Exception ignored) {
                // Best effort only; restore proceeds regardless.
            }
        }
        return done.isEmpty() ? null
                : "现有外部数据已备份（" + join(done, "、") + "）到 " + backupRoot(pkg);
    }

    private static String backupRoot(String pkg) {
        String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss",
                java.util.Locale.US).format(new java.util.Date());
        return "/storage/emulated/0/ShareBridgeBackup/" + pkg + "-" + stamp;
    }

    /** Returns a skip-backup note when storage cannot hold the copy. */
    private static String backupSpaceNote(PrivShell shell, String internalTarget) {
        PrivShell.Result du = shell.exec("du -sk " + PrivShell.quote(internalTarget)
                + " 2>/dev/null", 120);
        if (du.ok()) {
            try {
                long need = Long.parseLong(du.stdout.trim().split("\\s+")[0]) * 1024L;
                long usable = new File("/storage/emulated/0").getUsableSpace();
                if (usable > 0 && need > usable) {
                    return "备份跳过：空间不足（需要约 " + Fmt.bytes(need) + "）";
                }
            } catch (Exception ignored) { }
        }
        return null;
    }

    private static int appUid(PrivShell shell, String pkg) {
        PrivShell.Result stat = shell.exec("stat -c %u "
                + PrivShell.quote(targetPathFor("internal-data", pkg)), 30);
        if (stat.ok()) {
            try {
                int uid = Integer.parseInt(stat.stdout.trim().split("\\s+")[0]);
                if (uid > 0) return uid;
            } catch (Exception ignored) { }
        }
        PrivShell.Result dump = shell.exec(
                "dumpsys package " + PrivShell.quote(pkg), 60, 1024 * 1024);
        Matcher m = Pattern.compile("userId=(\\d+)").matcher(dump.stdout);
        if (m.find()) {
            try { return Integer.parseInt(m.group(1)); } catch (Exception ignored) { }
        }
        return -1;
    }

    // ------------------------------------------------------------ shell bits

    /**
     * Copies the <em>contents</em> of src into dst (created if needed),
     * including hidden entries. Top-level symlinks and special files are
     * skipped and counted; one bad entry never aborts the rest. Excluded
     * names are fixed literals chosen by our code, never peer input.
     *
     * @return number of skipped top-level entries
     */
    static int copyDirContents(PrivShell shell, String src, String dst,
                               List<String> excludes) throws Exception {
        StringBuilder script = new StringBuilder();
        script.append("src=").append(PrivShell.quote(src)).append("; ");
        script.append("dst=").append(PrivShell.quote(dst)).append("; ");
        script.append("mkdir -p \"$dst\" || exit 1; skip=0; ");
        script.append("for e in \"$src\"/* \"$src\"/.[!.]* \"$src\"/..?*; do ");
        script.append("[ -e \"$e\" ] || [ -L \"$e\" ] || continue; ");
        script.append("n=${e##*/}; ");
        if (!excludes.isEmpty()) {
            script.append("case \"$n\" in ");
            for (int i = 0; i < excludes.size(); i++) {
                if (i > 0) script.append('|');
                script.append(PrivShell.quote(excludes.get(i)));
            }
            script.append(") skip=$((skip+1)); continue;; esac; ");
        }
        script.append("if [ -L \"$e\" ]; then skip=$((skip+1)); continue; fi; ");
        script.append("if [ -d \"$e\" ] || [ -f \"$e\" ]; then ");
        script.append("cp -a \"$e\" \"$dst/\" || skip=$((skip+1)); ");
        script.append("else skip=$((skip+1)); fi; ");
        script.append("done; echo \"SKIP=$skip\"");
        PrivShell.Result r = shell.exec(script.toString(), 600);
        if (!r.ok()) {
            throw new Exception("拷贝失败 " + src + " → " + dst + "：" + r.describe());
        }
        return parseSkip(r.stdout);
    }

    /** Shell script clearing a directory's contents, optionally keeping lib. */
    static String clearDirScript(String target, boolean keepLib) {
        StringBuilder script = new StringBuilder();
        script.append("dst=").append(PrivShell.quote(target)).append("; ");
        script.append("mkdir -p \"$dst\" || exit 1; ");
        script.append("for e in \"$dst\"/* \"$dst\"/.[!.]* \"$dst\"/..?*; do ");
        script.append("[ -e \"$e\" ] || [ -L \"$e\" ] || continue; ");
        if (keepLib) {
            script.append("n=${e##*/}; [ \"$n\" = 'lib' ] && continue; ");
        }
        script.append("rm -rf \"$e\" || exit 1; ");
        script.append("done");
        return script.toString();
    }

    /** Parses SKIP=n markers from copy scripts (public for host tests). */
    public static int parseSkip(String stdout) {
        if (stdout == null) return 0;
        Matcher m = Pattern.compile("SKIP=(\\d+)").matcher(stdout);
        int total = 0;
        while (m.find()) {
            try { total += Integer.parseInt(m.group(1)); } catch (Exception ignored) { }
        }
        return total;
    }

    private static String join(List<String> parts, String sep) {
        StringBuilder b = new StringBuilder();
        for (String p : parts) {
            if (b.length() > 0) b.append(sep);
            b.append(p);
        }
        return b.toString();
    }

    private static String readText(File f) throws IOException {
        InputStream in = new FileInputStream(f);
        try {
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            return buf.toString("UTF-8");
        } finally {
            in.close();
        }
    }
}
