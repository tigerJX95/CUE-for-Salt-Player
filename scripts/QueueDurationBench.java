import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem;
import spw.cue.HostCueQueue.Source;
import spw.cue.QueueDurationsKt;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Optional benchmark. Run against a plugin jar and a local SPW archive on the classpath. */
public class QueueDurationBench {
    static final int warmup = Integer.getInteger("cue.warmup", 9);
    static final int samples = Integer.getInteger("cue.samples", 11);
    static final com.sun.management.ThreadMXBean memory =
        (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    static void run(List<MediaItem> library, int n, boolean fallback, String mode) {
        var queue = new ArrayList<Source>(n);
        for (int i = 0; i < n; ++i) {
            var item = library.get(index(i, n, library.size(), mode));
            var id = fallback && i == n - 1 ? "reimport" : item.getId();
            queue.add(new Source(i, item, id, Path.of(item.getPath())));
        }
        for (int turn = 0; turn < warmup + samples; turn++) {
            long allocated = memory.getCurrentThreadAllocatedBytes();
            long start = System.nanoTime();
            long[] durations = QueueDurationsKt.queueDurations(queue, library, () -> true);
            long nanos = System.nanoTime() - start;
            long bytes = memory.getCurrentThreadAllocatedBytes() - allocated;
            if (durations.length != n) throw new AssertionError("Lost queue entries");
            for (int i = 0; i < n; ++i) {
                if (durations[i] != 100000L + index(i, n, library.size(), mode)) throw new AssertionError("Wrong duration at " + i);
            }
            if (turn >= warmup) System.out.println("DURATION " + n + "," + fallback + "," + nanos + "," + bytes);
        }
    }
    static int index(int i, int n, int size, String mode) {
        return switch (mode) {
            case "tail" -> size - n + i;
            case "middle" -> (size - n) / 2 + i;
            case "reverse" -> size - 1 - i;
            default -> i;
        };
    }

    public static void main(String[] args) {
        var library = new ArrayList<MediaItem>(100000);
        var dir = Path.of("fixture").toAbsolutePath();
        for (int i = 0; i < 100000; i++) {
            String path = dir.resolve("disc-" + i + ".flac").toString();
            library.add(new MediaItem("song", "", "", "", path, "id-" + i, 0, "", 0, 100000L + i, false, false));
        }
        String mode = args.length == 0 ? "mixed" : args[0];
        int[] counts = switch (mode) {
            case "mixed" -> new int[] {12, 1000, 100000};
            case "direct", "reverse" -> new int[] {100000};
            case "head", "middle", "tail" -> new int[] {12, 1000};
            default -> throw new IllegalArgumentException("Expected mixed, direct, reverse, head, middle or tail");
        };
        for (int count : counts) {
            run(library, count, false, mode);
            if (mode.equals("mixed")) run(library, count, true, mode);
        }
    }
}
