import com.xuncorp.spw.workshop.api.hook.MethodHookParam;
import com.xuncorp.voxzen.image.RefCountedImageBitmap;
import com.xuncorp.voxzen.service.PlaybackMonitor;
import com.xuncorp.voxzen.service.PlaybackMonitorKt;
import com.xuncorp.voxzen.workshop.hooks.WorkshopMethodFrame;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;
import kotlin.Unit;
import org.jetbrains.skia.Bitmap;
import spw.cue.PlaybackCoverHandoff;

public class CoverHandoffProbe {
    static RefCountedImageBitmap fresh() {
        var bitmap = new Bitmap();
        bitmap.allocN32Pixels(8, 8, false);
        return new RefCountedImageBitmap(bitmap);
    }
    public static void main(String[] args) throws Exception {
        var folder = Files.createTempDirectory("cover-probe");
        var frame = WorkshopMethodFrame.class.getConstructors()[0];
        var registrar = frame.getParameterTypes()[0].getConstructors()[0];
        var manager = registrar.getParameterTypes()[0].getConstructor(Path[].class)
            .newInstance((Object) new Path[]{folder});
        var hooks = registrar.newInstance(manager);
        var monitor = PlaybackMonitor.INSTANCE;
        var method = PlaybackMonitorKt.class.getMethod("updateImageBitmap", PlaybackMonitor.class,
            RefCountedImageBitmap.class, String.class, boolean.class);
        var site = frame.getParameterTypes()[1].getConstructor(int.class, Method.class, MethodHandle.class)
            .newInstance(1, method, MethodHandles.lookup().unreflect(method));
        var flow = PlaybackMonitorKt.getCoverContent(monitor);
        var bridge = Class.forName("spw.cue.PlaybackCoverFallback$HostArtwork");
        var ctor = bridge.getDeclaredConstructor();
        ctor.setAccessible(true);
        var host = ctor.newInstance();
        var notify = bridge.getDeclaredMethod("notifyCover", AutoCloseable.class, String.class, Object.class);
        notify.setAccessible(true);
        var old = fresh();
        PlaybackMonitorKt.updateImageBitmap(monitor, old, "CD1", false);
        var original = flow.getReplayCache().getLast();
        // Old sequence: suppress a blank update, then let the decoder close its owner.
        var held = old.acquire();
        old.close();
        if (PlaybackMonitorKt.acquireCover(monitor, original.getArtworkKey()) != null)
            throw new AssertionError("Expected a close-requested owner to refuse new readers");
        held.close();
        System.out.println("Reproduced empty read with old sequence and existing reader");
        old = fresh();
        PlaybackMonitorKt.updateImageBitmap(monitor, old, "CD1", false);
        var initialKey = flow.getReplayCache().getLast().getArtworkKey();
        PlaybackMonitorKt.updateImageBitmap(monitor, old, "CD2", true);
        if (flow.getReplayCache().getLast().getArtworkKey() == initialKey)
            throw new AssertionError("Expected native resize to reset identity on a disc change");
        System.out.println("Reproduced native key change on identical bitmap with different source");
        var key = flow.getReplayCache().getLast().getArtworkKey();
        String live = "CD2";
        try {
            for (int i=0; i<100; i++) {
                String target = live.equals("CD1") ? "CD2" : "CD1";
                Object[] payload = {monitor, null, target, false};
                var call = (MethodHookParam)frame.newInstance(hooks, site, null, payload);
                var slot = new AtomicReference<AutoCloseable>();
                var previousReader = old.acquire();
                var next = PlaybackCoverHandoff.INSTANCE.replace(call, live, CoverHandoffProbe::fresh,
                    () -> slot.get() == null, installed -> { slot.set(installed); return Unit.INSTANCE; });
                call.setResult(null);
                old.close();
                if (next == null || next != slot.get() || next == old || !call.isOriginalSkipped())
                    throw new AssertionError("Invalid owner handoff");
                old = (RefCountedImageBitmap) next;
                var replay = flow.getReplayCache().getLast();
                if (replay.getBitmap() != old || replay.getArtworkKey() != key ||
                    !replay.getSourceId().equals(live) || payload[1]!=null ||
                    !payload[2].equals(target) || !Boolean.FALSE.equals(payload[3]))
                    throw new AssertionError("Cover or caller state changed unexpectedly");
                try (var reader = PlaybackMonitorKt.acquireCover(monitor, key)) {
                    if (reader == null || reader.getBitmap() == null) throw new AssertionError("Empty read at " + i);
                }
                // Run the plugin publisher against the actual monitor stream. No resize hook.
                notify.invoke(host, old, target, replay);
                var switched = flow.getReplayCache().getLast();
                if (switched == replay || switched.getArtworkKey() != key || switched.getBitmap() != old ||
                    !target.equals(switched.getSourceId())) throw new AssertionError("Wrong disc event at " + i);
                try (var reader = PlaybackMonitorKt.acquireCover(monitor, key)) {
                    if (reader == null || reader.getBitmap() == null) throw new AssertionError("Lost image at " + i);
                }
                live = target;
                previousReader.close();
            }
            System.out.println("PASS 100 handoffs and 100 alternating CD switches with immediate reads and stable key");
            var stale = flow.getReplayCache().getLast();
            notify.invoke(host, old, "different-album", null);
            var other = flow.getReplayCache().getLast();
            if (other.getArtworkKey() == key || !"different-album".equals(other.getSourceId()))
                throw new AssertionError("Album change retained old key");
            notify.invoke(host, old, "CD3", stale);
            var latest = flow.getReplayCache().getLast();
            if (latest.getArtworkKey() == key || latest.getArtworkKey() == other.getArtworkKey() ||
                !"CD3".equals(latest.getSourceId())) throw new AssertionError("Stale key reused");
            System.out.println("PASS different album and stale notification do not reuse old identity");
        } finally {
            PlaybackMonitorKt.updateImageBitmap(monitor, null, null, false);
            old.close();
            try (var paths = Files.walk(folder)) {
                for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }
}
