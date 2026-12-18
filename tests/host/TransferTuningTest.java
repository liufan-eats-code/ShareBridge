import com.sharebridge.app.TransferEngine;

import java.io.File;
import java.io.FileOutputStream;

/** Host checks for receive/write tuning (preallocation, buffers, chunks). */
public final class TransferTuningTest {
    private static int checks;

    private static void eq(long want, long got, String what) {
        checks++;
        if (want != got) throw new AssertionError(what + ": want " + want + " got " + got);
    }

    private static void ok(boolean cond, String what) {
        checks++;
        if (!cond) throw new AssertionError(what);
    }

    public static void main(String[] args) throws Exception {
        eq(2L << 20, TransferEngine.ioBufferBytes(), "io buffer 2MB");

        eq(4L << 20, TransferEngine.chunkBytes(0, 6), "chunk empty");
        eq(4L << 20, TransferEngine.chunkBytes(8L << 20, 6), "chunk small floor");
        eq(32L << 20, TransferEngine.chunkBytes(8L << 30, 6), "chunk huge cap");
        long mid = TransferEngine.chunkBytes(512L << 20, 6);
        ok(mid >= (4L << 20) && mid <= (32L << 20), "chunk mid in range");
        // Chunks must cover the file with several rounds per worker so a
        // slow worker cannot strand one giant static range.
        ok(TransferEngine.chunkBytes(1L << 30, 6) * 6 * 4 <= (1L << 30),
                "chunk gives multiple rounds");

        ok(!TransferEngine.shouldPreallocate(1024), "no prealloc tiny");
        ok(TransferEngine.shouldPreallocate(4L << 20), "prealloc at 4MB");
        ok(TransferEngine.shouldPreallocate(1L << 30), "prealloc large");

        File tmp = File.createTempFile("sb-prealloc", ".part");
        try {
            new FileOutputStream(tmp).close();
            TransferEngine.preallocate(tmp, 8L << 20);
            eq(8L << 20, tmp.length(), "preallocated length");
            // Idempotent / never shrinks an already larger file.
            TransferEngine.preallocate(tmp, 1L << 20);
            eq(8L << 20, tmp.length(), "preallocate never shrinks");
        } finally {
            tmp.delete();
        }
        ok(!TransferEngine.preallocate(new File("/nonexistent-dir-xyz/f"), 1 << 20),
                "preallocate failure is soft");

        // The size on the wire is peer-supplied. A 1 PB request must be
        // refused outright instead of reserving the whole filesystem.
        File huge = new File(tmp.getParentFile(), "sb-huge.part");
        try {
            ok(!TransferEngine.preallocate(huge, 1L << 50), "prealloc refuses absurd size");
            ok(!huge.exists() || huge.length() == 0, "prealloc left nothing behind");
        } finally {
            huge.delete();
        }

        System.out.println("TransferTuningTest OK (" + checks + " checks)");
    }
}
