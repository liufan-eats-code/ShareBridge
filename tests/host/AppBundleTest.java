/*
 * ShareBridge host test: AppBundle pure logic (no network, no su).
 * Package validation incl. injection attempts, meta.json round-trip via the
 * hand-rolled JSON codec, bundle rel recognition, target path templates,
 * APK name sanitizing and SKIP marker parsing. Not part of the APK.
 */
import com.sharebridge.app.AppBundle;

import java.util.Arrays;
import java.util.List;

public final class AppBundleTest {

    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        testPackageValidation();
        testMetaRoundTrip();
        testMetaRejectsBadInput();
        testBundleRelRecognition();
        testTargetPaths();
        testApkNameSanitizing();
        testParseSkip();
        testBundleDirsFromRels();
        testPlaceExternalDirsNormal();
        System.out.println("APP BUNDLE TESTS PASSED (" + passed + ")");
    }

    private static void testPackageValidation() {
        check(AppBundle.isValidPackage("com.example.app"), "normal pkg");
        check(AppBundle.isValidPackage("com.example.my_app2"), "underscore/digit segment");
        check(AppBundle.isValidPackage("android"), "single segment");
        check(AppBundle.isValidPackage("a.b"), "short segments");
        // Injection / traversal attempts must all fail.
        check(!AppBundle.isValidPackage("../com.example"), "dotdot prefix");
        check(!AppBundle.isValidPackage("com.example/../x"), "traversal segment");
        check(!AppBundle.isValidPackage("com.example;rm -rf /"), "shell injection");
        check(!AppBundle.isValidPackage("com.example app"), "space");
        check(!AppBundle.isValidPackage("com.example/app"), "slash");
        check(!AppBundle.isValidPackage("com..example"), "empty segment");
        check(!AppBundle.isValidPackage(".com.example"), "leading dot");
        check(!AppBundle.isValidPackage("com.example."), "trailing dot");
        check(!AppBundle.isValidPackage("1com.example"), "digit-led segment");
        check(!AppBundle.isValidPackage("com.example'"), "quote");
        check(!AppBundle.isValidPackage("com.example$(id)"), "command substitution");
        check(!AppBundle.isValidPackage(""), "empty");
        check(!AppBundle.isValidPackage(null), "null");
    }

    private static void testMetaRoundTrip() throws Exception {
        AppBundle.Meta meta = new AppBundle.Meta();
        meta.pkg = "com.example.game";
        meta.label = "示例 \"游戏\" \\ 测试\n换行";
        meta.versionCode = 12345678901L;
        meta.versionName = "1.2.3-beta";
        meta.apks.add("base.apk");
        meta.apks.add("split_config.arm64_v8a.apk");
        meta.dirs.put("obb", true);
        meta.dirs.put("external-data", true);
        meta.dirs.put("internal-data", true);
        meta.dirs.put("user-de", false);
        meta.dirs.put("media", false);
        meta.includeCache = true;
        meta.createdAt = 1700000000000L;
        meta.skipped = 7;

        AppBundle.Meta back = AppBundle.Meta.parse(meta.toJson());
        check(back.format == 1, "format");
        check("com.example.game".equals(back.pkg), "pkg round-trip");
        check(meta.label.equals(back.label), "label with quotes/backslash/newline: " + back.label);
        check(back.versionCode == 12345678901L, "versionCode long");
        check("1.2.3-beta".equals(back.versionName), "versionName");
        check(back.apks.size() == 2 && "base.apk".equals(back.apks.get(0))
                && "split_config.arm64_v8a.apk".equals(back.apks.get(1)), "apks list");
        check(Boolean.TRUE.equals(back.dirs.get("obb")), "obb true");
        check(Boolean.FALSE.equals(back.dirs.get("user-de")), "user-de false");
        check(back.includeCache, "includeCache");
        check(back.createdAt == 1700000000000L, "createdAt");
        check(back.skipped == 7, "skipped");
    }

    private static void testMetaRejectsBadInput() {
        expectParseFail("{\"format\":2,\"package\":\"com.example\"}", "format 2");
        expectParseFail("{\"format\":1,\"package\":\"../evil\"}", "traversal pkg in meta");
        expectParseFail("{\"format\":1,\"package\":\"com.example;id\"}", "injection pkg in meta");
        expectParseFail("not json", "garbage");
        expectParseFail("{\"format\":1,\"package\":\"com.example\"} extra", "trailing junk");
        // Unknown dir names are dropped, known ones kept.
        try {
            AppBundle.Meta m = AppBundle.Meta.parse(
                    "{\"format\":1,\"package\":\"com.example\","
                            + "\"dirs\":{\"internal-data\":true,\"../../etc\":true,\"evil\":true}}");
            check(m.dirs.size() == 1 && Boolean.TRUE.equals(m.dirs.get("internal-data")),
                    "unknown dirs dropped: " + m.dirs);
        } catch (Exception e) {
            check(false, "unknown-dir meta should parse: " + e.getMessage());
        }
    }

    private static void expectParseFail(String json, String what) {
        try {
            AppBundle.Meta.parse(json);
            check(false, "parse should fail: " + what);
        } catch (Exception e) {
            check(true, "parse fails: " + what);
        }
    }

    private static void testBundleRelRecognition() {
        List<String> rels = Arrays.asList(
                "ShareBridgeApp/com.example.game/meta.json",
                "ShareBridgeApp/com.example.game/apk/base.apk",
                "ShareBridgeApp/com.example.game/internal-data/shared_prefs/a.xml",
                "ShareBridgeApp/org.other.app/meta.json",
                "ShareBridgeApp/com.example.game/meta.json", // duplicate
                "ShareBridgeApp/../meta.json",
                "ShareBridgeApp/com.bad;pkg/meta.json",
                "Other/com.example/meta.json",
                "meta.json",
                "ShareBridgeApp/com.example.game/sub/meta.json");
        List<String> pkgs = AppBundle.bundlePackagesFromRels(rels);
        check(pkgs.size() == 2, "two bundles: " + pkgs);
        check("com.example.game".equals(pkgs.get(0)), "first pkg");
        check("org.other.app".equals(pkgs.get(1)), "second pkg");
        check(AppBundle.bundlePackagesFromRels(null).isEmpty(), "null rels");
        check(AppBundle.bundlePackageOfRel("ShareBridgeApp/com.example/meta.json")
                .equals("com.example"), "single rel");
    }

    private static void testTargetPaths() {
        String pkg = "com.example.game";
        check("/storage/emulated/0/Android/obb/com.example.game"
                .equals(AppBundle.targetPathFor("obb", pkg)), "obb target");
        check("/storage/emulated/0/Android/data/com.example.game"
                .equals(AppBundle.targetPathFor("external-data", pkg)), "external target");
        check("/data/user/0/com.example.game"
                .equals(AppBundle.targetPathFor("internal-data", pkg)), "internal target");
        check("/data/user_de/0/com.example.game"
                .equals(AppBundle.targetPathFor("user-de", pkg)), "user-de target");
        check("/storage/emulated/0/Android/media/com.example.game"
                .equals(AppBundle.targetPathFor("media", pkg)), "media target");
        boolean threw = false;
        try {
            AppBundle.targetPathFor("../../etc", pkg);
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        check(threw, "unknown dir throws");
        threw = false;
        try {
            AppBundle.targetPathFor("internal-data", "../evil");
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        check(threw, "bad pkg throws");
        for (String d : AppBundle.DIR_NAMES) {
            check(AppBundle.isKnownDir(d), "known dir " + d);
        }
        check(!AppBundle.isKnownDir("cache"), "cache not a bundle dir");
    }

    private static void testApkNameSanitizing() {
        check("base.apk".equals(AppBundle.sanitizeApkName("base.apk")), "plain apk");
        check("split_config.en.apk".equals(
                AppBundle.sanitizeApkName("split_config.en.apk")), "split apk");
        check("base.apk".equals(AppBundle.sanitizeApkName("/data/app/x/base.apk")),
                "path reduced to basename");
        check("base.apk".equals(AppBundle.sanitizeApkName("../../base.apk")),
                "traversal reduced to basename");
        check(AppBundle.sanitizeApkName("../evil.sh") == null, "non-apk rejected");
        check(AppBundle.sanitizeApkName("base.apk;id") == null, "injection rejected");
        check(AppBundle.sanitizeApkName("base apk.apk") == null, "space rejected");
        check(AppBundle.sanitizeApkName(".hidden.apk") == null, "dotfile rejected");
        check(AppBundle.sanitizeApkName("a..apk") == null, "double dot rejected");
        check(AppBundle.sanitizeApkName("") == null, "empty rejected");
        check(AppBundle.sanitizeApkName(null) == null, "null rejected");
    }

    private static void testParseSkip() {
        check(AppBundle.parseSkip("SKIP=3\n") == 3, "skip 3");
        check(AppBundle.parseSkip("noise\nSKIP=2\nmore SKIP=5\n") == 7, "skip sums");
        check(AppBundle.parseSkip("") == 0, "skip empty");
        check(AppBundle.parseSkip(null) == 0, "skip null");
    }

    private static void testBundleDirsFromRels() {
        List<String> rels = Arrays.asList(
                "ShareBridgeApp/com.example.game/meta.json",
                "ShareBridgeApp/com.example.game/apk/base.apk",
                "ShareBridgeApp/com.example.game/internal-data/shared_prefs/a.xml",
                "ShareBridgeApp/com.example.game/obb/main.1.obb",
                "ShareBridgeApp/com.example.game/external-data", // empty-dir entry
                "ShareBridgeApp/org.other.app/media/pic.jpg",
                "ShareBridgeApp/com.example.game/evil-dir/x",
                "ShareBridgeApp/com.bad;pkg/internal-data/x",
                "Other/com.example/internal-data/x");
        java.util.Map<String, java.util.Set<String>> dirs =
                AppBundle.bundleDirsFromRels(rels);
        check(dirs.size() == 2, "dirs two pkgs: " + dirs.keySet());
        check(dirs.get("com.example.game").contains("internal-data"), "internal seen");
        check(dirs.get("com.example.game").contains("obb"), "obb seen");
        check(dirs.get("com.example.game").contains("external-data"), "empty dir seen");
        check(!dirs.get("com.example.game").contains("evil-dir"), "unknown dir dropped");
        check(dirs.get("org.other.app").contains("media"), "media seen");
        check(AppBundle.bundleDirsFromRels(null).isEmpty(), "null dirs rels");
    }

    private static void testPlaceExternalDirsNormal() throws Exception {
        java.io.File root = java.nio.file.Files.createTempDirectory("sb-place")
                .toFile();
        try {
            // Staged bundle: obb + external-data + media + internal-data.
            java.io.File stage = new java.io.File(root, "stage");
            java.io.File bundleDir = new java.io.File(stage,
                    "ShareBridgeApp/com.example.game");
            write(new java.io.File(bundleDir, "apk/base.apk"), "apk");
            write(new java.io.File(bundleDir, "obb/main.obb"), "obb-bytes");
            write(new java.io.File(bundleDir, "external-data/files/save.dat"), "save");
            write(new java.io.File(bundleDir, "external-data/.hidden"), "h");
            write(new java.io.File(bundleDir, "media/pic.jpg"), "jpg");
            write(new java.io.File(bundleDir, "internal-data/shared_prefs/a.xml"), "x");
            AppBundle.Meta meta = new AppBundle.Meta();
            meta.pkg = "com.example.game";
            meta.label = "Game";
            meta.apks.add("base.apk");
            meta.dirs.put("obb", true);
            meta.dirs.put("external-data", true);
            meta.dirs.put("media", true);
            meta.dirs.put("internal-data", true);
            write(new java.io.File(bundleDir, "meta.json"), meta.toJson());

            // Pre-existing external data must be backed up, then replaced.
            java.io.File storage = new java.io.File(root, "storage");
            write(new java.io.File(storage,
                    "Android/data/com.example.game/files/old.dat"), "old");
            // A symlink inside the bundle must be skipped, never followed.
            try {
                java.nio.file.Files.createSymbolicLink(
                        new java.io.File(bundleDir, "media/link.jpg").toPath(),
                        new java.io.File(bundleDir, "media/pic.jpg").toPath());
            } catch (Exception ignored) { }

            List<AppBundle.BundleInfo> bundles = AppBundle.listBundles(stage);
            check(bundles.size() == 1, "one bundle listed");
            final List<String> stages = new java.util.ArrayList<>();
            AppBundle.PlacementResult r = AppBundle.placeExternalDirsNormal(
                    bundles.get(0), storage, new AppBundle.Progress() {
                        @Override public void onStage(String m) { stages.add(m); }
                    });
            check(r.placed.size() == 3, "three external placed: " + r.placed);
            check(r.notPlaced.size() == 1
                    && r.notPlaced.get(0).contains("internal-data"),
                    "internal not placed: " + r.notPlaced);
            check(!r.allPlaced(), "not all placed (internal)");
            check("obb-bytes".equals(read(new java.io.File(storage,
                    "Android/obb/com.example.game/main.obb"))), "obb in place");
            check("save".equals(read(new java.io.File(storage,
                    "Android/data/com.example.game/files/save.dat"))), "external in place");
            check(new java.io.File(storage,
                    "Android/data/com.example.game/.hidden").isFile(), "hidden placed");
            check(!new java.io.File(storage,
                    "Android/data/com.example.game/files/old.dat").exists(),
                    "old external cleared");
            check("jpg".equals(read(new java.io.File(storage,
                    "Android/media/com.example.game/pic.jpg"))), "media in place");
            check(!new java.io.File(storage,
                    "Android/media/com.example.game/link.jpg").exists(),
                    "symlink not followed");
            boolean backupFound = false;
            java.io.File[] backups = new java.io.File(storage,
                    "ShareBridgeBackup").listFiles();
            if (backups != null) {
                for (java.io.File b : backups) {
                    if (new java.io.File(b,
                            "external-data/files/old.dat").isFile()) backupFound = true;
                }
            }
            check(backupFound, "existing external backed up");
            check(stages.size() == 3 && stages.get(0).contains("正在放置数据目录"),
                    "placement progress stages: " + stages);

            // Target blocked by a same-name file: honest failure, no fake.
            java.io.File storage2 = new java.io.File(root, "storage2");
            write(new java.io.File(storage2, "Android/obb/com.example.game"), "file");
            AppBundle.PlacementResult r2 = AppBundle.placeExternalDirsNormal(
                    bundles.get(0), storage2, null);
            boolean obbFailed = false;
            for (String n : r2.notPlaced) if (n.startsWith("obb")) obbFailed = true;
            check(obbFailed, "blocked obb reported not placed: " + r2.notPlaced);
            check(r2.placed.size() == 2, "other dirs still placed: " + r2.placed);
        } finally {
            deleteTree(root);
        }
    }

    private static void write(java.io.File f, String content) throws Exception {
        f.getParentFile().mkdirs();
        java.io.FileOutputStream out = new java.io.FileOutputStream(f);
        try { out.write(content.getBytes("UTF-8")); } finally { out.close(); }
    }

    private static String read(java.io.File f) throws Exception {
        return new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8");
    }

    private static void deleteTree(java.io.File f) {
        java.io.File[] kids = f.listFiles();
        if (kids != null) for (java.io.File k : kids) deleteTree(k);
        f.delete();
    }

    private static void check(boolean cond, String what) {
        if (!cond) throw new AssertionError("FAILED: " + what);
        passed++;
    }
}
