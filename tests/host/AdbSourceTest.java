import com.sharebridge.app.AdbSource;
import com.sharebridge.app.PrivilegeMode;

/**
 * Host tests for the ADB dual-source choice (built-in wireless debugging
 * vs external Shizuku): pref round-trip and the capability matrix,
 * including Shizuku uid 0 unlocking Root level inside ADB mode.
 * No network, no Android runtime.
 */
public final class AdbSourceTest {
    private static int checks;
    private static int failures;

    private static void check(boolean cond, String name) {
        checks++;
        if (!cond) {
            failures++;
            System.out.println("FAIL: " + name);
        }
    }

    public static void main(String[] args) {
        // ---- pref persistence values
        check(AdbSource.fromPref("builtin") == AdbSource.BUILTIN, "pref builtin");
        check(AdbSource.fromPref("shizuku") == AdbSource.SHIZUKU, "pref shizuku");
        check(AdbSource.fromPref(null) == AdbSource.BUILTIN, "pref null defaults builtin");
        check(AdbSource.fromPref("bogus") == AdbSource.BUILTIN, "pref bogus defaults builtin");
        check(AdbSource.fromPref("") == AdbSource.BUILTIN, "pref empty defaults builtin");
        for (AdbSource s : AdbSource.values()) {
            check(AdbSource.fromPref(s.prefValue) == s, "pref round-trip " + s);
        }

        // ---- level matrix: mode x source x shizuku uid
        check(AdbSource.levelFor(PrivilegeMode.NORMAL, AdbSource.BUILTIN, -1) == 0,
                "normal builtin level 0");
        check(AdbSource.levelFor(PrivilegeMode.NORMAL, AdbSource.SHIZUKU, 0) == 0,
                "normal shizuku uid0 still level 0");
        check(AdbSource.levelFor(PrivilegeMode.ROOT, AdbSource.BUILTIN, -1) == 2,
                "root builtin level 2");
        check(AdbSource.levelFor(PrivilegeMode.ROOT, AdbSource.SHIZUKU, 2000) == 2,
                "root shizuku level 2");
        check(AdbSource.levelFor(PrivilegeMode.ADB, AdbSource.BUILTIN, -1) == 1,
                "adb builtin level 1");
        check(AdbSource.levelFor(PrivilegeMode.ADB, AdbSource.BUILTIN, 0) == 1,
                "adb builtin ignores shizuku uid");
        check(AdbSource.levelFor(PrivilegeMode.ADB, AdbSource.SHIZUKU, 2000) == 1,
                "adb shizuku uid2000 level 1");
        check(AdbSource.levelFor(PrivilegeMode.ADB, AdbSource.SHIZUKU, 0) == 2,
                "adb shizuku uid0 level 2 (root)");
        check(AdbSource.levelFor(PrivilegeMode.ADB, AdbSource.SHIZUKU, -1) == 1,
                "adb shizuku unknown uid level 1 (no silent upgrade)");
        check(AdbSource.levelFor(null, AdbSource.SHIZUKU, 0) == 0, "null mode level 0");

        // PrivilegeMode delegates to the same matrix.
        check(PrivilegeMode.ADB.effectiveLevel(AdbSource.SHIZUKU, 0) == 2,
                "mode delegate shizuku uid0");
        check(PrivilegeMode.ADB.effectiveLevel(AdbSource.SHIZUKU, 2000) == 1,
                "mode delegate shizuku uid2000");
        check(PrivilegeMode.ADB.effectiveLevel() == 1, "mode default adb level 1");

        // ---- capability consequences of Shizuku uid 0
        int shizukuRoot = AdbSource.levelFor(PrivilegeMode.ADB, AdbSource.SHIZUKU, 0);
        int shizukuShell = AdbSource.levelFor(PrivilegeMode.ADB, AdbSource.SHIZUKU, 2000);
        int builtin = AdbSource.levelFor(PrivilegeMode.ADB, AdbSource.BUILTIN, -1);
        check(PrivilegeMode.canAccessBundleDir(shizukuRoot, "internal-data"),
                "shizuku uid0 can internal-data");
        check(PrivilegeMode.canAccessBundleDir(shizukuRoot, "user-de"),
                "shizuku uid0 can user-de");
        check(PrivilegeMode.canFixOwnership(shizukuRoot),
                "shizuku uid0 can chown/restorecon");
        check(!PrivilegeMode.canAccessBundleDir(shizukuShell, "internal-data"),
                "shizuku uid2000 cannot internal-data");
        check(!PrivilegeMode.canAccessBundleDir(builtin, "internal-data"),
                "builtin cannot internal-data");
        check(PrivilegeMode.canAccessBundleDir(shizukuShell, "obb")
                        && PrivilegeMode.canAccessBundleDir(builtin, "external-data"),
                "shell sources can external dirs");
        check(AdbSource.isShizukuRoot(PrivilegeMode.ADB, AdbSource.SHIZUKU, 0),
                "isShizukuRoot true");
        check(!AdbSource.isShizukuRoot(PrivilegeMode.ADB, AdbSource.SHIZUKU, 2000),
                "isShizukuRoot false uid2000");
        check(!AdbSource.isShizukuRoot(PrivilegeMode.ADB, AdbSource.BUILTIN, 0),
                "isShizukuRoot false builtin");
        check(!AdbSource.isShizukuRoot(PrivilegeMode.ROOT, AdbSource.SHIZUKU, 0),
                "isShizukuRoot false root mode");

        // ---- UI text mentions the active source / root level
        check(PrivilegeMode.ADB.sendDescription(AdbSource.SHIZUKU, 2000)
                .contains("外置 Shizuku"), "send desc shizuku");
        check(PrivilegeMode.ADB.sendDescription(AdbSource.BUILTIN, -1)
                .contains("内置无线调试"), "send desc builtin");
        check(PrivilegeMode.ADB.sendDescription(AdbSource.SHIZUKU, 0)
                .contains("uid=0"), "send desc shizuku root");
        check(PrivilegeMode.ADB.receiveDescription(AdbSource.SHIZUKU, 0)
                .contains("uid=0"), "receive desc shizuku root");
        check(PrivilegeMode.appTransferScope(shizukuRoot).contains("全部数据"),
                "scope shizuku root full");
        check(PrivilegeMode.appTransferScope(shizukuShell).contains("不含内部数据"),
                "scope shizuku shell external only");

        System.out.println("AdbSourceTest: " + checks + " checks, "
                + failures + " failures");
        if (failures > 0) System.exit(1);
    }
}
