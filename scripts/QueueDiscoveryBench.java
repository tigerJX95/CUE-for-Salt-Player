import kotlin.jvm.functions.Function0;
import spw.cue.CueDiscovery;

import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** JDK 25. Put one unpacked plugin's classes/ and the host archive on the classpath.
 * Exercises metadata discovery only. No actual playback or user library is required. */
public class QueueDiscoveryBench {
    static final com.sun.management.ThreadMXBean allocations =
        (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();

    static byte[] metadata(String tag) {
        byte[] data = tag.getBytes(StandardCharsets.UTF_8);
        return ByteBuffer.allocate(58 + data.length)
            .putInt(0x664c6143).putInt(34).put(new byte[10])
            .putLong((48_000L << 44) | 144_000L).put(new byte[16])
            .putInt(0x84000000 | (12 + data.length)).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0).putInt(1).putInt(data.length).put(data).array();
    }

    static void run(int count, int cueCount, int plainCount, String... pair) throws Exception {
        runFixture(count, cueCount, plainCount, 10, "pair", pair);
    }

    static void runFixture(int count, int cueCount, int plainCount, int perFolder,
                           String mode, String[] pair) throws Exception {
        Path root = Files.createTempDirectory("cue-discovery-");
        try {
            List<Path> sources = new ArrayList<>();
            Set<Path> expected = new HashSet<>();
            byte[] plain = metadata("ARTIST=Example");
            for (int i = 0; i < count; i++) {
                Path dir = Files.createDirectories(root.resolve("folder" + i / perFolder));
                if (i < cueCount) {
                    String name = "album" + i;
                    String cue = "FILE \"" + name + ".flac\" WAVE\n" +
                        "TRACK 01 AUDIO\nINDEX 01 00:00:00\nTRACK 02 AUDIO\nINDEX 01 00:01:00\n";
                    boolean external = i % 2 == 0;
                    Path path = Files.write(dir.resolve(name + ".flac"), external ? plain : metadata("CUESHEET=" + cue));
                    if (external) Files.writeString(dir.resolve(name + ".cue"), cue);
                    sources.add(path);
                    expected.add(path);
                } else if (i < cueCount + plainCount) {
                    sources.add(Files.write(dir.resolve(i + ".flac"), plain));
                } else sources.add(Files.createFile(dir.resolve(i + ".wav")));
            }
            if (pair.length == 2) {
                compare(pair, sources, expected, plainCount, mode);
                return;
            }
            // Run the same fixture against the v1.5.0 release as well as the current preview.
            var type = CueDiscovery.ParsedCueCache.class;
            CueDiscovery.ParsedCueCache cache;
            var hits = Arrays.stream(type.getMethods()).filter(m -> m.getName().equals("getPlainFlacHits")).findFirst();
            if (hits.isPresent()) {
                cache = type.getConstructor(boolean.class, Function0.class)
                    .newInstance(true, (Function0<Long>) System::nanoTime);
            } else cache = new CueDiscovery.ParsedCueCache();
            // Batch very short scans to reduce timer and class warm-up noise.
            int batch = count <= 3 ? 100 : 1;
            long[] times = new long[21];
            long[] allocated = new long[times.length];
            int reused = 0;
            for (int i = -6; i < times.length; i++) {
                Collections.reverse(sources);
                long initial = allocations.getCurrentThreadAllocatedBytes();
                long start = System.nanoTime();
                var found = CueDiscovery.INSTANCE.findAll(sources, cache, null, null, () -> true);
                for (int j = 1; j < batch; j++) {
                    found = CueDiscovery.INSTANCE.findAll(sources, cache, null, null, () -> true);
                }
                long elapsed = (System.nanoTime() - start) / batch;
                long bytes = (allocations.getCurrentThreadAllocatedBytes() - initial) / batch;
                if (!found.keySet().equals(expected) ||
                    found.values().stream().anyMatch(v -> v.getSheet().getTracks().size() != 2))
                    throw new AssertionError("CUE projection changed");
                if (hits.isPresent()) reused = (int) hits.get().invoke(cache);
                if (i >= 0) {
                    times[i] = elapsed;
                    allocated[i] = bytes;
                }
            }
            Arrays.sort(times);
            Arrays.sort(allocated);
            System.out.printf(Locale.ROOT, "sources=%d cue=%d plainFLAC=%d reusedLast=%d medianMs=%.3f p95Ms=%.3f medianBytes=%d%n",
                count, cueCount, plainCount, reused, times[10] / 1e6, times[19] / 1e6, allocated[10]);
        } finally {
            try (var paths = Files.walk(root)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    // Use one process, the same files and separate class loaders. Only the host
    // and compiled benchmark belong on the parent classpath in paired mode.
    static final class Reader {
        final Object discovery;
        final java.lang.reflect.Constructor<?> cacheConstructor;
        Object cache;
        final Method find, hits, sheet, tracks;
        final Optional<Method> overflow;
        final Function0<Boolean> active = () -> true;
        long clockOffset;

        Reader(ClassLoader loader) throws Exception {
            var d = loader.loadClass("spw.cue.CueDiscovery");
            if (d.getClassLoader() != loader) throw new IllegalArgumentException("Remove plugin classes from parent classpath");
            var c = loader.loadClass("spw.cue.CueDiscovery$ParsedCueCache");
            discovery = d.getField("INSTANCE").get(null);
            cacheConstructor = c.getConstructor(boolean.class, Function0.class);
            reset();
            find = d.getMethod("findAll", Collection.class, c, Map.class, Function0.class, Function0.class);
            hits = c.getMethod("getPlainFlacHits");
            overflow = Arrays.stream(c.getMethods()).filter(m -> m.getName().equals("getPlainFlacOverflow")).findFirst();
            sheet = loader.loadClass("spw.cue.LocatedCue").getMethod("getSheet");
            tracks = sheet.getReturnType().getMethod("getTracks");
        }

        void reset() throws Exception {
            cache = cacheConstructor.newInstance(true, (Function0<Long>) () -> System.nanoTime() + clockOffset);
        }

        Map<?, ?> scan(List<Path> paths) throws Exception {
            return (Map<?, ?>) find.invoke(discovery, paths, cache, null, null, active);
        }

        void verify(Map<?, ?> found, Set<Path> expected, int plain) throws Exception {
            if (!expected.equals(found.keySet())) throw new AssertionError("CUE paths changed");
            for (Object value : found.values()) {
                if (((List<?>) tracks.invoke(sheet.invoke(value))).size() != 2)
                    throw new AssertionError("CUE track count changed");
            }
            if (overflow.isPresent() && (int) overflow.get().invoke(cache) != Math.max(0, plain - 8192))
                throw new AssertionError("Unexpected ordinary FLAC overflow count");
        }
    }

    static void compare(String[] pair, List<Path> paths, Set<Path> expected, int plain, String mode) throws Exception {
        try (var a = new URLClassLoader(new URL[]{Path.of(pair[0]).toUri().toURL()});
             var b = new URLClassLoader(new URL[]{Path.of(pair[1]).toUri().toURL()})) {
            var readers = List.of(new Reader(a), new Reader(b));
            int samples = switch (mode) {
                case "mixed" -> 400;
                case "large" -> 160;
                case "cold", "switchLarge" -> 40;
                default -> 80;
            };
            List<Path> replacement = null;
            if (mode.equals("switchLarge")) {
                replacement = new ArrayList<>(paths);
                byte[] data = metadata("ARTIST=Other");
                Path other = paths.getFirst().getParent().getParent().resolve("replacement");
                for (int j = expected.size(); j < paths.size(); j++) {
                    Path folder = Files.createDirectories(other.resolve("batch" + j / 10));
                    replacement.set(j, Files.write(folder.resolve(j + ".flac"), data));
                }
            }
            boolean alternate = mode.equals("pair") || mode.equals("mixed") || mode.equals("large");
            for (int i = samples == 400 ? -40 : samples == 160 ? -24 : -12; i < samples; i++) {
                var current = replacement != null && (i & 1) == 1 ? replacement : paths;
                if (mode.equals("reorder") || (alternate && i % 2 == 0))
                    Collections.reverse(paths);
                // Recreate equivalent Path objects outside the timed region.
                if (mode.equals("fresh")) paths.replaceAll(p -> Path.of(p.toString()));
                for (int turn = 0; turn < 2; turn++) {
                    // Balance which reader goes first for both unchanged and reversed lists.
                    int slot = (i + (i >> 1) + (i >> 2) + turn) & 1;
                    var reader = readers.get(slot);
                    if (mode.equals("cold")) reader.reset();
                    if (mode.equals("expiry")) reader.clockOffset += 30_000_000_000L;
                    long before = allocations.getCurrentThreadAllocatedBytes();
                    long start = System.nanoTime();
                    var found = reader.scan(current);
                    long ns = System.nanoTime() - start;
                    long bytes = allocations.getCurrentThreadAllocatedBytes() - before;
                    reader.verify(found, expected, plain);
                    int reused = (int) reader.hits.invoke(reader.cache);
                    if (i >= 0 && (mode.equals("expiry") || mode.equals("cold") || replacement != null)
                        && reused != 0) throw new AssertionError("Stale hint");
                    if (i >= 0) System.out.printf("%d %d %d %d %d %d %s%n", paths.size(), plain, i, slot,
                        ns, bytes, reused);
                }
            }
        }
    }

    // The second scan of the replacement queue should already reuse all its plain files.
    static void changeQueue(int capacity) throws Exception {
        Path root = Files.createTempDirectory("cue-switch-");
        try {
            List<Path> all = new ArrayList<>();
            byte[] data = metadata("ARTIST=Example");
            for (int i = 0; i < capacity + 256; i++) {
                Path dir = Files.createDirectories(root.resolve("batch" + i / 64));
                all.add(Files.write(dir.resolve(i + ".flac"), data));
            }
            var full = all.subList(0, capacity);
            var next = all.subList(capacity, all.size());
            // The optional switch case needs the queue-only cache introduced in pre1.
            var type = CueDiscovery.ParsedCueCache.class;
            var cache = type.getConstructor(boolean.class, Function0.class)
                .newInstance(true, (Function0<Long>) () -> 0L);
            var hits = type.getMethod("getPlainFlacHits");
            for (var paths : List.of(full, full, next, next, next)) {
                var result = CueDiscovery.INSTANCE.findAll(paths, cache, null, null, () -> true);
                if (!result.isEmpty()) throw new AssertionError("Unexpected CUE");
                System.out.printf("plain=%d reused=%d%n", paths.size(), hits.invoke(cache));
            }
        } finally {
            try (var paths = Files.walk(root)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 3 && (args[0].equals("cold") || args[0].equals("switchLarge"))) {
            runFixture(8500, 5, 8495, 10, args[0], new String[]{args[1], args[2]});
            return;
        }
        if (args.length == 3 && args[0].equals("large")) {
            for (int size : new int[]{4500, 8500})
                runFixture(size, 5, size - 5, 10, "large", new String[]{args[1], args[2]});
            return;
        }
        if (args.length == 5 && args[0].equals("layout")) {
            int perFolder = Integer.parseInt(args[4]);
            if (!Set.of("mixed", "stable", "fresh", "reorder", "expiry").contains(args[3])
                || perFolder < 1 || perFolder > 1670) throw new IllegalArgumentException("Invalid layout");
            runFixture(1670, 5, 830, perFolder, args[3], new String[]{args[1], args[2]});
            return;
        }
        if (args.length == 3 && args[0].equals("pair")) {
            run(1670, 5, 830, args[1], args[2]);
            run(1670, 5, 1665, args[1], args[2]);
            run(1670, 5, 0, args[1], args[2]);
            run(4500, 5, 4495, args[1], args[2]);
            run(8500, 5, 8495, args[1], args[2]);
            return;
        }
        if (args.length == 1 && (args[0].equals("switch") || args[0].equals("switch8192"))) {
            changeQueue(args[0].equals("switch") ? 4096 : 8192);
            return;
        }
        run(3, 0, 0);
        run(3, 0, 3);
        if (args.length == 1 && args[0].equals("short")) return;
        run(1670, 5, 0);
        run(1670, 5, 830);
        run(1670, 5, 1665);
        run(4500, 5, 4495);
        run(8500, 5, 8495);
    }
}
