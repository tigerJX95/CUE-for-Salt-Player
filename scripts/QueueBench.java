import java.net.*;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import java.lang.management.ManagementFactory;

/** Opt-in benchmark with real Track and media conversion. The player is replaced by a recording sink. */
public class QueueBench extends HostRegressionGate {
    public static final class Sink {
        public static final Sink INSTANCE = new Sink();
        int index, count;
        Object selected;
        public void setPlaybackQueue(List<?> items,int at) {
            count = items.size();
            index = at;
            selected = items.get(at);
        }
        public void single(Object media) { throw new AssertionError("Unexpected queue collapse"); }
        public void noop() {}
        public void seek(long ms) {}
    }
    static final com.sun.management.ThreadMXBean bean =
        (com.sun.management.ThreadMXBean)ManagementFactory.getThreadMXBean();
    static long allocated() { return bean.getCurrentThreadAllocatedBytes(); }
    static long heap() {
        System.gc();
        Runtime rt = Runtime.getRuntime();
        return rt.totalMemory()-rt.freeMemory();
    }
    static volatile Object keep;
    static Object wrap(List<Object> tracks) throws Exception {
        try { return type("spw.cue.SongPlaybackList").getConstructor(List.class).newInstance(tracks); }
        catch (ClassNotFoundException oldVersion) { return tracks; }
    }
    static void run(int n) throws Exception {
        Class<?> source = type("spw.cue.AlbumHookTarget$Track"), segment = type("spw.cue.CueTrack");
        Constructor<?> makeSource = source.getConstructor(String.class,Object.class);
        var makeTrack = Arrays.stream(segment.getConstructors()).filter(c -> c.getParameterCount()==11).findFirst().orElseThrow();
        Class<?> rowType = type("spw.cue.OrderedSong");
        Constructor<?> row;
        try {
            row = rowType.getConstructor(source,segment,String.class,String.class,type("spw.cue.CueRemovalSource"));
        } catch (ClassNotFoundException | NoSuchMethodException legacy) {
            row = rowType.getConstructor(source,segment,String.class,String.class);
        }
        var entry = type("spw.cue.CueShuffleEntry").getConstructor(int.class,Path.class,String.class,segment,long.class);
        var songs = type("spw.cue.CueSongOrder$Songs").getConstructor(List.class,Set.class);
        var queue = type("spw.cue.CueShuffleCandidates").getConstructor(List.class);
        List<Object> tracks = new ArrayList<>(), rows = new ArrayList<>(), entries = new ArrayList<>();
        List<Path> paths = new ArrayList<>();
        Set<String> split = new HashSet<>();
        for(int i=0;i<n;i++) {
            int pos=i%20;
            if(pos<=10) {
                String id="audio-"+i;
                Path path=Path.of("fixture",id+(pos==10?".wav":".flac")).toAbsolutePath();
                tracks.add(makeSource.newInstance(id,track(path,id)));
                paths.add(path);
                if(pos==10) split.add(id);
            }
            int last=tracks.size()-1;
            String id="audio-"+(i-Math.max(0,pos-10));
            Object cue=pos<10?null:makeTrack.newInstance(pos-9,id,null,paths.get(last),(pos-10)*750L,null,null,null,(pos-10)*10000L,null,null);
            Object e=entry.newInstance(last,paths.get(last),id,cue,100000L);
            entries.add(e);
            Object key=cue==null?null:field(e,"key");
            rows.add(row.getParameterCount()==5 ? row.newInstance(tracks.get(last),cue,null,key,null)
                : row.newInstance(tracks.get(last),cue,null,key));
        }
        Object real=resolve("spw.cue.NativeAlbumPlayback");
        var factory=Arrays.stream(real.getClass().getDeclaredConstructors()).filter(c->c.getParameterCount()==6).findFirst().orElseThrow();
        factory.setAccessible(true);
        Object player=factory.newInstance(field(real,"converter"),Sink.class.getField("INSTANCE"),Sink.class.getMethod("single",Object.class),
            Sink.class.getMethod("noop"),Sink.class.getMethod("seek",long.class),Sink.class.getMethod("noop"));
        var play=player.getClass().getMethod("playAt",source,long.class,boolean.class,List.class,boolean.class,boolean.class);
        Object catalog=singleton("spw.cue.HostCatalog");
        Method location=(Method)catalog.getClass().getMethod("getMediaLocation").invoke(catalog);
        for(int j=0;j<3;j++) {
            keep=List.of(songs.newInstance(rows,split),queue.newInstance(entries));
            Object view=wrap(tracks);
            play.invoke(player,tracks.get(0),0L,true,view,true,true);
        }
        // Retain several independent projections over the same input objects to reduce GC noise.
        keep=null;
        Object[] held=new Object[10];
        keep=held;
        for(int j=0;j<2;j++) held[j]=List.of(songs.newInstance(rows,split),queue.newInstance(entries));
        long start=heap();
        long initialAllocation=allocated();
        for(int j=2;j<held.length;j++) held[j]=List.of(songs.newInstance(rows,split),queue.newInstance(entries));
        long indexAllocated=(allocated()-initialAllocation)/(held.length-2);
        long bytes=(heap()-start)/(held.length-2);
        java.lang.ref.Reference.reachabilityFence(entries);
        java.lang.ref.Reference.reachabilityFence(rows);
        if(n>=10000) {
            System.out.println("QUEUE "+n+",indexBytes,"+bytes);
            System.out.println("QUEUE "+n+",indexAllocated,"+indexAllocated);
        }
        keep=null;
        held=null;
        // Measure prepared media separately. Input tracks stay live in both revisions.
        Object[] views=new Object[5];
        keep=views;
        views[0]=wrap(tracks);
        play.invoke(player,tracks.get(0),0L,true,views[0],true,true);
        long base=heap();
        for(int k=1;k<views.length;k++) {
            views[k]=wrap(tracks);
            play.invoke(player,tracks.get(0),0L,true,views[k],true,true);
        }
        long viewCost=(heap()-base)/(views.length-1);
        if(n>=10000) System.out.println("QUEUE "+n+",viewBytes,"+viewCost);
        keep=null;
        views=null;
        heap();
        for(int turn=0;turn<5;turn++){
            var view=wrap(tracks);
            long checksum=0;
            for(int j=0;j<=16;j++) {
                int slot = j==0?tracks.size()-1:(j*7919)%tracks.size();
                long before=allocated(),t=System.nanoTime();
                play.invoke(player,tracks.get(slot),0L,true,view,true,true);
                long ns=System.nanoTime()-t, allocatedBytes=allocated()-before;
                Sink result=Sink.INSTANCE;
                require(result.index==slot && result.count==tracks.size() &&
                    paths.get(slot).toString().equals(location.invoke(result.selected)),"Wrong source or order");
                checksum=31*checksum+slot;
                if(n>=10000) System.out.println("QUEUE "+n+","+(j==0?"cold":"repeat")+","+turn+","+j+","+ns+","+allocatedBytes+","+checksum);
            }
        }
    }
    public static void main(String[] args) throws Exception {
        try(var isolated=new URLClassLoader(new URL[]{Path.of(args[0]).toUri().toURL(),Path.of(args[1]).toUri().toURL()},ClassLoader.getPlatformClassLoader())) {
            loader=isolated;
            Object catalog=singleton("spw.cue.HostCatalog");
            catalog.getClass().getMethod("prepare").invoke(catalog);
            for(int size:new int[]{2000,10000,50000,100000}) run(size);
        }
    }
}
