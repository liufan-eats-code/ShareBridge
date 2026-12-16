import com.sharebridge.app.MediaLibrary;
import com.sharebridge.app.MediaLibrary.Category;

/** Host tests for media-picker pure logic. No network/Android. */
public final class MediaLibraryTest {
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

    public static void main(String[] args) {
        // Permission mapping across API levels.
        eq(null, MediaLibrary.permissionFor(Category.PHOTOS, 21), "api21 no runtime perm");
        eq(null, MediaLibrary.permissionFor(Category.RECORDINGS, 22), "api22 no runtime perm");
        eq("android.permission.READ_EXTERNAL_STORAGE",
                MediaLibrary.permissionFor(Category.RECORDINGS, 23), "api23 storage");
        eq("android.permission.READ_EXTERNAL_STORAGE",
                MediaLibrary.permissionFor(Category.VIDEOS, 32), "api32 storage");
        eq("android.permission.READ_MEDIA_AUDIO",
                MediaLibrary.permissionFor(Category.RECORDINGS, 33), "api33 audio");
        eq("android.permission.READ_MEDIA_IMAGES",
                MediaLibrary.permissionFor(Category.PHOTOS, 33), "api33 images");
        eq("android.permission.READ_MEDIA_VIDEO",
                MediaLibrary.permissionFor(Category.VIDEOS, 35), "api35 video");
        eq(null, MediaLibrary.partialPermissionFor(Category.PHOTOS, 33), "api33 no partial");
        eq("android.permission.READ_MEDIA_VISUAL_USER_SELECTED",
                MediaLibrary.partialPermissionFor(Category.VIDEOS, 34), "api34 partial video");
        eq(null, MediaLibrary.partialPermissionFor(Category.RECORDINGS, 34),
                "recordings never partial");

        // Recorder-directory detection: AOSP, MIUI/HyperOS, OEM variants.
        check(MediaLibrary.isRecording("Recordings/", null, null), "aosp recordings");
        check(MediaLibrary.isRecording("Recordings/Call recordings/",
                null, null), "aosp call recordings");
        check(MediaLibrary.isRecording(null,
                "/storage/emulated/0/MIUI/sound_recorder/call_rec/a.m4a", null),
                "miui sound_recorder data path");
        check(MediaLibrary.isRecording("MIUI/sound_recorder/app_rec/",
                null, null), "hyperos app_rec");
        check(MediaLibrary.isRecording("Sounds/Recordings/", null, null),
                "hyperos sounds/recordings");
        check(MediaLibrary.isRecording("录音/", null, null), "chinese recordings dir");
        check(MediaLibrary.isRecording(null, null, "Recordings"), "bucket recordings");
        check(MediaLibrary.isRecording(null, null, "录音机"), "bucket chinese");
        check(MediaLibrary.isRecording("Voice Recorder/", null, null), "voice recorder");
        // Music and ringtones must not be misfiled as recordings.
        check(!MediaLibrary.isRecording("Music/", "/storage/emulated/0/Music/song.mp3",
                "Music"), "music is not recording");
        check(!MediaLibrary.isRecording("Sounds/", null, "Sounds"),
                "bare sounds dir is not recording");
        check(!MediaLibrary.isRecording("Ringtones/", null, "Ringtones"),
                "ringtones not recording");
        check(!MediaLibrary.isRecording(null, null, null), "all null");
        check(!MediaLibrary.isRecording("Download/record-store-live.mp3", null, null),
                "record in file name only");

        // Duration formatting.
        eq("--:--", MediaLibrary.formatDuration(0), "duration unknown");
        eq("--:--", MediaLibrary.formatDuration(-5), "duration negative");
        eq("0:07", MediaLibrary.formatDuration(7000), "duration 7s");
        eq("0:07", MediaLibrary.formatDuration(6600), "duration rounds");
        eq("12:34", MediaLibrary.formatDuration(754000), "duration 12m34s");
        eq("1:02:03", MediaLibrary.formatDuration(3723000), "duration 1h2m3s");

        // Search matching.
        check(MediaLibrary.matches("IMG_0001.jpg", "Camera", ""), "empty filter");
        check(MediaLibrary.matches("IMG_0001.jpg", "Camera", null), "null filter");
        check(MediaLibrary.matches("IMG_0001.jpg", "Camera", "img"), "name match ci");
        check(MediaLibrary.matches("IMG_0001.jpg", "Camera", "camera"), "bucket match");
        check(!MediaLibrary.matches("IMG_0001.jpg", "Camera", "video"), "no match");

        // Category traits.
        check(Category.RECORDINGS.hasDuration() && !Category.RECORDINGS.hasThumbnail(),
                "recordings traits");
        check(!Category.PHOTOS.hasDuration() && Category.PHOTOS.hasThumbnail(),
                "photos traits");
        check(Category.VIDEOS.hasDuration() && Category.VIDEOS.hasThumbnail(),
                "videos traits");

        System.out.println("MediaLibraryTest: " + checks + " checks, "
                + failures + " failures");
        if (failures > 0) System.exit(1);
    }
}
