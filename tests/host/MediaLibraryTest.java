import com.sharebridge.app.MediaLibrary;
import com.sharebridge.app.MediaLibrary.Category;
import com.sharebridge.app.MediaLibrary.Filter;
import com.sharebridge.app.MediaLibrary.Kind;
import com.sharebridge.app.MediaLibrary.VisualAccess;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.function.Function;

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
        eq(0, MediaLibrary.permissionsFor(Category.PHOTOS_VIDEOS, 21).length,
                "api21 no runtime perm");
        eq(0, MediaLibrary.permissionsFor(Category.RECORDINGS, 22).length,
                "api22 no runtime perm");
        eq("[android.permission.READ_EXTERNAL_STORAGE]",
                Arrays.toString(MediaLibrary.permissionsFor(Category.RECORDINGS, 23)),
                "api23 storage");
        eq("[android.permission.READ_EXTERNAL_STORAGE]",
                Arrays.toString(MediaLibrary.permissionsFor(Category.PHOTOS_VIDEOS, 32)),
                "api32 storage");
        eq("[android.permission.READ_MEDIA_AUDIO]",
                Arrays.toString(MediaLibrary.permissionsFor(Category.RECORDINGS, 33)),
                "api33 audio");
        eq("[android.permission.READ_MEDIA_IMAGES, android.permission.READ_MEDIA_VIDEO]",
                Arrays.toString(MediaLibrary.permissionsFor(Category.PHOTOS_VIDEOS, 33)),
                "api33 images+video together");
        eq(null, MediaLibrary.partialPermissionFor(Category.PHOTOS_VIDEOS, 33),
                "api33 no partial");
        eq("android.permission.READ_MEDIA_VISUAL_USER_SELECTED",
                MediaLibrary.partialPermissionFor(Category.PHOTOS_VIDEOS, 34),
                "api34 partial visual");
        eq(null, MediaLibrary.partialPermissionFor(Category.RECORDINGS, 34),
                "recordings never partial");

        // Visual permission combinations: full / one kind / partial / none.
        VisualAccess full = MediaLibrary.visualAccess(35, true, true, false, false);
        check(full.isFull() && full.degradedNotice() == null, "both granted is full");
        VisualAccess imagesOnly = MediaLibrary.visualAccess(35, true, false, false, false);
        check(imagesOnly.canImages && !imagesOnly.canVideos && !imagesOnly.isNone(),
                "images only degrades");
        eq("视频", imagesOnly.missingLabel(), "images only missing video");
        check(imagesOnly.degradedNotice() != null
                && imagesOnly.degradedNotice().contains("只显示照片"),
                "images only notice says so");
        VisualAccess videosOnly = MediaLibrary.visualAccess(33, false, true, false, false);
        check(!videosOnly.canImages && videosOnly.canVideos, "videos only degrades");
        eq("照片", videosOnly.missingLabel(), "videos only missing photos");
        check(MediaLibrary.visualAccess(35, false, false, false, false).isNone(),
                "both denied is none");
        VisualAccess partial = MediaLibrary.visualAccess(34, false, false, true, false);
        check(partial.canImages && partial.canVideos && partial.partialOnly
                && !partial.isFull(), "api34 partial shows selected of both");
        check(partial.degradedNotice() != null
                && partial.degradedNotice().contains("部分授权"), "partial notice");
        check(MediaLibrary.visualAccess(33, false, false, true, false).isNone(),
                "partial flag ignored before api34");
        check(MediaLibrary.visualAccess(34, true, false, true, false).canVideos
                && !MediaLibrary.visualAccess(34, true, false, true, false).partialOnly,
                "one full + partial reads both, not partial-only");
        check(MediaLibrary.visualAccess(32, false, false, false, true).isFull(),
                "legacy storage grants both");
        check(MediaLibrary.visualAccess(32, true, true, false, false).isNone(),
                "legacy denied is none despite media flags");
        check(MediaLibrary.visualAccess(21, false, false, false, false).isFull(),
                "pre-runtime-permission grants both");

        // Kind filter.
        check(Filter.ALL.matches(Kind.PHOTO) && Filter.ALL.matches(Kind.VIDEO),
                "filter all");
        check(Filter.PHOTOS.matches(Kind.PHOTO) && !Filter.PHOTOS.matches(Kind.VIDEO),
                "filter photos");
        check(Filter.VIDEOS.matches(Kind.VIDEO) && !Filter.VIDEOS.matches(Kind.PHOTO),
                "filter videos");
        check(!Filter.PHOTOS.matches(null) && Filter.ALL.matches(null),
                "filter null kind");

        // Merge ordering: interleaved photo/video rows, newest first,
        // deterministic ties, duplicate keys dropped.
        // Row encoding: "date:id:key".
        Comparator<String> newest = new Comparator<String>() {
            @Override public int compare(String a, String b) {
                String[] x = a.split(":");
                String[] y = b.split(":");
                return MediaLibrary.compareNewestFirst(
                        Long.parseLong(x[0]), Long.parseLong(x[1]), x[2],
                        Long.parseLong(y[0]), Long.parseLong(y[1]), y[2]);
            }
        };
        Function<String, String> key = new Function<String, String>() {
            @Override public String apply(String row) { return row.split(":")[2]; }
        };
        List<String> photos = Arrays.asList("100:5:p5", "90:4:p4", "70:3:p3");
        List<String> videos = Arrays.asList("95:9:v9", "90:8:v8", "60:2:v2");
        eq("[100:5:p5, 95:9:v9, 90:8:v8, 90:4:p4, 70:3:p3, 60:2:v2]",
                MediaLibrary.mergeSorted(photos, videos, newest, key).toString(),
                "merged newest first, id breaks date tie");
        eq("[100:5:p5, 90:4:p4]",
                MediaLibrary.mergeSorted(photos.subList(0, 2),
                        Arrays.asList("100:5:p5", "90:4:p4"), newest, key).toString(),
                "merge dedupes by key");
        eq("[]", MediaLibrary.mergeSorted(new ArrayList<String>(),
                new ArrayList<String>(), newest, key).toString(), "merge empty");
        eq(3, MediaLibrary.mergeSorted(photos, null, newest, key).size(),
                "merge null side");
        check(MediaLibrary.compareNewestFirst(10, 1, "a", 10, 1, "b") < 0,
                "key breaks full tie");

        // Preview navigation: clamped, no wrap; swipe rules.
        eq(-1, MediaLibrary.clampPreviewIndex(0, 0), "preview empty");
        eq(0, MediaLibrary.clampPreviewIndex(-3, 5), "preview clamp low");
        eq(4, MediaLibrary.clampPreviewIndex(99, 5), "preview clamp high");
        eq(1, MediaLibrary.previewNext(0, 5), "preview next");
        eq(4, MediaLibrary.previewNext(4, 5), "preview next at end stays");
        eq(0, MediaLibrary.previewPrev(0, 5), "preview prev at start stays");
        eq(2, MediaLibrary.previewIndexForSwipe(1, 5, -200f, 10f, 64f),
                "swipe left goes next");
        eq(0, MediaLibrary.previewIndexForSwipe(1, 5, 200f, 10f, 64f),
                "swipe right goes prev");
        eq(1, MediaLibrary.previewIndexForSwipe(1, 5, -30f, 0f, 64f),
                "short swipe stays");
        eq(1, MediaLibrary.previewIndexForSwipe(1, 5, -200f, 190f, 64f),
                "vertical swipe stays");
        eq(4, MediaLibrary.previewIndexForSwipe(4, 5, -200f, 0f, 64f),
                "swipe past end stays");

        // Decode sampling + zoom scale logic.
        eq(1, MediaLibrary.sampleSizeFor(1000, 800, 1080, 1080), "sample small photo");
        eq(4, MediaLibrary.sampleSizeFor(8000, 6000, 1080, 1080), "sample huge photo");
        eq(2, MediaLibrary.sampleSizeFor(4000, 3000, 1080, 1080), "sample 12mp photo");
        eq(1, MediaLibrary.sampleSizeFor(0, 0, 1080, 1080), "sample unknown size");
        check(MediaLibrary.clampScale(10f, 1f, 4f) == 4f, "clamp scale high");
        check(MediaLibrary.clampScale(0.2f, 1f, 4f) == 1f, "clamp scale low");
        check(MediaLibrary.doubleTapScale(1f, 2.5f, 4f) == 2.5f, "double tap zooms in");
        check(MediaLibrary.doubleTapScale(2.5f, 2.5f, 4f) == 1f, "double tap zooms out");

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

        // Category / kind traits.
        check(!Category.RECORDINGS.hasThumbnail() && !Category.RECORDINGS.isVisual(),
                "recordings traits");
        check(Category.PHOTOS_VIDEOS.hasThumbnail() && Category.PHOTOS_VIDEOS.isVisual(),
                "merged visual traits");
        eq("照片与视频", Category.PHOTOS_VIDEOS.label, "merged entry label");
        check(!Kind.PHOTO.hasDuration() && Kind.VIDEO.hasDuration(), "kind durations");

        System.out.println("MediaLibraryTest: " + checks + " checks, "
                + failures + " failures");
        if (failures > 0) System.exit(1);
    }
}
