// Optional offline development check. Run one JVM per host archive.
// Neither this file nor the separately supplied Helper is part of the plugin.
import io.github.gaboron.spwhooks.SpwHooks;
import io.github.gaboron.spwhooks.playback.MediaSession;
import java.util.List;
import java.util.Objects;

public final class CompareHookTargets {
    private static Object field(Object instance, String name) throws ReflectiveOperationException {
        var field = instance.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(instance);
    }

    private static void check(String name, Object cue, Object helper) {
        if (!Objects.equals(cue, helper) || cue == null) {
            throw new AssertionError(name + " CUE=" + cue + ", Helper=" + helper);
        }
    }

    public static void main(String[] args) throws Exception {
        var loader = CompareHookTargets.class.getClassLoader();
        var hooks = new SpwHooks(loader);
        var queue = Class.forName("spw.cue.HostCueQueue").getConstructor().newInstance();
        var layout = hooks.resolve(SpwHooks.QUEUE);
        check("queue state", field(queue, "stateType"), layout.state());
        check("queue entry", field(queue, "entryType"), layout.entry());
        check("queue fields in order", field(queue, "fields"), List.of(layout.mode(), layout.original(),
            layout.index(), layout.shuffled(), layout.shuffledIndex(), layout.ready()));
        check("media", field(queue, "entry"), layout.media());
        check("flow", field(queue, "queueGetter"), hooks.resolve(SpwHooks.QUEUE_FLOW));
        check("speed", field(queue, "speed"), hooks.resolve(SpwHooks.SPEED));
        var media = (List<?>) field(queue, "mediaFields");
        check("media ID", media.getFirst(), hooks.resolve(SpwHooks.MEDIA_ID));
        check("path", media.getLast(), hooks.resolve(SpwHooks.MEDIA_PATH));
        check("title", media.get(1), hooks.resolve(SpwHooks.TITLE));
        check("artist", media.get(2), hooks.resolve(SpwHooks.ARTIST));
        var windows = Class.forName("spw.cue.WindowsCueMedia").getConstructor().newInstance();
        var session = MediaSession.INSTANCE;
        check("JMTC metadata", field(windows, "publish"), session.metadata(session.manager(loader)));
        System.out.println("PASS CUE and Helper agree on 16 queue, playback, media and JMTC targets");
    }
}
