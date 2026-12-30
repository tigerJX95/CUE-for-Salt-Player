import java.lang.management.ManagementFactory;
import java.lang.reflect.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;

/** JDK 25, local host types only. Time just the snapshot callback, not file scanning or playback. */
public class QueueRefreshBench extends HostRegressionGate {
    static final com.sun.management.ThreadMXBean memory =
        (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    static volatile Object keep;
    static void measure(Object queue, Method read, String kind, int size, Object next, Object old) throws Exception {
        Object expected = read.invoke(queue, next, null);
        for (int i=0; i<13; i++) {
            long before = memory.getCurrentThreadAllocatedBytes();
            long start = System.nanoTime();
            Object updated = read.invoke(queue, next, old);
            long nanos = System.nanoTime() - start;
            long bytes = memory.getCurrentThreadAllocatedBytes() - before;
            require(expected.equals(updated), "Snapshot differs from a fresh decode");
            keep = updated;
            if (i>=4) System.out.println("REFRESH " + size + "," + kind + "," + nanos + "," + bytes);
        }
    }
    static void run(int size) throws Exception {
        Object queue=type("spw.cue.HostCueQueue").getConstructor().newInstance();
        Class<?> state=(Class<?>)field(queue,"stateType");
        Constructor<?> make=Arrays.stream(state.getConstructors()).filter(c->c.getParameterCount()==6).findFirst().orElseThrow();
        Object mode=make.getParameterTypes()[0].getEnumConstants()[0];
        Constructor<?> wrap=((Class<?>)field(queue,"entryType")).getConstructor(int.class,Object.class);
        Constructor<?> media=((Class<?>)field(queue,"media")).getConstructor(
            String.class,String.class,String.class,String.class,String.class,String.class);
        List<Object> rows=new ArrayList<>(size);
        for(int i=0;i<size;i++) {
            Object item=media.newInstance("id"+i,"song","artist","album","artist",
                Path.of("fixture","disc"+i+".wav").toAbsolutePath().toString());
            rows.add(wrap.newInstance(i,item));
        }
        Object original=make.newInstance(mode,rows,0,List.of(),0,false);
        Object old=queue.getClass().getMethod("snapshot",Object.class).invoke(queue,original);
        Method read=queue.getClass().getMethod("snapshot",Object.class,old.getClass());
        int at=size/2;
        Object replacement=media.newInstance("id"+at,"song","artist","album","artist",
            Path.of("fixture","new.wav").toAbsolutePath().toString());
        var replaced=new ArrayList<>(rows);
        replaced.set(at,wrap.newInstance(at,replacement));
        var removed=new ArrayList<>(rows);
        removed.remove(at);
        measure(queue,read,"cursor",size,make.newInstance(mode,rows,at,List.of(),0,false),old);
        measure(queue,read,"replace",size,make.newInstance(mode,replaced,0,List.of(),0,false),old);
        measure(queue,read,"remove",size,make.newInstance(mode,removed,0,List.of(),0,false),old);
        measure(queue,read,"cold",size,original,null);
        var drag=new ArrayList<>(rows);
        drag.add(0,drag.remove(size-1));
        Object front=make.newInstance(mode,drag,0,List.of(),0,false);
        measure(queue,read,"dragFront",size,front,old);
        Object reordered=read.invoke(queue,front,null);
        measure(queue,read,"dragBack",size,original,reordered);
        keep=null;
    }
    public static void main(String[] args) throws Exception {
        try(var isolated=new URLClassLoader(new URL[]{Path.of(args[0]).toUri().toURL(),
                Path.of(args[1]).toUri().toURL()},ClassLoader.getPlatformClassLoader())) {
            loader=isolated;
            Object catalog=singleton("spw.cue.HostCatalog");
            catalog.getClass().getMethod("prepare").invoke(catalog);
            for(int n:new int[]{10000,50000,100000}) run(n);
        }
    }
}
