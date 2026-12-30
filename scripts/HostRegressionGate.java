import java.lang.reflect.*;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.classfile.instruction.InvokeInstruction;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Run with JDK 25 and an unmodified local Salt Player host archive. No native playback is started. */
public class HostRegressionGate {
    interface Action { Object invoke(Object[] arguments) throws Exception; }
    static ClassLoader loader;

    static final class TaskbarSink {
        final List<List<Object>> updates=new ArrayList<>();
        void update(boolean playing,long elapsed,long duration) {
            updates.add(List.of(playing,elapsed,duration));
        }
    }

    static Object hookRegistrar(Path folder) throws Exception {
        Class<?> frame=type("com.xuncorp.voxzen.workshop.hooks.WorkshopMethodFrame");
        Class<?> registrarType=frame.getConstructors()[0].getParameterTypes()[0];
        Constructor<?> registrar=registrarType.getConstructors()[0];
        Class<?> managerType=registrar.getParameterTypes()[0];
        Object manager=managerType.getConstructor(Path[].class).newInstance((Object)new Path[]{folder});
        return registrar.newInstance(manager);
    }

    static void taskbarProgressThroughHostFrame(Path folder,List<?> tracks) throws Exception {
        Class<?> frameType=type("com.xuncorp.voxzen.workshop.hooks.WorkshopMethodFrame");
        Constructor<?> frame=frameType.getConstructors()[0];
        Class<?>[] parameters=frame.getParameterTypes();
        Object hooks=hookRegistrar(folder);
        Method original=TaskbarSink.class.getDeclaredMethod("update",boolean.class,long.class,long.class);
        MethodHandle invokeOriginal=MethodHandles.lookup().unreflect(original);
        Object site=parameters[1].getConstructor(int.class,Method.class,MethodHandle.class)
            .newInstance(1,original,invokeOriginal);
        Object taskbar=singleton("spw.cue.HostTaskbarProgress");
        Method update=taskbar.getClass().getMethod("update",type("com.xuncorp.spw.workshop.api.hook.MethodHookParam"),List.class);
        Method isSkipped=frameType.getMethod("isOriginalSkipped");
        TaskbarSink sink=new TaskbarSink();
        Object nextTrack=frame.newInstance(hooks,site,sink,new Object[]{true,10_000L,30_000L});
        Object paused=frame.newInstance(hooks,site,sink,new Object[]{false,17_000L,30_000L});
        Object regular=frame.newInstance(hooks,site,sink,new Object[]{true,4_000L,30_000L});
        require(update.invoke(taskbar,nextTrack,tracks).equals(true) && isSkipped.invoke(nextTrack).equals(true),
            "The native taskbar must be called once with the replacement arguments");
        require(update.invoke(taskbar,paused,tracks).equals(true) && isSkipped.invoke(paused).equals(true),
            "Paused CUE progress must be relative to the track");
        require(update.invoke(taskbar,regular,List.of()).equals(false) && isSkipped.invoke(regular).equals(false),
            "Regular songs must use the host's standard taskbar progress");
        require(sink.updates.equals(List.of(List.of(true,0L,20_000L),List.of(false,7_000L,20_000L))),
            "The real hook frame did not forward CUE progress to the native method");
        System.out.println("PASS Windows taskbar updates through the real host hook frame");
    }

    static void verifyWindowsCueMedia(Object catalog,Path folder,List<?> tracks) throws Exception {
        Class<?> binding=type("spw.cue.WindowsCueMedia");
        Object media=binding.getConstructor().newInstance();
        Method publish=(Method)binding.getMethod("getPublish").invoke(media);
        verifyHookRegistration(catalog,publish);
        Class<?> properties=publish.getParameterTypes()[1];
        Constructor<?> create=properties.getConstructors()[0];
        var cover=folder.resolve("cover.jpg").toFile();
        Method status=binding.getMethod("coverStatus",Object.class);
        var defaultCover=folder.resolve("ic_track_cover_default.png").toFile();
        Object initial=create.newInstance("Disc",new String[]{"Original"},"Album",new String[]{"Band"},new String[]{""},0,0,defaultCover);
        require("默认图".equals(status.invoke(media,initial)), "Missing default JMTC cover diagnosis");
        Object pending=create.newInstance("Disc",new String[]{"Original"},"Album",new String[]{"Band"},new String[]{""},0,0,cover);
        require("文件不可用".equals(status.invoke(media,pending)), "Nonexistent JMTC cover must be reported");
        require(javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(8,8,java.awt.image.BufferedImage.TYPE_INT_RGB),
            "jpg",cover),"Missing JPEG test writer");
        require("文件就绪".equals(status.invoke(media,pending)), "Late JMTC cover file not detected");
        System.out.println("PASS Windows default, missing and late cover file in native media properties");
        Method apply=binding.getMethod("applyTrack",Object.class,String.class,type("spw.cue.CueTrack"));
        Field title=(Field)field(media,"title"), artists=(Field)field(media,"artists");
        Field file=Arrays.stream(properties.getFields()).filter(f->f.getType()==java.io.File.class).findFirst().orElseThrow();
        Object parser=singleton("spw.cue.CueParser");
        Path cue=Files.writeString(folder.resolve("windows.cue"),
            "FILE album.wav WAVE\nTRACK 01 AUDIO\nTITLE First\nPERFORMER Singer\nINDEX 01 00:00:00\nTRACK 02 AUDIO\nTITLE Second\nINDEX 01 00:10:00\n");
        Object sheet=parser.getClass().getMethod("read",Path.class).invoke(parser,cue);
        Object first=((List<?>)sheet.getClass().getMethod("getTracks").invoke(sheet)).getFirst();
        for (Object track:List.of(first,tracks.get(1),first)) {
            Object payload=create.newInstance("Disc",new String[]{"Original"},"Album",new String[]{"Band"},new String[]{""},0,0,cover);
            require(!(boolean)apply.invoke(media,payload,"Other",track) && title.get(payload).equals("Disc"),
                "A different source must retain native metadata");
            require((boolean)apply.invoke(media,payload,"Disc",track),"CUE metadata did not apply");
            require(title.get(payload).equals(track==first?"First":"Second") && file.get(payload).equals(cover) &&
                Arrays.equals((String[])artists.get(payload),new String[]{track==first?"Singer":"Original"}),
                "SMTC title, artist fallback or cover mismatch");
        }
        System.out.println("PASS Windows media metadata, source guard, native cover and artist fallback");

        Class<?> button=type("io.github.selemba1000.windows.ButtonPressedCallback");
        var constructor=button.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        Method accepts=type("spw.cue.WindowsCueMediaKt").getMethod("isCueNavigationCaller",String.class,String.class);
        require(!(boolean)accepts.invoke(null,"PlaybackService","MiniPlayer"),"Automatic changes must not become manual skips");
        List<String> callers=new ArrayList<>();
        Object delegate=java.lang.reflect.Proxy.newProxyInstance(loader,constructor.getParameterTypes(),(proxy,method,args)->{
            for (var frame:Thread.currentThread().getStackTrace()) {
                if ((boolean)accepts.invoke(null,frame.getClassName(),"MiniPlayer")) callers.add(frame.getClassName());
            }
            return null;
        });
        button.getMethod("callback").invoke(constructor.newInstance(delegate));
        require(callers.equals(List.of(button.getName())),"Windows media button must reach manual CUE navigation exactly once");
        System.out.println("PASS Windows media button callback identifies manual CUE navigation");
    }

    static void verifyHookRegistration(Object catalog,Method method) throws Exception {
        Object receiver=hookResolver(catalog);
        Method resolve=Arrays.stream(receiver.getClass().getMethods())
            .filter(m->Arrays.equals(m.getParameterTypes(),new Class<?>[]{String.class,String.class,List.class}))
            .findFirst().orElseThrow();
        Object site=resolve.invoke(receiver,method.getDeclaringClass().getName(),method.getName(),
            Arrays.stream(method.getParameterTypes()).map(Class::getName).toList());
        Method resolved=(Method)Arrays.stream(site.getClass().getMethods()).filter(m->m.getReturnType()==Method.class && m.getParameterCount()==0)
            .findFirst().orElseThrow().invoke(site);
        require(resolved.equals(method),"Salt Player's actual MethodHook resolver must accept "+method);
    }

    static Object hookResolver(Object catalog) throws Exception {
        Class<?> frame=type("com.xuncorp.voxzen.workshop.hooks.WorkshopMethodFrame");
        Class<?> registrar=frame.getConstructors()[0].getParameterTypes()[0];
        Method registration=registrar.getMethod("hookMethod",String.class,String.class,List.class,
            type("com.xuncorp.spw.workshop.api.hook.MethodHook"));
        List<?> calls=(List<?>)catalog.getClass().getMethod("calls",Method.class).invoke(catalog,registration);
        InvokeInstruction resolution=calls.stream().map(InvokeInstruction.class::cast).filter(call ->
            call.type().stringValue().startsWith("(Ljava/lang/String;Ljava/lang/String;Ljava/util/List;)Lcom/xuncorp/voxzen/workshop/hooks/"))
            .findFirst().orElseThrow();
        Class<?> resolver=type(resolution.owner().asInternalName().replace('/','.'));
        return Arrays.stream(resolver.getFields()).filter(f->Modifier.isStatic(f.getModifiers()) && f.getType()==resolver)
            .findFirst().orElseThrow().get(null);
    }

    static void verifySongsLocate(Object catalog,Method list) throws Exception {
        Object locate=resolve("spw.cue.NativeSongLocate",list);
        Class<?> caller=(Class<?>)field(locate,"caller");
        Method scrollbar=(Method)field(locate,"scrollbar");
        Class<?> composer=type("androidx.compose.runtime.Composer");
        Object receiver=hookResolver(catalog);
        Method resolve=Arrays.stream(receiver.getClass().getMethods())
            .filter(m->Arrays.equals(m.getParameterTypes(),new Class<?>[]{String.class,String.class,String.class,List.class}))
            .findFirst().orElseThrow();
        Object site=resolve.invoke(receiver,scrollbar.getDeclaringClass().getName(),scrollbar.getName(),caller.getName(),
            Arrays.stream(scrollbar.getParameterTypes()).takeWhile(t->t!=composer).map(Class::getName).toList());
        Method resolved=(Method)Arrays.stream(site.getClass().getMethods()).filter(m->m.getReturnType()==Method.class && m.getParameterCount()==0)
            .findFirst().orElseThrow().invoke(site);
        require(resolved.equals(scrollbar),"Locate must attach to the existing native Songs layout");
        require(field(locate,"icon")!=null,"Host locate glyph missing");
        System.out.println("PASS Songs locate attaches to the native scroll layout and reuses the host glyph");
    }

    static void albumEndThroughHostFrame(Path folder,Object albumEnd,Method finish,Path audio,List<?> tracks) throws Exception {
        Class<?> frameType=type("com.xuncorp.voxzen.workshop.hooks.WorkshopMethodFrame");
        Constructor<?> frame=frameType.getConstructors()[0];
        MethodHandle original=MethodHandles.privateLookupIn(finish.getDeclaringClass(),MethodHandles.lookup()).unreflect(finish);
        Object site=frame.getParameterTypes()[1].getConstructor(int.class,Method.class,MethodHandle.class)
            .newInstance(1,finish,original);
        Object hooks=hookRegistrar(folder);
        Class<?> f0=type("kotlin.jvm.functions.Function0"), f2=type("kotlin.jvm.functions.Function2");
        Method intercept=albumEnd.getClass().getMethod("interceptNaturalEnd",
            type("com.xuncorp.spw.workshop.api.hook.MethodHookParam"),f0);
        Class<?> mediaItem=type("com.xuncorp.spw.workshop.api.PlaybackExtensionPoint$MediaItem");
        Object media=mediaItem.getConstructor(String.class,String.class,String.class,String.class,String.class,
            String.class,int.class,String.class,int.class,long.class,boolean.class,boolean.class)
            .newInstance("Whole album","Artist","Album","Artist",audio.toString(),"album",0,"",0,30_000L,false,true);
        Object playback=function("com.xuncorp.spw.workshop.api.WorkshopApi$Playback",media);
        Class<?> apiType=type("com.xuncorp.spw.workshop.api.WorkshopApi");
        Field instance=type(apiType.getName()+"$Companion").getField("instance");
        Object previous=instance.get(null);
        Object sequenceCompanion=type("spw.cue.CueAlbumSequence").getField("Companion").get(null);
        Method advance=sequenceCompanion.getClass().getMethod("advanceAtNativeEnd",String.class);
        Method successor=sequenceCompanion.getClass().getMethod("hasNativeSuccessor",String.class);
        List<Object> positions=new ArrayList<>();
        Object albumCue=type("spw.cue.AlbumCue").getConstructor(List.class,long.class).newInstance(tracks,30_000L);
        Object disc=type("spw.cue.CueAlbumSequence$Disc").getConstructor(String.class,Path.class,albumCue.getClass(),f2)
            .newInstance("album",audio,albumCue,callback(f2.getName(),a->{ positions.add(a[0]); return null; }));
        Class<?> sequenceType=type("spw.cue.CueAlbumSequence");
        Object sequence=sequenceType.getConstructor(List.class,f0).newInstance(List.of(disc),function(f0.getName(),true));
        try {
            instance.set(null,function(apiType.getName(),playback));
            sequenceType.getMethod("select",String.class,long.class,boolean.class).invoke(sequence,"album",10_000L,true);
            for (String mode:List.of("CircleEnd","Random","RepeatOne","Circle")) {
                boolean loops=mode.equals("Circle");
                Object call=frame.newInstance(hooks,site,null,new Object[finish.getParameterCount()]);
                require(successor.invoke(sequenceCompanion,mode).equals(loops),"Only album list loop should own the final disc's next item: "+mode);
                intercept.invoke(albumEnd,call,callback(f0.getName(),a->advance.invoke(sequenceCompanion,mode)!=null));
                require(frameType.getMethod("isOriginalSkipped").invoke(call).equals(loops),
                    "The real host end frame must suppress the next item in album list loop: "+mode);
            }
            require(positions.equals(List.of(10_000L,0L)),"Album list loop must play the first CUE track after the last one");
        } finally {
            sequenceCompanion.getClass().getMethod("clear").invoke(sequenceCompanion);
            instance.set(null,previous);
        }
        System.out.println("PASS album list loop returns to the first CUE track through the host end frame");
    }

    static void wholeSongThroughHostFrame(Path folder,Object song,Object page,Object source,List<?> groups,String expectedArtist) throws Exception {
        List<?> starts=(List<?>)song.getClass().getMethod("orderedStartCallbacks").invoke(song);
        Method start=starts.stream().map(Method.class::cast).filter(method->method.getParameterCount()==3)
            .findFirst().orElseThrow();
        Class<?> frameType=type("com.xuncorp.voxzen.workshop.hooks.WorkshopMethodFrame");
        Constructor<?> frame=frameType.getConstructors()[0];
        MethodHandle original=MethodHandles.privateLookupIn(start.getDeclaringClass(),MethodHandles.lookup()).unreflect(start);
        Object site=frame.getParameterTypes()[1].getConstructor(int.class,Method.class,MethodHandle.class)
            .newInstance(1,start,original);
        Object hooks=hookRegistrar(folder);
        // With the native playback flag the callback must prepare per-row metadata before delegating.
        Object call=frame.newInstance(hooks,site,null,trackClick(start,groups,source,expectedArtist!=null));
        Method before=page.getClass().getDeclaredMethod("beforeOrderedStart",
            type("com.xuncorp.spw.workshop.api.hook.MethodHookParam"));
        before.setAccessible(true);
        Object order=singleton("spw.cue.CueSongOrder");
        Method whole=order.getClass().getMethod("isWholeFile",String.class);
        String id=(String)song.getClass().getMethod("id",Object.class).invoke(song,source);
        try {
            before.invoke(page,call);
            require(whole.invoke(order,id).equals(true) && whole.invoke(order,"normal").equals(false),
                "Clicking the native whole-audio row must select the whole source");
            require(Objects.equals(expectedArtist,order.getClass().getMethod("wholeFileArtist",String.class).invoke(order,id)),
                "The Songs callback must publish the whole-file artist before native playback starts");
            require(frameType.getMethod("isOriginalSkipped").invoke(call).equals(false),
                "When there is no ordered projection, the native whole-audio play action must still run");
        } finally {
            order.getClass().getMethod("clear").invoke(order);
        }
        System.out.println("PASS whole-song click records the source through the real host hook frame");
    }

    static void verifyQueueSnapshots() throws Exception {
        Object queue=type("spw.cue.HostCueQueue").getConstructor().newInstance();
        Class<?> state=(Class<?>)field(queue,"stateType");
        Constructor<?> make=Arrays.stream(state.getConstructors()).filter(c->c.getParameterCount()==6).findFirst().orElseThrow();
        Object mode=make.getParameterTypes()[0].getEnumConstants()[0];
        Constructor<?> wrap=((Class<?>)field(queue,"entryType")).getConstructor(int.class,Object.class);
        Constructor<?> media=((Class<?>)field(queue,"media")).getConstructor(
            String.class,String.class,String.class,String.class,String.class,String.class);
        Object a=media.newInstance("a","a","a","a","a",Path.of("a.wav").toAbsolutePath().toString());
        Object b=media.newInstance("b","b","b","b","b",Path.of("b.wav").toAbsolutePath().toString());
        Object replacement=media.newInstance("b","b","b","b","b",Path.of("replacement.wav").toAbsolutePath().toString());
        List<Object> rows=new ArrayList<>(List.of(wrap.newInstance(0,a),wrap.newInstance(1,b)));
        // Two different queue entries can point at the very same media item.
        var duplicate=wrap.newInstance(2,a);
        var ordinaryOrder=List.of(rows.get(0),rows.get(1),duplicate);
        var randomOrder=List.of(duplicate,rows.get(0),rows.get(1));
        Object randomMode=Arrays.stream(make.getParameterTypes()[0].getEnumConstants())
            .filter(e->((Enum<?>)e).name().equals("Random")).findFirst().orElseThrow();
        Object queued=make.newInstance(randomMode,ordinaryOrder,2,randomOrder,0,true);
        List<?> access=(List<?>)field(queue,"fields");
        var originalItems=(List<?>)((Method)access.get(1)).invoke(queued);
        var randomItems=(List<?>)((Method)access.get(3)).invoke(queued);
        require(((Method)access.get(0)).invoke(queued)==randomMode && ((Method)access.get(5)).invoke(queued).equals(true) &&
            originalItems.get((int)((Method)access.get(2)).invoke(queued))==duplicate &&
            randomItems.get((int)((Method)access.get(4)).invoke(queued))==duplicate &&
            originalItems.get(0)!=duplicate && ((Method)field(queue,"entry")).invoke(duplicate)==a,
            "Queue cursors must select the same entry when the source repeats");
        System.out.println("PASS original and random cursors select the same duplicate entry on one queue snapshot");
        Object original=make.newInstance(mode,rows,0,List.of(),0,false);
        Object snapshot=queue.getClass().getMethod("snapshot",Object.class).invoke(queue,original);
        Method rebuild=queue.getClass().getMethod("snapshot",Object.class,snapshot.getClass());
        Object moved=make.newInstance(mode,List.of(wrap.newInstance(0,a),wrap.newInstance(1,b)),1,List.of(),0,false);
        require(rebuild.invoke(queue,moved,snapshot)==snapshot,"Changing cursor alone must reuse the physical sources");
        Method exact=queue.getClass().getMethod("holdsExactly",Object.class,List.class);
        require(Boolean.TRUE.equals(exact.invoke(queue,moved,List.of(a,b))),"Cursor-only changes must keep queue identity");
        for(List<Object> changed:List.of(List.of(wrap.newInstance(0,b),wrap.newInstance(1,a)),
                List.of(wrap.newInstance(0,a),wrap.newInstance(1,replacement)),List.of(wrap.newInstance(0,a)))) {
            Object next=make.newInstance(mode,changed,0,List.of(),0,false);
            require(!snapshot.equals(rebuild.invoke(queue,next,snapshot)),"Stale queue after reorder, path change or removal");
            require(Boolean.FALSE.equals(exact.invoke(queue,next,List.of(a,b))),"Prepared queue ignored a different host item");
        }
        Method matches=queue.getClass().getMethod("matchesState",Object.class,snapshot.getClass());
        List<?> initial=(List<?>)field(snapshot,"sources");
        Object middle=make.newInstance(mode,List.of(wrap.newInstance(0,a),wrap.newInstance(1,replacement),
            wrap.newInstance(2,b)),0,List.of(),0,false);
        Object extended=rebuild.invoke(queue,middle,snapshot);
        List<?> after=(List<?>)field(extended,"sources");
        require(initial.get(0)==after.get(0) && field(initial.get(1),"audio")==field(after.get(2),"audio") &&
            field(after.get(2),"index").equals(2),"Shifted tail must retain its decoded path but receive a new index");
        Object removed=rebuild.invoke(queue,original,extended);
        require(removed.equals(snapshot) && field(((List<?>)field(removed,"sources")).get(1),"index").equals(1),
            "Removing a middle source failed to restore the original queue");
        System.out.println("PASS insert and remove update indices without reparsing the unchanged tail");

        // Move the last song to the front and back. The two other immutable items must
        // keep their decoded paths, with positions matching a full host decode.
        var dragged=make.newInstance(mode,List.of(wrap.newInstance(0,b),wrap.newInstance(1,a),
            wrap.newInstance(2,replacement)),1,List.of(),0,false);
        Object front=rebuild.invoke(queue,dragged,extended);
        List<?> frontRows=(List<?>)field(front,"sources");
        require(front.equals(rebuild.invoke(queue,dragged,null)), "Moving a song to the front changed the wrong file");
        for (int i=0;i<2;i++) {
            require(field(frontRows.get(i+1),"audio")==field(after.get(i),"audio") &&
                    field(frontRows.get(i+1),"index").equals(i+1),"Shifted row did not retain its own path");
        }
        Object back=rebuild.invoke(queue,middle,front);
        List<?> backRows=(List<?>)field(back,"sources");
        require(back.equals(extended) && field(backRows.get(0),"audio")==field(frontRows.get(1),"audio") &&
                field(backRows.get(1),"audio")==field(frontRows.get(2),"audio"),
                "Moving a song back lost the neighboring paths");
        require(Boolean.FALSE.equals(exact.invoke(queue,dragged,field(extended,"items"))),
                "Reordered playback must invalidate the old prepared order");
        System.out.println("PASS moving a song in either direction preserves shifted media and updates all indices");

        // Compare the incremental and cold paths, including duplicate IDs, empty queues and reused rows.
        var random=new Random(1502L);
        Object clone=media.newInstance("a","a","a","a","a",Path.of("a.wav").toAbsolutePath().toString());
        List<Object> choices=List.of(a,b,replacement,clone);
        Object last=snapshot;
        for(int turn=0;turn<400;turn++) {
            List<Object> changed=new ArrayList<>();
            int size=random.nextInt(16);
            for(int i=0;i<size;i++) changed.add(wrap.newInstance(i,choices.get(random.nextInt(choices.size()))));
            Object next=make.newInstance(mode,changed,0,List.of(),0,false);
            Object cold=rebuild.invoke(queue,next,null);
            Object warm=rebuild.invoke(queue,next,last);
            require(cold.equals(warm),"Incremental queue diverged from cold decoding");
            require(matches.invoke(queue,next,last).equals(cold.equals(last)) &&
                Boolean.TRUE.equals(matches.invoke(queue,next,warm)),"Queue equality diverged from full decoding");
            List<?> fresh=(List<?>)field(cold,"items"), cached=(List<?>)field(warm,"items");
            for(int i=0;i<size;i++) require(fresh.get(i)==cached.get(i),"New media was replaced by an equal old instance");
            last=warm;
        }
        System.out.println("PASS 400 host queue edits retain exact media identities and cold snapshot equivalence");
        var current=type("spw.cue.HostCurrentPlayback").getConstructor().newInstance();
        Method audio=current.getClass().getMethod("audioPath",Object.class);
        Object before=audio.invoke(current,b);
        require(before==audio.invoke(current,b),"Progress callbacks must reuse the same decoded location");
        require(Path.of("replacement.wav").toAbsolutePath().equals(audio.invoke(current,replacement)),
            "Changing the file under a reused ID must invalidate the monitor path");
        require(before.equals(audio.invoke(current,b)), "Switching back lost the old path");
        System.out.println("PASS playback path reuse and same-ID file replacement on host media");
        // Supply the cursor explicitly: no native playback controller in the headless host archive.
        Method locate=queue.getClass().getMethod("currentSourceIndex",snapshot.getClass(),Object.class,Integer.class);
        require(locate.invoke(queue,snapshot,replacement,1)==null, "Stale ID matched an unrelated file");
        require(locate.invoke(queue,snapshot,b,1).equals(1),"Current media did not match the expected source");
        require(locate.invoke(queue,snapshot,b,0).equals(1),"Outdated cursor hid a matching source");
        require(locate.invoke(queue,extended,replacement,2).equals(1),"Replacement file must win over a duplicate ID");
        System.out.println("PASS stale local media IDs do not advance from the wrong physical track");
        System.out.println("PASS queue snapshot reuse checks all media in order and rejects a changed scope");
    }

    static void nativeRowPalette() throws Exception {
        Class<?> presentation=type("spw.cue.NativeSongPresentationKt");
        Class<?> palette=type("com.moriafly.salt.ui.SaltColors");
        Method neutral=presentation.getMethod("neutralRowColors",palette);
        Constructor<?> create=Arrays.stream(palette.getDeclaredConstructors())
            .filter(c -> c.getParameterCount()>2 && Arrays.stream(c.getParameterTypes()).allMatch(t -> t==long.class))
            .findFirst().orElseThrow();
        require(create.trySetAccessible(),"SaltUI palette must be available");
        List<Method> colorGetters=Arrays.stream(palette.getMethods()).filter(m -> m.getParameterCount()==0 &&
            m.getReturnType()==long.class && m.getName().startsWith("get")).toList();
        Method text=colorGetters.stream().filter(m -> m.getName().startsWith("getText-")).findFirst().orElseThrow();
        Method highlight=colorGetters.stream().filter(m -> m.getName().startsWith("getHighlight-")).findFirst().orElseThrow();
        for (int variant=0; variant<2; variant++) {
            Object[] arguments=new Object[create.getParameterCount()];
            for (int index=0; index<arguments.length; index++) {
                arguments[index]=0xff10203000000000L+(variant*40L+index)*0x100000000L;
            }
            Object original=create.newInstance(arguments);
            Object before=highlight.invoke(original);
            require(!before.equals(text.invoke(original)),"Accent and title must be separate palette entries");
            Object modified=neutral.invoke(null,original);
            for (Method getter:colorGetters) {
                Method source=getter.equals(highlight)?text:getter;
                require(getter.invoke(modified).equals(source.invoke(original)), "Changed unexpected SaltUI color: "+getter.getName());
            }
            require(highlight.invoke(original).equals(before),"Rows outside the override must keep the original accent");
        }
        System.out.println("PASS native row color override uses SaltUI without changing the shared theme");
    }

    // Check compiled calls including generated Compose lambdas against the actual SPW archive.
    static void verifySaltUiBindings(Path plugin) throws Exception {
        var classFile = java.lang.classfile.ClassFile.of();
        var checked = new HashSet<String>();
        var owners = new HashSet<String>();
        try (var jar = new java.util.jar.JarFile(plugin.toFile())) {
            for (var entry : Collections.list(jar.entries())) {
                String path = entry.getName();
                require(!path.startsWith("com/moriafly/salt/"), "SaltUI must be provided by SPW");
                if (!path.startsWith("spw/cue/") || !path.endsWith(".class")) continue;
                boolean hover = path.matches("spw/cue/(CueHintKt|NativeSongLocate|CueMiniSeekbarKt).*");
                java.lang.classfile.ClassModel model;
                try (var data = jar.getInputStream(entry)) {
                    model = classFile.parse(data.readAllBytes());
                }
                for (var method : model.methods()) {
                    if (method.code().isEmpty()) continue;
                    for (var instruction : method.code().get()) {
                        if (!(instruction instanceof InvokeInstruction call)) continue;
                        String owner = call.owner().asInternalName();
                        if (hover &&
                            owner.startsWith("androidx/compose/ui/window/Popup")) {
                            throw new AssertionError("Hover hints must stay in the same scene: " + path);
                        }
                        if (!owner.startsWith("com/moriafly/salt/ui/") &&
                            !owner.equals("androidx/compose/foundation/text/BasicTextFieldKt") &&
                            !owner.startsWith("androidx/compose/foundation/text/input/")) continue;
                        owners.add(owner);
                        String name = call.name().stringValue(), descriptor = call.type().stringValue();
                        String signature = owner + "." + name + descriptor;
                        if (!checked.add(signature)) continue;
                        Class<?> target = type(owner.replace('/', '.'));
                        var mt = java.lang.invoke.MethodType.fromMethodDescriptorString(descriptor, loader);
                        if (name.equals("<init>")) {
                            target.getConstructor(mt.parameterArray());
                        } else {
                            require(Arrays.stream(target.getMethods()).anyMatch(m ->
                                name.equals(m.getName()) && m.getReturnType() == mt.returnType()
                                && Arrays.equals(m.getParameterTypes(), mt.parameterArray())
                                && Modifier.isStatic(m.getModifiers()) == (call.opcode() == java.lang.classfile.Opcode.INVOKESTATIC)),
                                "Missing public UI binding: " + signature);
                        }
                    }
                }
            }
        }
        for (String owner : List.of("lazy/LazyDslKt", "lazy/layout/LazyLayoutCacheWindowKt", "ScrollKt",
                "icons/CheckKt", "icons/UncheckKt", "icons/CloseKt", "IconKt", "ButtonKt")) {
            require(owners.contains("com/moriafly/salt/ui/" + owner), "Missing SaltUI integration: " + owner);
        }
        System.out.println("PASS SPW public SaltUI and search bindings (" + checked.size() + " signatures) and in-scene hover hints");
    }

    static void verifyNativeAlbumText(Object catalog) throws Exception {
        Class<?> textOwner=type("com.moriafly.salt.ui.TextKt");
        Method wrapper=Arrays.stream(type("spw.cue.NativeAlbumTextKt").getDeclaredMethods())
            .filter(method -> method.getName().equals("NativeAlbumText")).findFirst().orElseThrow();
        List<?> calls=(List<?>)catalog.getClass().getMethod("calls",Method.class).invoke(catalog,wrapper);
        List<InvokeInstruction> textCalls=calls.stream().map(InvokeInstruction.class::cast)
            .filter(call -> call.owner().asInternalName().equals("com/moriafly/salt/ui/TextKt")).toList();
        require(!textCalls.isEmpty(),"Album text must call the public SaltUI Text component");
        for (InvokeInstruction call:textCalls) {
            require(Arrays.stream(textOwner.getDeclaredMethods()).anyMatch(method ->
                Modifier.isPublic(method.getModifiers()) && Modifier.isStatic(method.getModifiers()) &&
                method.getName().equals(call.name().stringValue()) && method.getName().startsWith("Text") &&
                java.lang.invoke.MethodType.methodType(method.getReturnType(),method.getParameterTypes())
                    .descriptorString().equals(call.type().stringValue())),
                "The SPW host must provide the exact SaltUI Text signature used by album rows");
        }
        System.out.println("PASS album text links directly to the SPW host SaltUI Text component");
    }

    static void verifyNativeMixedMenu(Object catalog,Object selection,Path folder) throws Exception {
        Method popup=(Method)field(selection,"popup");
        Class<?> menu=type("spw.cue.NativeSongMenu");
        Object companion=menu.getField("Companion").get(null);
        Method items=(Method)companion.getClass().getMethod("resolveBuilder",Class.class).invoke(companion,popup.getDeclaringClass());
        verifyHookRegistration(catalog,items);
        Method dialog=(Method)companion.getClass().getMethod("resolveDialog",Class.class).invoke(companion,popup.getDeclaringClass());
        Object resolver=hookResolver(catalog);
        Method lookup=Arrays.stream(resolver.getClass().getMethods())
            .filter(m->Arrays.equals(m.getParameterTypes(),new Class<?>[]{String.class,String.class,String.class,List.class}))
            .findFirst().orElseThrow();
        Object site=lookup.invoke(resolver,dialog.getDeclaringClass().getName(),dialog.getName(),popup.getDeclaringClass().getName(),
            Arrays.stream(dialog.getParameterTypes()).limit(2).map(Class::getName).toList());
        Method siteMethod=Arrays.stream(site.getClass().getMethods())
            .filter(m->m.getReturnType()==Method.class && m.getParameterCount()==0).findFirst().orElseThrow();
        require(siteMethod.invoke(site).equals(dialog),"SPW dialog must be replaceable at its real menu call site");
        Class<?> function1=type("kotlin.jvm.functions.Function1"), function0=type("kotlin.jvm.functions.Function0");
        Class<?> partition=type("spw.cue.CueSongMenuSelection");
        Object planFactory=partition.getField("Companion").get(null);
        Method partitionSelection=planFactory.getClass().getMethod("from",Set.class,function1,function1);
        Object normal=track(Path.of("ordinary.wav"),"regular");
        Object whole=track(Path.of("disc.wav"),"whole");
        Object cue1=track(Path.of("disc.wav"),"spw.cue.support:songs:4:disc:1");
        Object cue2=track(Path.of("disc.wav"),"spw.cue.support:songs:4:disc:2");
        Object isCue=callback("kotlin.jvm.functions.Function1",a->a[0]==cue1 || a[0]==cue2);
        Map<Object,String> visible=Map.of(cue1,"cue-1",cue2,"cue-2");
        Object cueKey=callback("kotlin.jvm.functions.Function1",a->visible.get(a[0]));
        Object plan=partitionSelection.invoke(planFactory,Set.of(normal,whole,cue1,cue2),isCue,cueKey);
        Set<?> cueEntries=(Set<?>)partition.getMethod("getCueEntries").invoke(plan);
        require(partition.getMethod("getNativeTracks").invoke(plan).equals(Set.of(normal,whole)) &&
            cueEntries.equals(Set.of("cue-1","cue-2")), "Mixed selection must separate two segments sharing one WAV");
        require(partitionSelection.invoke(planFactory,Set.of(normal,whole),isCue,cueKey)==null &&
            partitionSelection.invoke(planFactory,Set.of(normal,cue1,cue2),isCue,
                callback("kotlin.jvm.functions.Function1",a->a[0]==cue1?"cue-1":null))==null,
            "Ordinary and unresolved selections must retain their fallback paths");

        Object purePlan=partitionSelection.invoke(planFactory,Set.of(cue1,cue2),isCue,cueKey);
        require(((Set<?>)partition.getMethod("getNativeTracks").invoke(purePlan)).isEmpty() &&
            partition.getMethod("getCueEntries").invoke(purePlan).equals(cueEntries),
            "CUE-only menus must preserve both virtual entries without sending a real track to the host");
        Class<?> scope=type("com.moriafly.salt.ui.popup.PopupMenuScope");
        Class<?> anchorType=type("com.moriafly.salt.ui.popup.PopupMenuAnchor");
        Object anchor=anchorType.getConstructor().newInstance(), unrelated=anchorType.getConstructor().newInstance();
        var picked=new ArrayList<String>();
        Object unit=type("kotlin.Unit").getField("INSTANCE").get(null);
        Object hide=callback("kotlin.jvm.functions.Function1",a->{require(cueEntries.equals(a[0]),"Hide must receive only CUE keys");picked.add("hide");return unit;});
        Object remove=callback("kotlin.jvm.functions.Function1",a->{require(cueEntries.equals(a[0]),"Remove must receive only CUE keys");picked.add("remove");return unit;});
        Object nativeMenu=menu.getConstructor(Method.class,function1,function1).newInstance(popup,hide,remove);
        Method select=menu.getMethod("select",anchorType,partition,boolean.class);
        Object pure=select.invoke(nativeMenu,unrelated,purePlan,true);
        require(((Set<?>)pure).isEmpty(), "Pure CUE must not expose regular track IDs");
        Set<?> nativeTracks=(Set<?>)select.invoke(nativeMenu,anchor,plan,true);
        require(new HashSet<>(nativeTracks).equals(Set.of(normal,whole)), "The native menu must receive only regular track objects");
        require(select.invoke(nativeMenu,anchor,plan,false)==nativeTracks,"The selection must survive menu dismissal");
        Class<?> state=type("com.moriafly.salt.ui.popup.PopupState");
        Constructor<?> create=state.getConstructor(boolean.class);
        Field removal=pure.getClass().getDeclaredField("removal");
        removal.setAccessible(true);
        Method getExpanded=state.getMethod("getExpend");
        Method click=type("com.moriafly.salt.ui.popup.MenuEntry$Action").getMethod("getOnClick");
        Method invoke=function0.getMethod("invoke");
        Method accept=menu.getMethod("confirmSelection",Set.class,state);
        var hooks=hookRegistrar(Files.createDirectory(folder.resolve("native-removal-plugins")));
        Class<?> frameType=type("com.xuncorp.voxzen.workshop.hooks.WorkshopMethodFrame");
        Constructor<?> frame=frameType.getConstructors()[0];
        MethodHandle original=MethodHandles.privateLookupIn(items.getDeclaringClass(),MethodHandles.lookup()).unreflect(items);
        Object siteFrame=frame.getParameterTypes()[1].getConstructor(int.class,Method.class,MethodHandle.class)
            .newInstance(41,items,original);
        Method build=menu.getMethod("buildItems",type("com.xuncorp.spw.workshop.api.hook.MethodHookParam"));
        Method entries=type("com.moriafly.salt.ui.popup.PopupMenuScopeKt").getMethod("buildMenuEntries",function1);
        Object options=popup.getParameterTypes()[2].getConstructor().newInstance();
        Object another=partition.getConstructor(Set.class,Set.class).newInstance(Set.of(),Set.of("cue-1"));
        Object singleAnchor=anchorType.getConstructor().newInstance();
        Object single=select.invoke(nativeMenu,singleAnchor,another,true);
        for (Object tracks:List.of(single,pure,nativeTracks)) {
            Object dialogState=create.newInstance(false);
            removal.set(tracks,dialogState);
            Object playlist=create.newInstance(false);
            Object[] args=new Object[items.getParameterCount()];
            args[0]=tracks;
            args[8]=options;
            args[args.length-3]=dialogState;
            args[args.length-2]=playlist;
            Object builder=callback(function1.getName(),a->{
                args[args.length-1]=a[0];
                Object call=frame.newInstance(hooks,siteFrame,null,args);
                build.invoke(nativeMenu,call);
                require(frameType.getMethod("isOriginalSkipped").invoke(call).equals(true),"The real host builder must run only once");
                return unit;
            });
            List<?> actions=(List<?>)entries.invoke(null,builder);
            int n=actions.size();
            require(n>=3 && actions.get(n-2).getClass().getSimpleName().equals("Divider"),"Native remove and hide need a divider");
            if (tracks!=nativeTracks) require(n==3,"Pure CUE must exclude unrelated file and playlist actions");
            else require(n>3,"Mixed selection must retain original track actions");
            Object removeClick=click.invoke(actions.get(n-3));
            require(removeClick.getClass().getClassLoader()==items.getDeclaringClass().getClassLoader() &&
                removeClick.getClass().getNestHost()==items.getDeclaringClass(),"The actual SPW action must survive filtering");
            invoke.invoke(removeClick);
            require(getExpanded.invoke(dialogState).equals(true) && getExpanded.invoke(playlist).equals(false) &&
                picked.isEmpty(),"Remove must open the library confirmation without changing any file");
            state.getMethod("dismiss").invoke(dialogState);
            accept.invoke(nativeMenu,tracks,dialogState);
            require(picked.isEmpty(),"Cancel must leave the selection untouched");
            if (tracks==nativeTracks) {
                invoke.invoke(click.invoke(actions.get(n-1)));
                Object newer=partition.getConstructor(Set.class,Set.class).newInstance(Set.of(normal,whole),Set.of("new-cue"));
                Object reopened=select.invoke(nativeMenu,anchor,newer,true);
                invoke.invoke(click.invoke(actions.get(n-1)));
                require(reopened!=nativeTracks && picked.equals(List.of("hide")),"Stale callbacks cannot mutate a later selection");
            }
        }
        Object stale=removal.get(single);
        state.getMethod("expend").invoke(stale);
        select.invoke(nativeMenu,singleAnchor,null,false);
        accept.invoke(nativeMenu,single,stale);
        Object valid=removal.get(pure);
        state.getMethod("expend").invoke(valid);
        accept.invoke(nativeMenu,pure,valid);
        accept.invoke(nativeMenu,pure,valid);
        require(picked.equals(List.of("hide","remove")) && getExpanded.invoke(valid).equals(false),
            "Only one current confirmation may remove the two segments, without a library call");
        System.out.println("PASS actual SPW menu builder for unchecked single, CUE-only and mixed selections");
        System.out.println("PASS host remove action opens the library dialog, with no duplicate CUE removal");
        System.out.println("PASS cancellation, stale callbacks and repeated CUE confirmation preserve other tracks");
    }

    static void verifyCueRowNativeMenuRequest(Object target,Object selection) throws Exception {
        Class<?> selectionType=selection.getClass();
        Method groupSetter=(Method)field(selection,"groupSetter");
        Class<?> selectorType=groupSetter.getDeclaringClass();
        Class<?> stateType=((Method)field(selection,"scrollState")).getReturnType();
        Class<?> lazy=type("androidx.compose.foundation.lazy.LazyListState");
        Object state=stateType.getConstructor(lazy).newInstance(lazy.getConstructor(int.class,int.class).newInstance(0,0));
        Object selector=selectorType.getConstructor(stateType).newInstance(state);
        Method write=(Method)field(selection,"setSelectedKeys");
        String cueKey="spw.cue.support:songs:4:disc:1", normalKey="normal", anotherKey="spw.cue.support:songs:4:disc:2";
        Object cue=track(Path.of("disc.wav"),cueKey), normal=track(Path.of("normal.wav"),normalKey);
        Object another=track(Path.of("disc.wav"),anotherKey);
        Constructor<?> group=(Constructor<?>)field(target,"group");
        groupSetter.invoke(selector,List.of(group.newInstance("A",List.of(cue,normal,another))));

        Class<?> popupType=type("com.moriafly.salt.ui.popup.PopupState"), anchorType=type("com.moriafly.salt.ui.popup.PopupMenuAnchor");
        Class<?> mutable=type("androidx.compose.runtime.MutableState");
        Object popup=popupType.getConstructor(boolean.class).newInstance(false);
        Object oldAnchor=anchorType.getConstructor().newInstance(), cueAnchor=anchorType.getConstructor().newInstance();
        Class<?> snapshots=type("androidx.compose.runtime.SnapshotStateKt");
        Object anchorSlot=snapshots.getMethod("mutableStateOf",Object.class,type("androidx.compose.runtime.SnapshotMutationPolicy"))
            .invoke(null,oldAnchor,snapshots.getMethod("structuralEqualityPolicy").invoke(null));
        Method builder=(Method)target.getClass().getMethod("getListBuilder").invoke(target);
        Object[] args=new Object[builder.getParameterCount()];
        int popupSlot=Arrays.asList(builder.getParameterTypes()).indexOf(type("com.moriafly.salt.ui.popup.PopupState"));
        require(popupSlot>0,"Missing track popup state");
        args[selectorIndex(builder,selector)]=selector;args[popupSlot]=popup;args[popupSlot+1]=anchorSlot;
        Method request=selectionType.getMethod("cueMenuRequest",Method.class,Object[].class,Object.class);
        require(request.invoke(selection,builder,args,selector)==null,"An unregistered menu hook must not replace the CUE popup");

        Field route=selectionType.getDeclaredField("mixedMenuRoute");
        route.setAccessible(true);
        Object prior=route.get(selection);
        int[] resolutions={0};
        route.set(selection,callback("kotlin.jvm.functions.Function1",a -> {
            resolutions[0]++;
            if(a[0].equals(Set.of(cue,normal)))return Set.of(cueKey);
            if(a[0].equals(Set.of(cue,another)))return Set.of(cueKey,anotherKey);
            return Set.of();
        }));
        try {
            Object bridge=request.invoke(selection,builder,args,selector);
            require(bridge!=null,"Native list builder must provide its actual PopupState and anchor slot");
            require(request.invoke(selection,builder,args,new Object())==null,"An unrelated list cannot open this popup");
            Method canOpen=bridge.getClass().getMethod("canOpen",String.class);
            Method open=bridge.getClass().getMethod("open",String.class,anchorType);
            Method getAnchor=mutable.getMethod("getValue"), expanded=popupType.getMethod("getExpend");
            write.invoke(state,Set.of(cueKey,normalKey));
            require(canOpen.invoke(bridge,cueKey).equals(true),"Checked CUE row must share the native mixed popup");
            require(canOpen.invoke(bridge,cueKey).equals(true) && canOpen.invoke(bridge,anotherKey).equals(false)
                && resolutions[0]==1,"Rows must share the menu eligibility check and ignore unchecked keys");
            open.invoke(bridge,anotherKey,cueAnchor);
            require(expanded.invoke(popup).equals(false) && getAnchor.invoke(anchorSlot)==oldAnchor,
                "Right-click outside the checked selection must not open the mixed popup");
            open.invoke(bridge,cueKey,cueAnchor);
            require(expanded.invoke(popup).equals(true) && getAnchor.invoke(anchorSlot)==cueAnchor,
                "CUE right-click must open the host popup at the CUE row's anchor");
            popupType.getMethod("dismiss").invoke(popup);
            require(resolutions[0]==2,"A checked right-click must revalidate the current tracks");
            write.invoke(state,Set.of(cueKey,anotherKey));
            require(canOpen.invoke(bridge,anotherKey).equals(true) && canOpen.invoke(bridge,cueKey).equals(true)
                && resolutions[0]==3,"Selection changes must invalidate the shared preview");
            open.invoke(bridge,cueKey,oldAnchor);
            require(expanded.invoke(popup).equals(true) && getAnchor.invoke(anchorSlot)==oldAnchor,
                "CUE-only selection must open the shared native SaltUI popup at the clicked row");
            popupType.getMethod("dismiss").invoke(popup);
            write.invoke(state,Set.of());
            require(canOpen.invoke(bridge,cueKey).equals(false) && resolutions[0]==4,
                "Rows with no selection must not resolve all selected tracks");
            write.invoke(state,Set.of(cueKey,normalKey));
            require(canOpen.invoke(bridge,cueKey).equals(true),"A new mixed selection must be active");
            route.set(selection,null);
            open.invoke(bridge,cueKey,oldAnchor);
            require(expanded.invoke(popup).equals(false),"Stopping the hook must reject an old row request");
        } finally {
            route.set(selection,prior);
        }
        System.out.println("PASS checked rows share menu eligibility and revalidate the selection on right-click");
        System.out.println("PASS checked CUE row routes both pure and mixed selections into the host PopupState and pointer anchor slot");
    }

    static void verifyShiftSelection(Object page,Object state,Object selection,List<?> visible,Method trackId,List<?> nativeKeys)
        throws Exception {
        Method getRange=page.getClass().getDeclaredMethod("getRangeSelection");
        getRange.setAccessible(true);
        Object range=getRange.invoke(page);
        require(range!=null,"The native range action must resolve independently of the playback handlers");
        Method press=range.getClass().getMethod("press",Object.class,String.class,boolean.class);
        Method write=(Method)field(selection,"setSelectedKeys"), read=(Method)field(selection,"selectedKeys");
        Method anchor=(Method)field(range,"writeAnchor"), nativeRange=(Method)field(range,"selectRange");
        Object mode=field(range,"multiple");
        List<String> ids=new ArrayList<>();
        for (Object item:visible) ids.add((String)trackId.invoke(item));
        List<String> cues=ids.stream().filter(id->id.startsWith("spw.cue.support:songs:")).toList();
        String first=cues.getFirst(), last=cues.getLast();
        write.invoke(state,Set.of());
        Object rows=((Map<?,?>)field(range,"lists")).get(state);
        Method index=rows.getClass().getMethod("indexOf",Object.class);
        for(String start:cues) {
            String end=start.equals(first)?last:first;
            write.invoke(state,Set.of());
            require(!cuePointer(range,press,state,start,false,true),"An ordinary CUE press must still reach playback");
            require(read.invoke(state).equals(Set.of()),"An ordinary click must not check the CUE row");
            require(!cuePointer(range,press,state,end,true,false),"Shift+right-click must leave the menu accessible");
            require(cuePointer(range,press,state,end,true,true),"Shift+click must consume the down event before playback");
            require(read.invoke(state).equals(new HashSet<>(ids.subList(ids.indexOf(first),ids.indexOf(last)+1))),
                "Shift must cover all tracks between endpoints in the displayed order");
        }
        if (ids.size()>2) {
            String normal=ids.stream().filter(id->!cues.contains(id)).findFirst().orElseThrow();
            for(String cue:cues) {
                Set<?> expected=new HashSet<>(ids.subList(Math.min(ids.indexOf(normal),ids.indexOf(cue)),
                    Math.max(ids.indexOf(normal),ids.indexOf(cue))+1));
                write.invoke(state,Set.of(normal));
                anchor.invoke(state,index.invoke(rows,normal));
                press.invoke(range,state,cue,true);
                require(read.invoke(state).equals(expected),"Ordinary to CUE selection lost rows or included headings: "+ids+" expected="+expected+" actual="+read.invoke(state));
                write.invoke(state,Set.of());
                press.invoke(range,state,cue,false);
                nativeRange.invoke(null,normal,nativeKeys,state,mode);
                require(read.invoke(state).equals(expected),"CUE to ordinary must share the host pointer anchor");
            }
        }
        if (ids.size()==3) {
            String middle=ids.stream().filter(id->!cues.contains(id)).findFirst().orElseThrow();
            var entries=(List<?>)field(rows,"entries");
            Object a=entries.get((int)index.invoke(rows,first)), b=entries.get((int)index.invoke(rows,last));
            Object ordinary=entries.get((int)index.invoke(rows,middle));
            Class<?> eligible=(Class<?>)field(rows,"selectable");
            var header=entries.stream().filter(x->!eligible.isInstance(x)).findFirst().orElseThrow();
            var ctor=rows.getClass().getConstructor(List.class,Method.class,Class.class);
            Object reordered=ctor.newInstance(List.of(header,b,ordinary,header,a),field(rows,"key"),field(rows,"selectable"));
            Object filtered=ctor.newInstance(List.of(header,ordinary,a),field(rows,"key"),field(rows,"selectable"));
            Method hinted=rows.getClass().getMethod("indexOf",Object.class,int.class);
            require(hinted.invoke(reordered,first,4).equals(4) && hinted.invoke(reordered,first,1).equals(4)
                && hinted.invoke(reordered,first,0).equals(4) && hinted.invoke(reordered,middle,50000).equals(2)
                && hinted.invoke(filtered,last,1)==null,"A stale row position must fall back to the live selectable key");
            var update=range.getClass().getMethod("update",Object.class,rows.getClass());
            write.invoke(state,Set.of());
            press.invoke(range,state,first,false);
            update.invoke(range,state,reordered);
            Method hintedPress=range.getClass().getMethod("press",Object.class,String.class,boolean.class,int.class);
            require(hintedPress.invoke(range,state,last,true,4).equals(true),"A stale position must still consume Shift");
            require(read.invoke(state).equals(new HashSet<>(ids)),"Shift must follow the anchor after reorder and skip headings");
            write.invoke(state,Set.of());
            update.invoke(range,state,filtered);
            press.invoke(range,state,first,true);
            require(read.invoke(state).equals(Set.of(first)),"Filtering out the anchor must not select a replacement row");
            update.invoke(range,state,rows);
        }
        write.invoke(state,Set.of());
        anchor.invoke(state,9999);
        press.invoke(range,state,first,true);
        require(read.invoke(state).equals(Set.of(first)),"A stale anchor must select only the clicked row");
        write.invoke(state,Set.of());
    }

    // Drive the initial-pass mouse callback with actual Compose events, including the
    // consumed flag used by both the checkbox and song body to reject a selection click.
    static boolean cuePointer(Object range,Method press,Object state,String key,boolean shift,boolean primary)
        throws Exception {
        String pkg="androidx.compose.ui.input.pointer.";
        Class<?> change=type(pkg+"PointerInputChange"), event=type(pkg+"PointerEvent");
        Object types=type(pkg+"PointerType").getField("Companion").get(null);
        int mouse=(int)Arrays.stream(types.getClass().getMethods()).filter(m->m.getName().startsWith("getMouse-"))
            .findFirst().orElseThrow().invoke(types);
        Constructor<?> init=change.getDeclaredConstructor(long.class,long.class,long.class,boolean.class,
            long.class,long.class,boolean.class,boolean.class,int.class,long.class);
        init.setAccessible(true);
        Object down=init.newInstance(1L,1L,0L,true,0L,0L,false,false,mouse,0L);
        Constructor<?> create=event.getDeclaredConstructor(List.class,int.class,int.class,int.class,Object.class,type(pkg+"PointerButton"));
        create.setAccessible(true);
        Class<?> masks=type(pkg+"PointerEvent_skikoKt");
        Object buttons=masks.getMethod("PointerButtons",boolean.class,boolean.class,boolean.class,boolean.class,boolean.class)
            .invoke(null,primary,!primary,false,false,false);
        Method isShift=Arrays.stream(masks.getMethods()).filter(m->m.getName().startsWith("isShiftPressed-")).findFirst().orElseThrow();
        int shiftMask=1;
        while(shiftMask!=0 && !(boolean)isShift.invoke(null,shiftMask))shiftMask<<=1;
        Object input=create.newInstance(List.of(down),buttons,shift?shiftMask:0,1,null,null);
        Method listener=Arrays.stream(type("spw.cue.NativeSongCueKt").getDeclaredMethods())
            .filter(m->m.getName().startsWith("cueSongListFocus") && m.getParameterCount()==5 && m.getParameterTypes()[4]==event)
            .findFirst().orElseThrow();
        listener.setAccessible(true);
        listener.invoke(null,function("kotlin.jvm.functions.Function0",true),null,
            callback("kotlin.jvm.functions.Function1",a->press.invoke(range,state,key,a[0])),
            function(pkg+"AwaitPointerEventScope",null),input);
        return (boolean)change.getMethod("isConsumed").invoke(down);
    }

    static void verifyCtrlAWithHiddenWhole(Object catalog,Object target,Object page,Object source,Object normal,Object selection,Path folder)
        throws Exception {
        Class<?> stateType=((Method)field(selection,"scrollState")).getReturnType();
        Class<?> lazy=type("androidx.compose.foundation.lazy.LazyListState");
        Object state=stateType.getConstructor(lazy).newInstance(lazy.getConstructor(int.class,int.class).newInstance(0,0));
        Method setter=(Method)field(selection,"groupSetter");
        Object selector=setter.getDeclaringClass().getConstructor(stateType).newInstance(state);
        Constructor<?> songState=(Constructor<?>)field(target,"songState");
        Object sort=songState.getParameterTypes()[3].getEnumConstants()[0];
        Method filter=target.getClass().getMethod("filterTracks",List.class,Object.class,boolean.class,String.class);
        Method groupEntities=target.getClass().getMethod("groupEntities",Object.class);
        Method project=page.getClass().getMethod("projectArtistGroups",List.class,boolean.class,Set.class);
        Object hooks=hookRegistrar(Files.createDirectory(folder.resolve("ctrl-a-hidden-whole-plugins")));
        Field ready=page.getClass().getDeclaredField("selectionReady");
        ready.setAccessible(true);
        boolean priorReady=ready.getBoolean(page);
        ready.setBoolean(page,true);
        try {
            Method builder=(Method)target.getClass().getMethod("getListBuilder").invoke(target);
            Class<?> scopeType=builder.getParameterTypes()[builder.getParameterCount()-1];
            Class<?> layoutOwner=(Class<?>)catalog.getClass().getMethod("owner",String.class)
                .invoke(catalog,"SelectableLazyColumn (SelectableLazyColumn.kt:");
            Method calls=catalog.getClass().getMethod("calls",Method.class);
            Method typeFor=catalog.getClass().getMethod("type",String.class);
            Set<Class<?>> scopeTypes=new HashSet<>();
            for(Method method:layoutOwner.getDeclaredMethods()){
                for(Object instruction:(List<?>)calls.invoke(catalog,method)){
                    InvokeInstruction invoke=(InvokeInstruction)instruction;
                    if(!invoke.name().equalsString("<init>") || !invoke.type().equalsString("()V"))continue;
                    Class<?> owner=(Class<?>)typeFor.invoke(catalog,invoke.owner().asInternalName());
                    if(scopeType.isAssignableFrom(owner))scopeTypes.add(owner);
                }
            }
            require(scopeTypes.size()==1,"SelectableLazyColumn must construct the real track row scope");
            Class<?> concreteScope=scopeTypes.iterator().next();
            Method nativeKeys=Arrays.stream(scopeType.getMethods()).filter(m->m.getParameterCount()==0 && m.getReturnType()==List.class)
                .findFirst().orElseThrow();
            Method pointerEligible=Arrays.stream(concreteScope.getDeclaredMethods()).filter(m->m.getReturnType()==boolean.class &&
                Arrays.equals(m.getParameterTypes(),new Class<?>[]{Object.class})).findFirst().orElseThrow();
            Method layout=((List<?>)catalog.getClass().getMethod("tracedMethods",String.class)
                .invoke(catalog,"SelectableLazyColumn (SelectableLazyColumn.kt:")).stream().map(Method.class::cast)
                .filter(m->m.getParameterTypes()[2]==stateType).findFirst().orElseThrow();
            Class<?> handlerType=layout.getParameterTypes()[9];
            Set<Class<?>> owners=new HashSet<>();
            for(Object instruction:(List<?>)catalog.getClass().getMethod("code",Method.class).invoke(catalog,layout)){
                if(!(instruction instanceof java.lang.classfile.instruction.FieldInstruction access) ||
                    access.opcode()!=java.lang.classfile.Opcode.GETSTATIC)continue;
                Class<?> owner=(Class<?>)typeFor.invoke(catalog,access.owner().asInternalName());
                if(handlerType.isAssignableFrom(owner))owners.add(owner);
            }
            require(owners.size()==1,"SelectableLazyColumn must point to the actual keyboard handler");
            Class<?> owner=owners.iterator().next();
            Object handler=Arrays.stream(owner.getFields()).filter(f->Modifier.isStatic(f.getModifiers()) && owner.isAssignableFrom(f.getType()))
                .findFirst().orElseThrow().get(null);
            Method dispatch=Arrays.stream(owner.getDeclaredMethods()).filter(m->Modifier.isStatic(m.getModifiers()) &&
                m.getReturnType()==boolean.class && m.getParameterCount()==6 &&
                m.getParameterTypes()[1]==List.class && m.getParameterTypes()[2]==stateType).findFirst().orElseThrow();
            Class<?>[] parameters=dispatch.getParameterTypes();
            Object actions=Arrays.stream(owner.getMethods()).filter(m->m.getReturnType()==parameters[4] && m.getParameterCount()==0)
                .findFirst().orElseThrow().invoke(handler);
            Object keyMap=Arrays.stream(owner.getMethods()).filter(m->m.getReturnType()==parameters[5] && m.getParameterCount()==0)
                .findFirst().orElseThrow().invoke(handler);
            Method keyFactory=type("androidx.compose.ui.input.key.KeyEvent_desktopKt").getMethod("toComposeEvent",java.awt.event.KeyEvent.class);
            Object event=keyFactory.invoke(null,new java.awt.event.KeyEvent(new java.awt.Component(){},
                java.awt.event.KeyEvent.KEY_PRESSED,1L,java.awt.event.InputEvent.CTRL_DOWN_MASK,
                java.awt.event.KeyEvent.VK_A,'a'));
            Object mode=Arrays.stream(parameters[3].getEnumConstants()).filter(v->((Enum<?>)v).name().equals("Multiple"))
                .findFirst().orElseThrow();
            Class<?> frameType=type("com.xuncorp.voxzen.workshop.hooks.WorkshopMethodFrame");
            Constructor<?> frame=frameType.getConstructors()[0];
            MethodHandle original=MethodHandles.privateLookupIn(builder.getDeclaringClass(),MethodHandles.lookup()).unreflect(builder);
            Object site=frame.getParameterTypes()[1].getConstructor(int.class,Method.class,MethodHandle.class)
                .newInstance(42,builder,original);
            Method keys=selection.getClass().getMethod("keys",Object.class);
            Method selectedTracks=(Method)field(selection,"selectedTracks");
            Method trackId=type("com.xuncorp.voxzen.data.entity.Track").getMethod("getId");
            for (List<?> sources:List.of(List.of(source),List.of(source,normal))) {
                Object filtered=filter.invoke(target,sources,sort,false,"");
                Object rows=field(project.invoke(page,groupEntities.invoke(target,filtered),true,Set.of()),"groups");
                Set<?> cueKeys=(Set<?>)field(rows,"cueKeys");
                List<?> visible=displayed(target,rows);
                require(cueKeys.size()==2 && visible.size()==sources.size()+1,"Hidden whole audio must leave both CUE rows visible");
                setter.invoke(selector,field(rows,"selectableGroups"));
                Object scope=concreteScope.getConstructor().newInstance();
                Class<?>[] builderTypes=builder.getParameterTypes();
                Object[] args=new Object[builderTypes.length];
                for(int i=0;i<args.length;i++){
                    if(builderTypes[i]==long.class)args[i]=0L;
                    if(builderTypes[i]==int.class)args[i]=0;
                    if(builderTypes[i]==boolean.class)args[i]=false;
                }
                args[0]=rows;
                if(selector!=null) attachSongSelector(builder,args,selector);
                args[args.length-1]=scope;
                Object call=frame.newInstance(hooks,site,null,args);
                page.getClass().getMethod("beforeList",type("com.xuncorp.spw.workshop.api.hook.MethodHookParam")).invoke(page,call);
                verifyShiftSelection(page,state,selection,visible,trackId,(List<?>)nativeKeys.invoke(scope));
                Object handled=dispatch.invoke(null,event,nativeKeys.invoke(scope),state,mode,actions,keyMap);
                require(handled.equals(true),"Ctrl+A must run through the host's actual keyboard dispatcher");
                var expectedKeys=new HashSet<Object>();
                for(Object track:visible)expectedKeys.add(trackId.invoke(track));
                require(keys.invoke(selection,state).equals(expectedKeys),"Ctrl+A must check all visible CUE and regular songs");
                require(selectedTracks.invoke(selector).equals(new HashSet<>(visible)),
                    "The checked keys and native menu must refer to the same track objects");
                for(Object key:cueKeys)require(pointerEligible.invoke(scope,key).equals(false),
                    "CUE rows must retain the plugin's own pointer handling");
                Object visibility=type("spw.cue.SongVisibility").getConstructor(Path.class)
                    .newInstance(folder.resolve("ctrl-a-hidden-whole").resolve("selection-"+sources.size()).resolve("song-visibility.txt"));
                Method selectedEntries=type("spw.cue.CueRemoval").getDeclaredMethod("selectedEntries",Map.class,Set.class,visibility.getClass());
                selectedEntries.setAccessible(true);
                Set<?> removed=(Set<?>)selectedEntries.invoke(null,field(rows,"selectionEntries"),keys.invoke(selection,state),visibility);
                require(removed.size()==2,"Batch removal must receive both CUE entries selected by Ctrl+A");
                Method remove=page.getClass().getDeclaredMethod("removeSelectedEntries",visibility.getClass(),Set.class);
                remove.setAccessible(true);
                remove.invoke(page,visibility,removed);
                expectedKeys.removeAll(cueKeys);
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
                while (!keys.invoke(selection,state).equals(expectedKeys) && System.nanoTime()<deadline) Thread.sleep(10);
                require(keys.invoke(selection,state).equals(expectedKeys),
                    "Removing checked CUE rows must uncheck them before a list refresh and preserve other selected songs");
            }
        } finally {
            ready.setBoolean(page,priorReady);
        }
        System.out.println("PASS native Shift ranges in both directions, mixed endpoints, stale anchor and Compose mouse consumption");
        System.out.println("PASS the real row scope feeds Ctrl+A and batch removal for CUE-only and mixed lists while preserving pointer behavior");
    }

    public static final class ToolbarSink {
        public static final ToolbarSink INSTANCE=new ToolbarSink();
        final List<Long> seeks=new ArrayList<>();
        final List<Object> items=new ArrayList<>();
        int changes;
        public void changePlaybackMode(Enum<?> mode) { require(Set.of("Random","Circle").contains(mode.name()),"Toolbar mode"); changes++; }
        public void setPlaybackQueue(List<?> queue,int index) { throw new AssertionError("Removed image leaked into queue"); }
        public void single(Object item) { items.add(item); }
        public void seek(long ms) { seeks.add(ms); }
        public void noop() {}
    }

    static void verifyRemovedToolbar(Object hooks,Object page,Object target,Object store,Object groups,
                                     List<Object> keys, Object secondDisc) throws Exception {
        Field binding=target.getClass().getDeclaredField("playback");
        binding.setAccessible(true);
        Object old=binding.get(target);
        Constructor<?> create=Arrays.stream(old.getClass().getDeclaredConstructors())
            .filter(c->c.getParameterCount()==6).findFirst().orElseThrow();
        create.setAccessible(true);
        Class<?> sink=ToolbarSink.class;
        Object playback=create.newInstance(field(old,"converter"),sink.getField("INSTANCE"),
            sink.getMethod("single",Object.class),sink.getMethod("noop"),sink.getMethod("seek",long.class),sink.getMethod("noop"));
        List<?> starts=(List<?>)target.getClass().getMethod("orderedStartCallbacks").invoke(target);
        Method start=starts.stream().map(Method.class::cast).filter(method->method.getParameterCount()==2)
            .findFirst().orElseThrow();
        Class<?> mode=start.getParameterTypes()[1];
        Object random=Arrays.stream(mode.getEnumConstants()).filter(v->((Enum<?>)v).name().equals("Random")).findFirst().orElseThrow();
        type("com.xuncorp.voxzen.service.PlaybackController").getMethod("changePlaybackMode",mode);
        Class<?> frameType=type("com.xuncorp.voxzen.workshop.hooks.WorkshopMethodFrame");
        Constructor<?> frame=frameType.getConstructors()[0];
        MethodHandle original=MethodHandles.privateLookupIn(start.getDeclaringClass(),MethodHandles.lookup()).unreflect(start);
        Object site=frame.getParameterTypes()[1].getConstructor(int.class,Method.class,MethodHandle.class).newInstance(43,start,original);
        Method before=page.getClass().getDeclaredMethod("beforeOrderedStart",type("com.xuncorp.spw.workshop.api.hook.MethodHookParam"));
        before.setAccessible(true);
        Object order=singleton("spw.cue.CueSongOrder");
        var out=ToolbarSink.INSTANCE;
        Object expected=((Method)field(old,"converter")).invoke(null,secondDisc);
        try {
            binding.set(target,playback);
            store.getClass().getMethod("remove",Set.class).invoke(store,Set.copyOf(keys.subList(0,2)));
            try (AutoCloseable ticket=(AutoCloseable)store.getClass().getMethod("reserveRemoval",Set.class)
                    .invoke(store,Set.of(keys.get(2)))) {
                for(Object input:List.of(groups,field(groups,"renderingGroups"))) {
                    Object call=frame.newInstance(hooks,site,null,new Object[]{input,random});
                    before.invoke(page,call);
                    require(Boolean.TRUE.equals(frameType.getMethod("isOriginalSkipped").invoke(call)),
                        "Physical shuffle must not override the retained Songs projection");
                }
                require(out.changes==2 && out.seeks.equals(List.of(10000L,10000L)) &&
                    out.items.size()==2,"Only CD2 track 04 should play after removal");
                for (Method property:expected.getClass().getDeclaredMethods()) {
                    if (property.getParameterCount()!=0 || property.getReturnType()!=String.class ||
                        Modifier.isStatic(property.getModifiers()) || property.getName().equals("toString")) continue;
                    for (Object actual:out.items) require(Objects.equals(property.invoke(actual),property.invoke(expected)),
                        "Wrong CD2 media property: "+property.getName());
                }
                Object circle=Arrays.stream(mode.getEnumConstants()).filter(v->((Enum<?>)v).name().equals("Circle")).findFirst().orElseThrow();
                Object ordered=frame.newInstance(hooks,site,null,new Object[]{groups,circle});
                before.invoke(page,ordered);
                require(Boolean.TRUE.equals(frameType.getMethod("isOriginalSkipped").invoke(ordered)) &&
                    out.changes==3 && out.items.size()==3 && out.seeks.size()==3 &&
                    out.seeks.getLast()==0L,
                    "Retained list loop must skip CD1, preserve partially removed CD2 and omit CD1 from the physical queue");
                for (Method property:expected.getClass().getDeclaredMethods()) {
                    if (property.getParameterCount()==0 && property.getReturnType()==String.class &&
                        !Modifier.isStatic(property.getModifiers()) && !property.getName().equals("toString"))
                        require(Objects.equals(property.invoke(out.items.getLast()),property.invoke(expected)),
                            "List loop selected the wrong physical source: "+property.getName());
                }
                System.out.println("PASS retained list loop skips removed images and keeps a partially removed sibling");
                store.getClass().getMethod("remove",Set.class).invoke(store,Set.copyOf(keys));
                Object none=frame.newInstance(hooks,site,null,new Object[]{groups,circle});
                before.invoke(page,none);
                require(Boolean.TRUE.equals(frameType.getMethod("isOriginalSkipped").invoke(none)) &&
                    out.changes==3 && out.seeks.size()==3 && out.items.size()==3,
                    "An exhausted list must not fall through to physical list loop");
                System.out.println("PASS retained list loop suppresses native fallback when both discs are removed");
            }
            Method click=starts.stream().map(Method.class::cast).filter(method->method.getParameterCount()==3)
                .findFirst().orElseThrow();
            MethodHandle clickMethod=MethodHandles.privateLookupIn(click.getDeclaringClass(),MethodHandles.lookup()).unreflect(click);
            Object clickSite=frame.getParameterTypes()[1].getConstructor(int.class,Method.class,MethodHandle.class)
                .newInstance(44,click,clickMethod);
            for (boolean nativeFlag:List.of(true,false)) {
                Object blocked=frame.newInstance(hooks,clickSite,null,new Object[]{groups,secondDisc,nativeFlag});
                before.invoke(page,blocked);
                require(Boolean.TRUE.equals(frameType.getMethod("isOriginalSkipped").invoke(blocked)) &&
                    out.seeks.size()==3 && out.items.size()==3,"Exhausted whole row delegated to native playback");
            }
            System.out.println("PASS stale whole row clicks cannot restart either native or plugin playback");
            Object empty=frame.newInstance(hooks,site,null,new Object[]{groups,random});
            before.invoke(page,empty);
            require(Boolean.TRUE.equals(frameType.getMethod("isOriginalSkipped").invoke(empty)) &&
                out.changes==3 && out.seeks.size()==3 && out.items.size()==3,"No raw fallback with zero candidates");
        } finally {
            binding.set(target,old);
            order.getClass().getMethod("clear").invoke(order);
            store.getClass().getMethod("restoreRemoved",Set.class).invoke(store,Set.copyOf(keys));
        }
        System.out.println("PASS actual Songs Random toolbar excludes removed segments, pending writes and exhausted physical sources");
    }

    public static final class SongsSink {
        public static final SongsSink INSTANCE = new SongsSink();
        final List<Integer> starts = new ArrayList<>();
        Object firstClick;
        List<?> lastInput;
        final List<Long> positions = new ArrayList<>();
        public void setPlaybackQueue(List<?> items,int index) {
            require(items.size()==2 && items.stream().allMatch(it->it.getClass().getSimpleName().equals("PiscesMediaItem")),
                "A mixed queue must contain both physical media items");
            if(starts.isEmpty()) {
                require(lastInput!=items,"Never give ownership of a cached list to the player");
                if(firstClick!=null) require(firstClick==items.get(0),"Repeated clicks rebuilt immutable media");
                firstClick=items.get(0);
                lastInput=items;
            }
            starts.add(index);
        }
        public void single(Object item) { throw new AssertionError("Lost the other source"); }
        public void seek(long position) { positions.add(position); }
        public void noop() {}
    }

    // Use the real host frame, track conversion and click handler. Only the native player is a sink.
    static void verifyMixedFlacShuffle(Object hooks,Object page,Object target,Object projection,Object flac) throws Exception {
        Field binding=target.getClass().getDeclaredField("playback");
        binding.setAccessible(true);
        Object old=binding.get(target);
        Constructor<?> create=Arrays.stream(old.getClass().getDeclaredConstructors())
            .filter(c->c.getParameterCount()==6).findFirst().orElseThrow();
        create.setAccessible(true);
        var sink=SongsSink.class;
        Object playback=create.newInstance(field(old,"converter"),sink.getField("INSTANCE"),
            sink.getMethod("single",Object.class),sink.getMethod("noop"),sink.getMethod("seek",long.class),sink.getMethod("noop"));
        var lazy=playback.getClass().getDeclaredField("queue$delegate");
        lazy.setAccessible(true);
        lazy.set(playback,java.lang.reflect.Proxy.newProxyInstance(loader,new Class<?>[]{lazy.getType()},(proxy,m,a)->null));
        Object order=singleton("spw.cue.CueSongOrder");
        List<?> starts=(List<?>)target.getClass().getMethod("orderedStartCallbacks").invoke(target);
        Method start=starts.stream().map(Method.class::cast).filter(method->method.getParameterCount()==3)
            .findFirst().orElseThrow();
        Class<?> frameType=type("com.xuncorp.voxzen.workshop.hooks.WorkshopMethodFrame");
        Constructor<?> frame=frameType.getConstructors()[0];
        MethodHandle original=MethodHandles.privateLookupIn(start.getDeclaringClass(),MethodHandles.lookup()).unreflect(start);
        Object site=frame.getParameterTypes()[1].getConstructor(int.class,Method.class,MethodHandle.class).newInstance(1,start,original);
        Method before=page.getClass().getDeclaredMethod("beforeOrderedStart",type("com.xuncorp.spw.workshop.api.hook.MethodHookParam"));
        before.setAccessible(true);
        Class<?> f0=type("kotlin.jvm.functions.Function0");
        Object stop=callback(f0.getName(),a->{throw new AssertionError("Unexpected stop");});
        Method step=order.getClass().getMethod("step",String.class,String.class,Path.class,int.class,Set.class,f0);
        try {
            binding.set(target,playback);
            SongsSink.INSTANCE.firstClick=null;
            SongsSink.INSTANCE.lastInput=null;
            for (Object groups:List.of(projection,field(projection,"renderingGroups"))) {
                SongsSink.INSTANCE.starts.clear();
                SongsSink.INSTANCE.positions.clear();
                Object call=frame.newInstance(hooks,site,null,trackClick(start,groups,flac,false));
                before.invoke(page,call);
                require(Boolean.TRUE.equals(frameType.getMethod("isOriginalSkipped").invoke(call)),
                    "The physical-only list must not replace the mixed Songs queue when a FLAC is clicked");
                for (var mode:List.of("Random","Circle")) {
                    for (var id:List.of("normal","source")) {
                        require(Boolean.TRUE.equals(step.invoke(order,mode,id,null,1,Set.of(),stop)),
                            "Both FLAC and CUE must keep the Songs cursor in "+mode);
                    }
                }
                require(SongsSink.INSTANCE.starts.equals(List.of(0,1,0,1,0)) &&
                    SongsSink.INSTANCE.positions.equals(List.of(0L,10000L,0L,10000L,0L)),
                    "FLAC and the second CUE segment must be mutually reachable in both modes");
            }
        } finally {
            binding.set(target,old);
            SongsSink.INSTANCE.firstClick=null;
            SongsSink.INSTANCE.lastInput=null;
            order.getClass().getMethod("clear").invoke(order);
        }
        System.out.println("PASS mixed FLAC and CUE through real Songs click frames, shuffle and list loop");
        System.out.println("PASS repeated Songs clicks reuse immutable media and give the player independent lists");
    }

    static void verifyBookletReturn(Object page,Object songs,List<?> rows,Object cue) throws Exception {
        Object mount=field(page,"mount");
        Class<?> flow=type("kotlinx.coroutines.flow.MutableStateFlow");
        Method get=flow.getMethod("getValue"), set=flow.getMethod("setValue",Object.class);
        Object prior=get.invoke(mount);
        var activation=prior.getClass().getDeclaredConstructor(boolean.class,long.class);
        activation.setAccessible(true);
        Field book=page.getClass().getDeclaredField("bookletSongs");
        book.setAccessible(true);
        Object previous=book.get(page);
        Class<?> order=type("spw.cue.CueSongOrder");
        Object instance=order.getField("INSTANCE").get(null);
        try {
            set.invoke(mount,activation.newInstance(true,1L));book.set(page,songs);
            long frame=(Long)cue.getClass().getMethod("getStartFrame").invoke(cue);
            page.getClass().getMethod("resumeBookletLibrary",String.class,Long.class).invoke(page,"source",frame);
            Object cursor=order.getMethod("current",String.class,String.class,Path.class).invoke(instance,"Circle","source",null);
            require(cursor!=null && field(cursor,"rows")==rows && field(cursor,"index").equals(2),
                "Returning to Songs must retain the current CUE segment in the unfiltered mixed library order");
            var ids=(List<?>)page.getClass().getMethod("bookletLibraryIds").invoke(page);
            require(ids.equals(List.of("source","normal")),"Global physical queue must contain both sources once");
            System.out.println("PASS booklet return anchors the current logical track in the mixed Songs order");
        } finally {
            order.getMethod("clear").invoke(instance);book.set(page,previous);set.invoke(mount,prior);
        }
    }

    static void retainedSongsOrder(Object hooks,Object page,Constructor<?> group,Object artistProjection,List<?> tracks,Object ordinary)
        throws Exception {
        Object plan=((List<?>)field(artistProjection,"entries")).getFirst();
        Map<String,Object> byKey=new HashMap<>();
        for (Object row:(List<?>)field(plan,"rows")) {
            if (!row.getClass().getSimpleName().equals("Cue")) continue;
            Object song=field(row,"song");
            byKey.put((String)field(song,"key"),song);
        }
        Object target=field(page,"target");
        Object nativeState=target.getClass().getMethod("filterTracks",List.class,Object.class,boolean.class,String.class)
            .invoke(target,List.of(ordinary),((Constructor<?>)field(target,"songState"))
                .getParameterTypes()[3].getEnumConstants()[0],false,"");
        List<?> nativeGroups=(List<?>)target.getClass().getMethod("groupEntities",Object.class).invoke(target,nativeState);
        Object groupKey=((Field)field(target,"groupKey")).get(nativeGroups.getFirst());
        List<?> sorted=List.of(group.newInstance(groupKey,List.of(tracks.get(0),ordinary,tracks.get(1))));
        Method remap=page.getClass().getDeclaredMethod("remapGroups",List.class,Map.class,boolean.class);
        remap.setAccessible(true);
        Object songs=remap.invoke(page,sorted,byKey,false);
        List<?> playbackRows=(List<?>)field(songs,"playbackRows");
        Object firstCue=field(playbackRows.get(0),"cue"), secondCue=field(playbackRows.get(2),"cue");
        verifyBookletReturn(page,songs,playbackRows,secondCue);
        Object flac=track(Path.of("independent.flac").toAbsolutePath(),"normal");
        Object mixed=remap.invoke(page,List.of(group.newInstance(groupKey,List.of(flac,tracks.get(1)))),byKey,false);
        verifyMixedFlacShuffle(hooks,page,target,mixed,flac);
        Method locate=songs.getClass().getMethod("locateKey",String.class,type("spw.cue.CueTrack"));
        locate.setAccessible(true);
        String firstKey=(String)locate.invoke(songs,"source",firstCue), secondKey=(String)locate.invoke(songs,"source",secondCue);
        require(firstKey!=null && secondKey!=null && !firstKey.equals(secondKey),
            "Each CUE segment must have its own locate key");
        require(locate.invoke(songs,"normal",null)==null && locate.invoke(songs,"source",null)==null,
            "Ordinary tracks use the native path and a hidden whole source has no locate target");
        List<?> withWhole=List.of(group.newInstance(groupKey,List.of(ordinary,tracks.get(1),
            sourceOf(playbackRows.get(0)),tracks.get(0))));
        Object visibleWhole=remap.invoke(page,withWhole,byKey,false);
        require(locate.invoke(visibleWhole,"source",null).equals("source") &&
            locate.invoke(visibleWhole,"source",secondCue).equals(secondKey),
            "Reordering must preserve the distinct whole-audio and segment keys");
        Object reordered=remap.invoke(page,List.of(group.newInstance(groupKey,List.of(tracks.get(1),ordinary,tracks.get(0)))),
            byKey,false);
        Object splitGroups=remap.invoke(page,List.of(group.newInstance(groupKey,List.of(ordinary,tracks.get(1))),
            group.newInstance(groupKey,List.of(tracks.get(0)))),byKey,false);
        for(Object view:List.of(songs,reordered,visibleWhole,splitGroups)) {
            List<?> order=(List<?>)field(view,"playbackRows");
            int pos=0;
            for(Object batch:(List<?>)field(view,"entries"))for(Object row:(List<?>)field(batch,"rows")){
                if(row.getClass().getSimpleName().equals("Cue")){
                    require(field(row,"playbackIndex").equals(pos) &&
                        field(order.get(pos),"cue")==field(field(row,"song"),"track"),
                        "CUE click must use the matching logical row without counting group headings");
                }
                pos++;
            }
            require(pos==order.size(),"Row positions must cover the logical playback order");
        }
        System.out.println("PASS CUE click positions follow mixed rows across headings, visible whole files and reordering");
        verifyLocateLayouts(hooks,target,page,songs,reordered,visibleWhole,firstKey,secondKey);
        retainProjectionAcrossRefresh(hooks,page,group,songs,sourceOf(playbackRows.get(0)),ordinary);
        Object rendered=field(songs,"renderingGroups");
        // Emulate the host retaining an earlier row callback after the list has been rebuilt.
        remap.invoke(page,sorted,byKey,false);
        Method resolve=page.getClass().getDeclaredMethod("orderedStartGroups",Object.class);
        resolve.setAccessible(true);
        require(resolve.invoke(page,rendered)==songs && resolve.invoke(page,songs)==songs,
            "Row and toolbar callbacks must retain the displayed Songs projection");
        require(resolve.invoke(page,field(artistProjection,"renderingGroups"))==null,
            "Artist callbacks must not activate the main Songs order");

        Object order=singleton("spw.cue.CueSongOrder");
        Class<?> f0=type("kotlin.jvm.functions.Function0"), f3=type("kotlin.jvm.functions.Function3");
        Method step=order.getClass().getMethod("step",String.class,String.class,Path.class,int.class,Set.class,f0);
        Object stop=callback(f0.getName(),a->{throw new AssertionError("The list has a next row");});
        List<String> played=new ArrayList<>();
        try {
            order.getClass().getMethod("start",List.class,int.class,f0,boolean.class,boolean.class,f3)
                .invoke(order,field(songs,"playbackRows"),0,function(f0.getName(),true),true,true,
                    callback(f3.getName(),a->{
                        Object cue=field(a[0],"cue");
                        played.add(cue==null?(String)field(field(a[0],"source"),"id"):(String)field(cue,"title"));
                        return type("kotlin.Unit").getField("INSTANCE").get(null);
                    }));
            require(Boolean.TRUE.equals(step.invoke(order,"CircleEnd","source",null,1,Set.of(),stop)) &&
                Boolean.TRUE.equals(step.invoke(order,"CircleEnd","normal",null,1,Set.of(),stop)),
                "Songs playback must consume both native Next requests");
            require(played.equals(List.of("First","normal","Second")),
                "Projected Songs order must play the ordinary song between two CUE rows from the same source");
        } finally {
            order.getClass().getMethod("clear").invoke(order);
        }
        System.out.println("PASS retained Songs callback advances through the displayed mixed order");
    }

    static Object sourceOf(Object row) throws Exception { return field(field(row,"source"),"entity"); }

    static void retainProjectionAcrossRefresh(Object hooks,Object page,Constructor<?> group,Object projected,Object source,Object ordinary)
        throws Exception {
        Object target=field(page,"target");
        List<Object> entities=List.of(source,ordinary);
        Constructor<?> nativeState=(Constructor<?>)field(target,"songState");
        Object sort=nativeState.getParameterTypes()[3].getEnumConstants()[0];
        Method projection=target.getClass().getMethod("projection",Object.class,List.class,int.class);
        Object original=target.getClass().getMethod("filterTracks",List.class,Object.class,boolean.class,String.class)
            .invoke(target,entities,sort,false,"");
        List<?> rawGroups=List.of(group.newInstance("A",entities));
        Object refreshed=projection.invoke(target,original,rawGroups,2);
        Object published=projection.invoke(target,original,projected,3);
        Class<?> pageType=page.getClass();
        Constructor<?> inputType=type(pageType.getName()+"$FilterInput").getDeclaredConstructors()[0];
        inputType.setAccessible(true);
        Object oldInput=inputType.newInstance(entities,original,sort,false,"");
        Object newInput=inputType.newInstance(entities,refreshed,sort,false,"");
        Class<?> mutableFlow=type("kotlinx.coroutines.flow.MutableStateFlow");
        Method set=mutableFlow.getMethod("setValue",Object.class), get=mutableFlow.getMethod("getValue");
        Object pageState=field(page,"pageState"), latest=field(page,"latestInput"), mount=field(page,"mount");
        Object priorMount=get.invoke(mount);
        Object flow=type("kotlinx.coroutines.flow.StateFlowKt").getMethod("MutableStateFlow",Object.class).invoke(null,refreshed);
        Constructor<?> activation=priorMount.getClass().getDeclaredConstructor(boolean.class,long.class);
        activation.setAccessible(true);
        Constructor<?> publication=type(pageType.getName()+"$Publication").getDeclaredConstructors()[0];
        publication.setAccessible(true);
        Field publishField=pageType.getDeclaredField("publication");
        publishField.setAccessible(true);
        Field diagnosing=pageType.getDeclaredField("diagnosing");
        diagnosing.setAccessible(true);
        boolean priorDiagnosing=diagnosing.getBoolean(page);
        Method draw=pageType.getDeclaredMethod("groupsForDrawing",Object.class);
        draw.setAccessible(true);
        try {
            set.invoke(pageState,flow);
            set.invoke(latest,newInput);
            set.invoke(mount,activation.newInstance(true,1L));
            publishField.set(page,publication.newInstance(flow,oldInput,false,Set.of(),0L,published));
            require(draw.invoke(page,rawGroups)==projected,"A host refresh must keep drawing the existing CUE projection");
            diagnosing.setBoolean(page,true);
            verifyListRows(hooks,target,page,rawGroups,3);
            Object replacement=track(Path.of("replacement.wav").toAbsolutePath(),"source");
            List<?> changed=List.of(replacement,ordinary);
            Object next=target.getClass().getMethod("filterTracks",List.class,Object.class,boolean.class,String.class)
                .invoke(target,changed,sort,false,"");
            set.invoke(latest,inputType.newInstance(changed,next,sort,false,""));
            Object pending=target.getClass().getMethod("groupEntities",Object.class).invoke(target,next);
            require(draw.invoke(page,pending)==pending,
                "A replacement WAV with the same host ID and row count must not borrow the old CUE rows");
            set.invoke(latest,newInput);
            publishField.set(page,publication.newInstance(flow,oldInput,false,Set.of(),-1L,published));
            require(draw.invoke(page,rawGroups)==rawGroups,"A previous CUE revision must never supply interim rows");
            publishField.set(page,publication.newInstance(flow,oldInput,false,Set.of(),0L,published));
            set.invoke(latest,inputType.newInstance(entities,refreshed,sort,false,"new search"));
            require(draw.invoke(page,rawGroups)==rawGroups,"New searches must render their own results");
            set.invoke(flow,published);
            Object equivalent=projection.invoke(target,original,new ArrayList<>((List<?>)target.getClass()
                .getMethod("groupEntities",Object.class).invoke(target,original)),2);
            require(equivalent!=original && equivalent.equals(original),"The host must produce an equivalent native value");
            require(afterNativeSongsFilter(hooks,target,page,entities,sort,"",equivalent)==published,
                "Equivalent results must reuse the projected state before the host can publish raw rows");
            require(afterNativeSongsFilter(hooks,target,page,entities,sort,"new search",equivalent)==equivalent,
                "A new query must be allowed to publish its own results");
            require(afterNativeSongsFilter(hooks,target,page,List.of(source),sort,"",equivalent)==equivalent,
                "A changed library must be allowed to publish its own results");
        } finally {
            diagnosing.setBoolean(page,priorDiagnosing);
            publishField.set(page,null);
            set.invoke(mount,priorMount);
            set.invoke(latest,(Object)null);
            set.invoke(pageState,(Object)null);
        }
        System.out.println("PASS Songs retains its projection during an equivalent host refresh");
    }

    static Object afterNativeSongsFilter(Object hooks,Object target,Object page,List<?> entities,Object sort,String query,
                                         Object nativeResult) throws Exception {
        Class<?> frameType=type("com.xuncorp.voxzen.workshop.hooks.WorkshopMethodFrame");
        Constructor<?> frame=frameType.getConstructors()[0];
        Method filter=(Method)target.getClass().getMethod("getFilter").invoke(target);
        MethodHandle filterHandle=MethodHandles.privateLookupIn(filter.getDeclaringClass(),MethodHandles.lookup()).unreflect(filter);
        Object site=frame.getParameterTypes()[1].getConstructor(int.class,Method.class,MethodHandle.class)
            .newInstance(3,filter,filterHandle);
        Object call=frame.newInstance(hooks,site,null,new Object[]{new ArrayList<>(entities),sort,false,query,null});
        Method complete=Arrays.stream(frameType.getMethods()).filter(m->m.getName().startsWith("complete$")).findFirst().orElseThrow();
        complete.invoke(call,nativeResult,null);
        page.getClass().getMethod("afterFilter",type("com.xuncorp.spw.workshop.api.hook.MethodHookParam")).invoke(page,call);
        return frameType.getMethod("getResult").invoke(call);
    }

    static Object measuredSongRow(int count,int index,String key,int offset,int size) throws Exception {
        Class<?> item=type("androidx.compose.foundation.lazy.LazyListItemInfo");
        Object visible=java.lang.reflect.Proxy.newProxyInstance(loader,new Class<?>[]{item},(p,m,a)->switch(m.getName()){
            case "getIndex" -> index;
            case "getKey" -> key;
            case "getOffset" -> offset;
            case "getSize" -> size;
            default -> throw new UnsupportedOperationException(m.getName());
        });
        Class<?> info=type("androidx.compose.foundation.lazy.LazyListLayoutInfo");
        return java.lang.reflect.Proxy.newProxyInstance(loader,new Class<?>[]{info},(p,m,a)->switch(m.getName()){
            case "getTotalItemsCount" -> count;
            case "getVisibleItemsInfo" -> List.of(visible);
            case "getViewportStartOffset" -> -80;
            case "getBeforeContentPadding" -> 80;
            case "getViewportEndOffset" -> 620;
            case "getAfterContentPadding" -> 20;
            default -> throw new UnsupportedOperationException(m.getName());
        });
    }

    static void verifyLocateLayouts(Object hooks,Object target,Object page,Object songs,Object reordered,Object withWhole,
                                    String firstKey,String secondKey) throws Exception {
        Class<?> infoType=type("androidx.compose.foundation.lazy.LazyListLayoutInfo");
        Object old=measuredSongRow(6,2,secondKey,90,48);
        Object shortLayout=measuredSongRow(5,2,secondKey,90,48);
        Object remeasured=measuredSongRow(6,2,secondKey,90,48);
        Method make=page.getClass().getDeclaredMethod("locateLayout",List.class,infoType);
        make.setAccessible(true);
        Field diagnosing=page.getClass().getDeclaredField("diagnosing");
        diagnosing.setAccessible(true);
        boolean previous=diagnosing.getBoolean(page);
        try {
            diagnosing.setBoolean(page,true);
            Object first=make.invoke(page,verifyListRows(hooks,target,page,songs,3),old);
            Object next=make.invoke(page,verifyListRows(hooks,target,page,reordered,3),old);
            Object whole=make.invoke(page,verifyListRows(hooks,target,page,withWhole,4),old);
            Method index=next.getClass().getMethod("indexOf",String.class);
            Method matches=next.getClass().getMethod("matches",infoType);
            require(index.invoke(first,secondKey).equals(4) && index.invoke(next,secondKey).equals(2) &&
                index.invoke(next,firstKey).equals(4) && index.invoke(whole,"source").equals(4),
                "Locate indices must follow the submitted lazy list and use the actual song key");
            require(matches.invoke(first,remeasured).equals(false) && matches.invoke(next,old).equals(false) &&
                matches.invoke(next,shortLayout).equals(false) && matches.invoke(next,remeasured).equals(true),
                "Locate must reject unmeasured, shorter and reordered layouts until their visible keys match");
            Method reveal=next.getClass().getMethod("visibleRevealDelta",infoType,String.class,int.class);
            require(reveal.invoke(next,remeasured,secondKey,36).equals(0) &&
                reveal.invoke(next,measuredSongRow(6,2,secondKey,12,48),secondKey,36).equals(-24) &&
                reveal.invoke(next,measuredSongRow(6,2,secondKey,590,48),secondKey,36).equals(38) &&
                reveal.invoke(next,remeasured,firstKey,36)==null,
                "Visible songs must stay put or scroll only enough to reveal the row");
        } finally {
            diagnosing.setBoolean(page,previous);
        }
        System.out.println("PASS Songs locate follows remeasured rows by key after list changes");
    }

    static Object[] trackClick(Method start,Object groups,Object track,boolean add) {
        Class<?>[] types=start.getParameterTypes();
        require(types.length==3 && types[0]==List.class,"Unexpected track click callback");
        if(types[1]==boolean.class && types[2].isInstance(track)) return new Object[]{groups,add,track};
        require(types[1].isInstance(track) && types[2]==boolean.class,"Invalid track/flag order");
        return new Object[]{groups,track,add};
    }

    static void attachSongSelector(Method builder,Object[] args,Object selector) throws Exception {
        args[selectorIndex(builder,selector)]=selector;
        // New Alpha makes ordinary rows keyboard-selectable only when a row action is supplied.
        if (args.length==19) {
            require(builder.getParameterTypes()[2]==type("kotlin.jvm.functions.Function1"),"Missing native row action");
            args[2]=function("kotlin.jvm.functions.Function1",null);
        }
    }

    static int selectorIndex(Method builder,Object selector) {
        var parameters=builder.getParameterTypes();
        var matches=java.util.stream.IntStream.range(0,parameters.length).filter(i->parameters[i].isInstance(selector)).toArray();
        require(matches.length==1,"Expected one native list selector");
        return matches[0];
    }

    static List<?> verifyListRows(Object hooks,Object target,Object page,Object groups,int expected) throws Exception {
        return verifyListRows(hooks,target,page,groups,expected,null);
    }

    static List<?> verifyListRows(Object hooks,Object target,Object page,Object groups,int expected,Object selector) throws Exception {
        Class<?> frameType=type("com.xuncorp.voxzen.workshop.hooks.WorkshopMethodFrame");
        Constructor<?> frame=frameType.getConstructors()[0];
        Method builder=(Method)target.getClass().getMethod("getListBuilder").invoke(target);
        Method batch=(Method)target.getClass().getMethod("getItemBatch").invoke(target);
        MethodHandle build=MethodHandles.privateLookupIn(builder.getDeclaringClass(),MethodHandles.lookup()).unreflect(builder);
        Object site=frame.getParameterTypes()[1].getConstructor(int.class,Method.class,MethodHandle.class)
            .newInstance(2,builder,build);
        Class<?>[] types=builder.getParameterTypes();
        Class<?> scope=types[types.length-1];
        List<Integer> sizes=new ArrayList<>();
        List<Object> rows=new ArrayList<>();
        Constructor<?> record=type(page.getClass().getName()+"$ScopeCall").getDeclaredConstructor(Method.class,Object[].class);
        record.setAccessible(true);
        Object[] args=new Object[types.length];
        for(int i=0;i<args.length;i++){
            if(types[i]==long.class)args[i]=0L;
            if(types[i]==int.class)args[i]=0;
            if(types[i]==boolean.class)args[i]=false;
        }
        args[0]=groups;
        if(selector!=null) attachSongSelector(builder,args,selector);
        args[args.length-1]=java.lang.reflect.Proxy.newProxyInstance(loader,new Class<?>[]{scope},(proxy,method,values)->{
            if(method.equals(batch))sizes.add((Integer)values[0]);
            if(method.getReturnType()==void.class)rows.add(record.newInstance(method,values.clone()));
            return null;
        });
        Object call=frame.newInstance(hooks,site,null,args);
        page.getClass().getMethod("beforeList",type("com.xuncorp.spw.workshop.api.hook.MethodHookParam")).invoke(page,call);
        Object diagnostics=field(page,"diagnostics");
        require(frameType.getMethod("isOriginalSkipped").invoke(call).equals(true) &&
            sizes.stream().mapToInt(Integer::intValue).sum()==expected,
            "The real native list builder must submit " + expected + " track rows. Batches: " + sizes +
                "\n" + diagnostics.getClass().getMethod("report").invoke(diagnostics));
        return rows;
    }

    public static final class ReimportSink {
        public static final ReimportSink INSTANCE=new ReimportSink();
        int count, submitted, seeks;
        public void setPlaybackQueue(List<?> items,int index) { count=items.size(); submitted++; }
        public void single(Object item) { throw new AssertionError("Reimport lost both ordinary songs"); }
        public void seek(long ms) { seeks++; }
        public void changePlaybackMode(Enum<?> mode) { require(mode.name().equals("Random"),"Expected random"); }
        public void noop() {}
    }

    static void verifyRefreshChecks(Object target,Object page,Object first,Object input,Method getRevision,Method setRevision) throws Exception {
        Object selection=target.getClass().getMethod("getSelection").invoke(target);
        Class<?> stateType=((Method)field(selection,"scrollState")).getReturnType();
        Class<?> lazy=type("androidx.compose.foundation.lazy.LazyListState");
        Object state=stateType.getConstructor(lazy).newInstance(lazy.getConstructor(int.class,int.class).newInstance(0,0));
        Method setter=(Method)field(selection,"groupSetter");
        Object selector=setter.getDeclaringClass().getConstructor(stateType).newInstance(state);
        Method update=page.getClass().getDeclaredMethod("updateSelection",selection.getClass(),Object.class,first.getClass(),Object.class);
        update.setAccessible(true);
        Method read=(Method)field(selection,"selectedKeys"), write=(Method)field(selection,"setSelectedKeys");
        Method toggle=selection.getClass().getMethod("toggle",Object.class,String.class);
        Object raw=target.getClass().getMethod("groupEntities",Object.class).invoke(target,field(input,"original"));
        var cue=new ArrayList<>((Set<?>)field(first,"cueKeys"));
        Object revision=field(page,"refreshRevision");
        Object previous=getRevision.invoke(revision);
        try {
            setter.invoke(selector,field(first,"selectableGroups"));
            write.invoke(state,Set.of("a",cue.get(0),cue.get(1)));
            setRevision.invoke(revision,42L);
            for(Object arg:List.of(raw,new ArrayList<>((List<?>)raw),field(first,"renderingGroups"),
                    field(first,"selectableGroups"),new ArrayList<>((List<?>)field(first,"selectableGroups")),first)){
                Object projection=update.invoke(page,selection,selector,first,arg);
                require(projection==first && read.invoke(state).equals(Set.of("a",cue.get(0),cue.get(1))),
                    "Transient host list removed checked segments in a mixed selection");
                setter.invoke(selector,field(projection,"selectableGroups"));
            }
            for(int i=0;i<20;i++) {
                update.invoke(page,selection,selector,first,List.of());
                update.invoke(page,selection,selector,first,new ArrayList<>((List<?>)raw));
                require(read.invoke(state).equals(Set.of("a",cue.get(0),cue.get(1))),
                    "A temporary empty list cleared checked CUE tracks");
            }
            toggle.invoke(selection,state,cue.get(1));
            toggle.invoke(selection,state,cue.get(2));
            update.invoke(page,selection,selector,first,raw);
            require(read.invoke(state).equals(Set.of("a",cue.get(0),cue.get(2))) &&
                ((Set<?>)((Method)field(selection,"selectedTracks")).invoke(selector)).size()==3,
                "New checks and manual unchecks must survive pending refresh and resolve in the menu");
            write.invoke(state,Set.of());
            update.invoke(page,selection,selector,first,first);
            require(((Set<?>)read.invoke(state)).isEmpty(),"Clear selection must remain cleared");
            write.invoke(state,Set.of(cue.get(0),cue.get(2)));
            update.invoke(page,selection,selector,first,raw);
            require(read.invoke(state).equals(Set.of(cue.get(0),cue.get(2))),"Refresh cleared a CUE-only selection");
            write.invoke(state,Set.of("b",cue.get(0),cue.get(2)));
            selection.getClass().getMethod("reconcileCueKeys",Object.class,Map.class,Map.class)
                .invoke(selection,selector,field(first,"selectionEntries"),Map.of(cue.get(0),"replacement"));
            require(read.invoke(state).equals(Set.of("b")),"Removed or replaced segments must lose their old checks");
        } finally { setRevision.invoke(revision,previous); }
        System.out.println("PASS native checks survive 20 empty snapshots and detached group copies");
        System.out.println("PASS native multi-selection across raw, rendering, selectable and projected lists, toggle, menu and clear");
    }

    static Object reducedQueue(Object original,Object a,Object b) throws Exception {
        Object queue=type("spw.cue.HostCueQueue").getConstructor().newInstance();
        Class<?> state=(Class<?>)field(queue,"stateType");
        Constructor<?> make=Arrays.stream(state.getConstructors()).filter(c->c.getParameterCount()==6).findFirst().orElseThrow();
        Object mode=Arrays.stream(make.getParameterTypes()[0].getEnumConstants()).filter(m->((Enum<?>)m).name().equals("Random"))
            .findFirst().orElseThrow();
        Constructor<?> wrap=((Class<?>)field(queue,"entryType")).getConstructor(int.class,Object.class);
        Method convert=(Method)field(original,"converter");
        Object one=wrap.newInstance(0,convert.invoke(null,a)), two=wrap.newInstance(1,convert.invoke(null,b));
        Object raw=make.newInstance(mode,List.of(one,two),0,List.of(two,one),1,false);
        return queue.getClass().getMethod("snapshot",Object.class).invoke(queue,raw);
    }

    static void verifyTwelveSongReimport(Path root,Object target,Constructor<?> pageCtor,Object sort,boolean dropSource,boolean continuous,boolean immediate,boolean albumRecovery)
            throws Exception {
        verifyTwelveSongReimport(root,target,pageCtor,sort,dropSource,continuous,immediate,albumRecovery,false);
    }

    static void verifyTwelveSongReimport(Path root,Object target,Constructor<?> pageCtor,Object sort,boolean dropSource,
                                         boolean continuous,boolean immediate,boolean albumRecovery,boolean automatic)
            throws Exception {
        Path dir=Files.createDirectory(root.resolve((automatic ? "legacy-auto-" : albumRecovery ? "album-recovery-" : dropSource ? "removed-image-" : "retained-image-")+continuous+"-"+immediate));
        Object image=track(Files.createFile(dir.resolve("disc.wav")),"disc");
        var sheet=new StringBuilder("FILE \"disc.wav\" WAVE\n");
        for(int n=0;n<10;n++) sheet.append(String.format(Locale.ROOT,
            "  TRACK %02d AUDIO\n    TITLE Part%02d\n    INDEX 01 00:%02d:00\n",n+1,n+1,n*2));
        Files.writeString(dir.resolve("disc.cue"),sheet);
        Path aPath=Files.createFile(dir.resolve(immediate?"[live] A song.flac":"a.flac"));
        Object a=track(aPath,"a","Artist","Artist",immediate);
        Object b=track(Files.createFile(dir.resolve("b.flac")),"b");
        List<?> all=List.of(a,image,b);
        Class<?> storeClass=type("spw.cue.SongVisibility");
        Class<?> channel=type("com.xuncorp.spw.workshop.api.Channel");
        Object store=automatic ? storeClass.getConstructor(Path.class,channel)
            .newInstance(dir.resolve("hidden.txt"),channel.getField("Steam").get(null))
            : storeClass.getConstructor(Path.class).newInstance(dir.resolve("hidden.txt"));
        Object page=pageCtor.newInstance(target,function("kotlin.jvm.functions.Function0",true),
            function("kotlin.jvm.functions.Function0",true),type("spw.cue.SongPageDiagnostics").getConstructor().newInstance(),
            store,function("kotlin.jvm.functions.Function2",null));
        for (String name:List.of("diagnosing","callbacksVerified")) {
            Field f=page.getClass().getDeclaredField(name); f.setAccessible(true); f.setBoolean(page,true);
        }
        Class<?> sf=type("kotlinx.coroutines.flow.MutableStateFlow");
        var get=sf.getMethod("getValue"); var set=sf.getMethod("setValue",Object.class);
        Object mount=field(page,"mount");
        var activation=get.invoke(mount).getClass().getDeclaredConstructor(boolean.class,long.class);
        activation.setAccessible(true); set.invoke(mount,activation.newInstance(true,1L));
        Object flow=type("kotlinx.coroutines.flow.StateFlowKt").getMethod("MutableStateFlow",Object.class).invoke(null,new Object());
        set.invoke(field(page,"pageState"),flow);
        Object hooks=hookRegistrar(Files.createDirectory(dir.resolve("hooks")));
        Object latest=field(page,"latestInput");
        Method filter=target.getClass().getMethod("filterTracks",List.class,Object.class,boolean.class,String.class);
        Method groups=target.getClass().getMethod("groupEntities",Object.class);
        Method count=target.getClass().getMethod("count",Object.class);
        Method before=page.getClass().getDeclaredMethod("beforeOrderedStart",type("com.xuncorp.spw.workshop.api.hook.MethodHookParam"));
        before.setAccessible(true);
        Object order=singleton("spw.cue.CueSongOrder");
        Method current=order.getClass().getMethod("current",String.class,String.class,Path.class);
        Field binding=target.getClass().getDeclaredField("playback"); binding.setAccessible(true);
        Object original=binding.get(target);
        Constructor<?> create=Arrays.stream(original.getClass().getDeclaredConstructors()).filter(c->c.getParameterCount()==6).findFirst().orElseThrow();
        create.setAccessible(true);
        var sink=ReimportSink.class;
        Object playback=create.newInstance(field(original,"converter"),sink.getField("INSTANCE"),
            sink.getMethod("single",Object.class),sink.getMethod("noop"),sink.getMethod("seek",long.class),sink.getMethod("noop"));
        Field lazy=playback.getClass().getDeclaredField("queue$delegate"); lazy.setAccessible(true);
        lazy.set(playback,java.lang.reflect.Proxy.newProxyInstance(loader,new Class<?>[]{lazy.getType()},(p,m,args)->null));
        var out=ReimportSink.INSTANCE;
        class Songs {
            Object publish(List<?> items,Set<?> excluded,long revision,int expected) throws Exception {
                Object raw=filter.invoke(target,items,sort,false,"");
                Object result=afterNativeSongsFilter(hooks,target,page,items,sort,"",raw);
                set.invoke(flow,result);
                Object input=get.invoke(latest);
                var apply=page.getClass().getDeclaredMethod("mountCurrent",sf,Object.class,input.getClass(),boolean.class,Set.class,long.class);
                apply.setAccessible(true); apply.invoke(page,flow,get.invoke(flow),input,true,excluded,revision);
                Object state=get.invoke(flow);
                require(count.invoke(target,state).equals(expected),"Expected "+expected+" visible tracks, got "+count.invoke(target,state));
                return groups.invoke(target,state);
            }
            boolean start(Object list,Object clicked) throws Exception {
                var starts=(List<?>)target.getClass().getMethod("orderedStartCallbacks").invoke(target);
                Method method=starts.stream().map(Method.class::cast).filter(m->m.getParameterCount()==(clicked==null?2:3)).findFirst().orElseThrow();
                var frameType=type("com.xuncorp.voxzen.workshop.hooks.WorkshopMethodFrame");
                var frame=frameType.getConstructors()[0];
                var handle=MethodHandles.privateLookupIn(method.getDeclaringClass(),MethodHandles.lookup()).unreflect(method);
                Object site=frame.getParameterTypes()[1].getConstructor(int.class,Method.class,MethodHandle.class).newInstance(71,method,handle);
                Object[] args=clicked==null ? new Object[]{list,Arrays.stream(method.getParameterTypes()[1].getEnumConstants())
                    .filter(v->((Enum<?>)v).name().equals("Random")).findFirst().orElseThrow()} : trackClick(method,list,clicked,false);
                Object call=frame.newInstance(hooks,site,null,args);
                before.invoke(page,call);
                return (boolean)frameType.getMethod("isOriginalSkipped").invoke(call);
            }
        }
        try {
            binding.set(target,playback);
            Songs songs=new Songs();
            Object first=songs.publish(all,Set.of(),0L,12);
            if(!continuous && !dropSource) verifyRefreshChecks(target,page,first,get.invoke(latest),get,set);
            Set<Object> keys=new HashSet<>();
            for(Object row:(List<?>)field(first,"playbackRows")) if(field(row,"cue")!=null) keys.add(field(row,"visibilityKey"));
            require(keys.size()==10,"Need exactly ten CUE tracks");
            Class<?> f0=type("kotlin.jvm.functions.Function0");
            Object stop=callback(f0.getName(),args->{throw new AssertionError("Unexpected stop");});
            Method step=order.getClass().getMethod("step",String.class,String.class,Path.class,int.class,Set.class,f0);
            if (continuous) require(songs.start(first,b) && out.count==3,"Expected three sources before removal");
            if (automatic) {
                Files.write(dir.resolve("removed-cue-tracks.txt"),keys.stream().map(Object::toString).toList());
                storeClass.getMethod("refresh").invoke(store);
                require((boolean)storeClass.getMethod("canRecoverLegacy",Set.class).invoke(store,keys),
                    "Legacy removals must be eligible for album recovery");
            } else store.getClass().getMethod("remove",Set.class).invoke(store,keys);
            Object two=songs.publish(dropSource?List.of(a,b):all,keys,0L,2);
            boolean handled=immediate || (continuous ? (boolean)step.invoke(order,"Random","b",null,1,keys,stop) : songs.start(two,a));
            if(continuous && !immediate) require(handled && out.count==2,"Shuffle should have only the two remaining physical sources");
            // Reproduce three forward switches between the two ordinary songs before import.
            if(continuous && !immediate) {
                for (String id : List.of("a","b")) {
                    require((boolean)step.invoke(order,"Random",id,null,1,keys,stop) && out.count==2,
                        "A removed image returned during the native pair phase");
                }
                Object reduced=current.invoke(order,"Random","a",null);
                require(((List<?>)field(reduced,"history")).size()==3,"Need three real forward entries under the reduced scope");
            }
            int seeks=out.seeks,submitted=out.submitted;
            if (albumRecovery) {
                // An album left in the library has no new import callback. Exercise the manager
                // write and refresh exactly as the window would after its second inspection.
                var rows=new java.util.LinkedHashMap<String,String>();
                Method rowKey=type("spw.cue.NativeSongCueKt").getMethod("cueRowKey",String.class,int.class);
                for(Object row:(List<?>)field(first,"playbackRows")) {
                    Object cue=field(row,"cue");
                    if (cue!=null) rows.put((String)field(row,"visibilityKey"),
                        (String)rowKey.invoke(null,"disc",cue.getClass().getMethod("getNumber").invoke(cue)));
                }
                Class<?> planType=type("spw.cue.AlbumRecovery");
                var ids=List.of("disc");
                Object plan=planType.getConstructor(List.class,Map.class,Map.class).newInstance(
                    ids,rows,Map.of(dir.resolve("disc.wav"),dir.resolve("disc.cue")));
                if (automatic) page.getClass().getMethod("recoverAlbum",planType,boolean.class).invoke(page,plan,true);
                else page.getClass().getMethod("recoverAlbum",planType).invoke(page,plan);
                page.getClass().getMethod("refreshAlbum",List.class).invoke(page,ids);
            } else importThroughHostFrame(dir,page,image);
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            Object revision=field(page,"refreshRevision");
            while(get.invoke(revision).equals(0L) && System.nanoTime()<deadline) Thread.sleep(5);
            require(get.invoke(revision).equals(1L),"Missing explicit reimport");
            require(((Set<?>)store.getClass().getMethod("playbackExclusions").invoke(store)).isEmpty(),"Reimport left exclusions");
            Object restored=songs.publish(all,Set.of(),1L,12);
            require(out.seeks==seeks && out.submitted==submitted,"Reimport must not seek or interrupt playback");
            if (!dropSource && !continuous) {
                Object selection=target.getClass().getMethod("getSelection").invoke(target);
                Method refresh=page.getClass().getDeclaredMethod("selectionProjection",Object.class,restored.getClass());
                refresh.setAccessible(true);
                require(selection!=null && refresh.invoke(page,two,restored)==restored,
                    "A delayed pre-import side effect cleared fresh checks");
                System.out.println("PASS old two-song selector callback cannot replace the live restored selection");
            }
            if (immediate) {
                // SPW takes ownership after deleting the image. No click while the list shows two
                // rows. A late source notification invalidates the cursor after publication.
                require(current.invoke(order,"Random","b",dir.resolve("b.flac"))!=null,"Expected initial ordinary source");
                order.getClass().getMethod("sourceChanged",String.class,Path.class).invoke(order,"a",aPath);
                require(current.invoke(order,"Random","a",aPath)==null,"Precondition: no Songs cursor left");
                Object snapshot=reducedQueue(original,a,b);
                Method repair=order.getClass().getMethod("beforeNavigation",String.class,String.class,Path.class,String.class,f0);
                repair.invoke(order,"Random","a",aPath,dropSource?"自然结束":"下一首",callback(f0.getName(),args->snapshot));
                require(current.invoke(order,"Random","a",aPath)!=null,"SPW file address with spaces and brackets did not reconnect");
                for(String id:List.of("b","a")){
                    Path audio=id.equals("a") ? aPath : dir.resolve("b.flac");
                    order.getClass().getMethod("sourceChanged",String.class,Path.class).invoke(order,id,audio);
                    repair.invoke(order,"Random",id,audio,"队列更新",callback(f0.getName(),args->snapshot));
                    require(current.invoke(order,"Random",id,audio)!=null,"Missing cursor after repeated late native updates");
                }
                require(out.seeks==seeks && out.submitted==submitted,"Rebinding should not restart playback");
                System.out.println("PASS late native queue changes with literal brackets and spaces, no extra seek");
            }
            Object cursor=current.invoke(order,"Random","a",null);
            require(cursor!=null && ((List<?>)field(cursor,"rows")).size()==12,
                "12 visible after 12->2->12, but shuffle retained only the native pair or an old list (handled="+handled+")");
            Object candidates=field(field(cursor,"songs"),"candidates");
            int[] indices=(int[])candidates.getClass().getMethod("playable",Set.class).invoke(candidates,Set.of());
            require(Arrays.stream(indices).distinct().count()==12,"All 12 logical rows must be reachable");
            if (continuous && !immediate && !dropSource) {
                int carried=((List<?>)field(cursor,"history")).size();
                require(carried==0,"Restoring ten CUE tracks carried "+carried+" entries from the ordinary pair");
                for(int n=0;n<24;n++) {
                    Object song=((List<?>)field(cursor,"rows")).get((int)field(cursor,"index"));
                    String id=(String)field(field(song,"source"),"id");
                    require((boolean)step.invoke(order,"Random",id,null,-1,Set.of(),stop),"Previous escaped to the old host list");
                    Object selected=field(order,"selected");
                    cursor=get.invoke(selected);
                    require(cursor!=null && ((List<?>)field(cursor,"history")).isEmpty(),
                        "Reverse fallback pushed the departure song back into history");
                    require(((List<?>)field(cursor,"rows")).size()==12 && out.count==3,
                        "Previous lost the restored CUE candidates or physical disc");
                }
                System.out.println("PASS three reduced-scope skips -> "+(automatic ? "automatic legacy recovery" : albumRecovery ? "album recovery" : "reimport")
                    +" -> 24 Previous actions with no recycled history");
                seeks=out.seeks;
            }
            boolean moved;
            if (continuous && dropSource) {
                Method advance=order.getClass().getMethod("advance",cursor.getClass(),String.class,int.class,Set.class,f0,boolean.class,boolean.class);
                moved=(boolean)advance.invoke(order,cursor,"Random",1,Set.of(),stop,false,true);
                int afterEnd=out.seeks, afterSubmit=out.submitted;
                require(!(boolean)advance.invoke(order,cursor,"Random",1,Set.of(),stop,false,true)
                    && out.seeks==afterEnd && out.submitted==afterSubmit,
                    "A stale file-end cursor submitted a second transition");
                Object trace=singleton("spw.cue.CueSessionTrace");
                String report=(String)trace.getClass().getMethod("report").invoke(trace);
                require(report.lines().reduce((earlyLine,lateLine)->lateLine).orElse("").contains("自然结束 · 随机抽取 候选=12")
                    && report.contains("来源=普通文件结束"), "Missing restored file-end draw in session report");
                System.out.println("PASS reimport -> ordinary file end restores 12 candidates and rejects stale cursor, immediate="+immediate);
            } else {
                Object now=((List<?>)field(cursor,"rows")).get((int)field(cursor,"index"));
                moved=(boolean)step.invoke(order,"Random",field(field(now,"source"),"id"),null,1,Set.of(),stop);
            }
            require(moved && out.count==3 && out.seeks==seeks+1,"First skip or natural end must submit three physical sources");
            require(songs.start(two,null) && out.count==3,"A queued two-song toolbar callback lost the restored disc");
            require(songs.start(restored,b) && out.count==3,"Ordinary click after reimport lost CUE");
            System.out.println("PASS 12->2->12 restores shuffle, keeps position and repairs the physical queue, dropSource="+dropSource+", continuous="+continuous+", immediate="+immediate+", albumRecovery="+albumRecovery+", automatic="+automatic);
        } finally {
            binding.set(target,original);
            order.getClass().getMethod("clear").invoke(order);
        }
    }

    static void verifyAlreadyLoadedSongs(Path folder,Object target,Object page,Object sort,Object store,boolean[] hideWhole) throws Exception {
        Path album=Files.createDirectory(folder.resolve("shared-cue-album"));
        Path cd1=Files.createDirectory(album.resolve("CD1"));
        Path cd2=Files.createDirectory(album.resolve("CD2"));
        Object firstDisc=track(Files.write(cd1.resolve("album.wav"),new byte[]{0}),"first-disc","","Album Artist");
        Object secondDisc=track(Files.write(cd2.resolve("album.wav"),new byte[]{0}),"second-disc");
        Path cue=album.resolve("album.cue");
        String sheet="""
            FILE "CD1/album.wav" WAVE
            TRACK 01 AUDIO
              TITLE First
              INDEX 01 00:00:00
            TRACK 02 AUDIO
              TITLE Second
              INDEX 01 00:10:00
            FILE "CD2/album.wav" WAVE
            TRACK 03 AUDIO
              TITLE Third
              INDEX 01 00:00:00
            TRACK 04 AUDIO
              TITLE Fourth
              INDEX 01 00:10:00
            """;
        Files.writeString(cue,sheet);
        Class<?> targetType=target.getClass(), pageType=page.getClass();
        Method filter=targetType.getMethod("filterTracks",List.class,Object.class,boolean.class,String.class);
        Object loaded=filter.invoke(target,List.of(firstDisc,secondDisc),sort,true,"");
        Object searched=filter.invoke(target,List.of(firstDisc,secondDisc),sort,true,"missing");
        Class<?> mutableFlow=type("kotlinx.coroutines.flow.MutableStateFlow");
        Method set=mutableFlow.getMethod("setValue",Object.class),get=mutableFlow.getMethod("getValue");
        Object flow=type("kotlinx.coroutines.flow.StateFlowKt").getMethod("MutableStateFlow",Object.class).invoke(null,searched);
        set.invoke(field(page,"pageState"),flow);
        Method adopt=pageType.getDeclaredMethod("adoptExistingSongState",mutableFlow,Object.class);
        adopt.setAccessible(true);
        Object latest=field(page,"latestInput");
        adopt.invoke(page,flow,searched);
        adopt.invoke(page,flow,loaded);
        require(get.invoke(latest)==null,"An empty search or stale state must not seed Songs");
        set.invoke(flow,loaded);
        adopt.invoke(page,flow,loaded);
        Object input=get.invoke(latest);
        require(input!=null && field(input,"original")==loaded && field(input,"sort")==sort &&
            Boolean.TRUE.equals(field(input,"grouped")) &&
            new HashSet<>((List<?>)field(input,"entities")).equals(Set.of(firstDisc,secondDisc)),
            "The already-loaded Songs list must retain its native sorting and original tracks");
        for(String name:List.of("diagnosing","callbacksVerified")) {
            Field flag=pageType.getDeclaredField(name);
            flag.setAccessible(true);
            flag.setBoolean(page,true);
        }
        Object mount=field(page,"mount");
        Constructor<?> activation=get.invoke(mount).getClass().getDeclaredConstructor(boolean.class,long.class);
        activation.setAccessible(true);
        set.invoke(mount,activation.newInstance(true,1L));
        Method mountCurrent=pageType.getDeclaredMethod("mountCurrent",mutableFlow,Object.class,input.getClass(),
            boolean.class,Set.class,long.class);
        mountCurrent.setAccessible(true);
        mountCurrent.invoke(page,flow,loaded,input,false,Set.of(),0L);
        Object projected=get.invoke(flow);
        require(targetType.getMethod("count",Object.class).invoke(target,projected).equals(6),
            "Both whole-disc files and four CUE tracks must be listed without another host filter callback");
        Object groups=targetType.getMethod("groupEntities",Object.class).invoke(target,projected);
        wholeSongThroughHostFrame(Files.createDirectory(folder.resolve("whole-song-artist-plugins")),
            target,page,firstDisc,(List<?>)groups,"Album Artist");
        verifyListRows(hookRegistrar(Files.createDirectory(folder.resolve("already-loaded-song-plugins"))),
            target,page,groups,6);
        System.out.println("PASS already-loaded Songs expands two discs from one parent CUE without waiting for a filter callback");

        var byTrack=new TreeMap<Integer,Object>();
        for (Object row:(List<?>)field(groups,"playbackRows")) {
            Object segment=field(row,"cue");
            if (segment!=null) byTrack.put((Integer)field(segment,"number"),field(row,"visibilityKey"));
        }
        List<Object> keys=new ArrayList<>(byTrack.values());
        verifyRemovedToolbar(hookRegistrar(Files.createDirectory(folder.resolve("removed-toolbar-plugins"))),
            page,target,store,groups,keys,secondDisc);
        Set<?> removed=Set.copyOf(keys.subList(0,2)), hidden=Set.copyOf(keys.subList(2,4));
        store.getClass().getMethod("remove",Set.class).invoke(store,removed);
        store.getClass().getMethod("hide",Set.class).invoke(store,hidden);
        mountCurrent.invoke(page,flow,projected,input,false,new HashSet<>(keys),0L);
        Object filtered=get.invoke(flow);
        require(targetType.getMethod("count",Object.class).invoke(target,filtered).equals(1),
            "Only the hidden disc may retain its WAV row after all of CD1 is removed");
        Object diagnostics=field(page,"diagnostics");
        String report=(String)diagnostics.getClass().getMethod("report").invoke(diagnostics);
        require(report.contains("已隐藏 2 条、已从曲库移除 2 条") && report.contains("可在「管理分轨」解除隐藏") && report.contains("重新导入对应整轨音频"),
            "Songs diagnostics must distinguish recognized but excluded tracks: "+report);
        System.out.println("PASS Songs reports separate hide and removal counts with recovery guidance");

        store.getClass().getMethod("restoreHidden",Set.class).invoke(store,new HashSet<>(keys));
        store.getClass().getMethod("restoreRemoved",Set.class).invoke(store,new HashSet<>(keys));
        Method refresh=pageType.getMethod("refreshAlbum",List.class);
        Object firstId=targetType.getMethod("id",Object.class).invoke(target,firstDisc);
        Method count=targetType.getMethod("count",Object.class);
        Files.writeString(cue,sheet.substring(0,sheet.indexOf("FILE \"CD2/album.wav\"")));
        refresh.invoke(page,List.of(firstId));
        mountCurrent.invoke(page,flow,filtered,input,false,Set.of(),1L);
        Object firstOnly=get.invoke(flow);
        require(count.invoke(target,firstOnly).equals(4),"Refreshing only CD1 must also drop removed CD2 entries");

        Files.writeString(cue,sheet);
        refresh.invoke(page,List.of(firstId));
        mountCurrent.invoke(page,flow,firstOnly,input,false,Set.of(),2L);
        require(count.invoke(target,get.invoke(flow)).equals(6),
            "Refreshing only CD1 must also discover CD2 when the shared CUE adds it back");
        System.out.println("PASS refreshing one disc updates sibling discs from the shared CUE");

        Object visibilityKeys=store.getClass().getMethod("getHidden").invoke(store);
        Object trackKeys=type("spw.cue.SongVisibility").getField("Companion").get(null);
        Object parser=singleton("spw.cue.CueParser");
        Object parsed=parser.getClass().getMethod("read",Path.class).invoke(parser,cue);
        List<?> tracks=(List<?>)parsed.getClass().getMethod("getTracks").invoke(parsed);
        Method key=trackKeys.getClass().getMethod("key",type("spw.cue.CueTrack"));
        List<Object> allKeys=new ArrayList<>();
        for (Object track:tracks) allKeys.add(key.invoke(trackKeys,track));
        Set<Object> allExcluded=Set.copyOf(allKeys);
        Set<Object> stillExcluded=Set.copyOf(allKeys.subList(1,4));
        store.getClass().getMethod("remove",Set.class).invoke(store,allExcluded);
        store.getClass().getMethod("hide",Set.class).invoke(store,Set.of(allKeys.get(1)));
        refresh.invoke(page,List.of(firstId));
        mountCurrent.invoke(page,flow,get.invoke(flow),input,false,allExcluded,3L);
        hideWhole[0]=true;
        mountCurrent.invoke(page,flow,get.invoke(flow),input,true,allExcluded,3L);
        require(count.invoke(target,get.invoke(flow)).equals(0),
            "Enabling Hide originals must not resurrect either exhausted source");
        hideWhole[0]=false;
        mountCurrent.invoke(page,flow,get.invoke(flow),input,false,allExcluded,3L);
        Object beforeImport=get.invoke(flow);
        Method exhausted=pageType.getDeclaredMethod("exhaustedSources");
        exhausted.setAccessible(true);
        Map<?,?> oldImages=(Map<?,?>)exhausted.invoke(page);
        require(oldImages.keySet().equals(Set.of(cd1.resolve("album.wav"),cd2.resolve("album.wav"))),
            "Legacy cleanup must include both fully removed images");
        Files.writeString(cue,sheet+"TRACK 05 AUDIO\n  INDEX 01 00:20:00\n");
        require(((Map<?,?>)exhausted.invoke(page)).keySet().equals(Set.of(cd1.resolve("album.wav"))),
            "New unremoved track in a changed CUE prevents stale cleanup of CD2");
        Files.writeString(cue,sheet);
        Method getKeys=type("kotlinx.coroutines.flow.StateFlow").getMethod("getValue");
        require(count.invoke(target,beforeImport).equals(0) && getKeys.invoke(visibilityKeys).equals(allExcluded),
            "An ordinary refresh must preserve every exclusion");

        Object selection=targetType.getMethod("getSelection").invoke(target);
        Class<?> selectionType=selection.getClass();
        Method groupSetter=(Method)field(selection,"groupSetter");
        Method write=(Method)field(selection,"setSelectedKeys");
        Method keysInState=selectionType.getMethod("keys",Object.class);
        Class<?> stateType=((Method)field(selection,"scrollState")).getReturnType();
        Class<?> lazy=type("androidx.compose.foundation.lazy.LazyListState");
        Object selectionState=stateType.getConstructor(lazy)
            .newInstance(lazy.getConstructor(int.class,int.class).newInstance(0,0));
        Object selector=groupSetter.getDeclaringClass().getConstructor(stateType).newInstance(selectionState);
        Field ready=pageType.getDeclaredField("selectionReady");
        ready.setAccessible(true);
        boolean wasReady=ready.getBoolean(page);
        ready.setBoolean(page,true);
        selectionType.getMethod("rememberProjectedState",Object.class)
            .invoke(selection,selectionType.getMethod("state",Object.class).invoke(selection,selector));
        Map<?,?> selectionEntries=(Map<?,?>)field(groups,"selectionEntries");
        Set<Object> priorSelection=new HashSet<>();
        selectionEntries.forEach((row,segment)->{
            if (allKeys.subList(0,2).contains(segment)) priorSelection.add(row);
        });
        require(priorSelection.size()==2,"Both removed rows must have old checkbox keys");
        String unaffected=(String)targetType.getMethod("id",Object.class).invoke(target,secondDisc);
        priorSelection.add(unaffected);
        write.invoke(selectionState,priorSelection);

        importThroughHostFrame(folder,page,firstDisc);
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
        Object revisions=field(page,"refreshRevision");
        while (!get.invoke(revisions).equals(4L) && System.nanoTime()<deadline) Thread.sleep(10);
        require(getKeys.invoke(visibilityKeys).equals(stillExcluded),
            "Reimporting CD1 must preserve a separately hidden track and all of CD2's exclusions");
        Object recovery=store.getClass().getMethod("getRecovery").invoke(store);
        Object records=getKeys.invoke(recovery);
        require(records.getClass().getMethod("getRemovedFromLibrary").invoke(records).equals(Set.copyOf(allKeys.subList(2,4))),
            "Only removal records belonging to the reimported disc must be cleared");
        mountCurrent.invoke(page,flow,beforeImport,input,false,stillExcluded,4L);
        require(count.invoke(target,get.invoke(flow)).equals(2),
            "Only CD1 and its visible track may return, without exposing CD2");
        require(keysInState.invoke(selection,selectionState).equals(Set.of(unaffected)),
            "Reimport must discard old selection for recovered segments and retain other selections");
        require(((Map<?,?>)exhausted.invoke(page)).keySet().equals(Set.of(cd2.resolve("album.wav"))),
            "Reimport immediately invalidates legacy cleanup of CD1");
        System.out.println("PASS legacy cleanup checks each file again after a CUE edit and explicit reimport");
        hideWhole[0]=true;
        mountCurrent.invoke(page,flow,get.invoke(flow),input,true,stillExcluded,4L);
        Object restoredGroups=targetType.getMethod("groupEntities",Object.class).invoke(target,get.invoke(flow));
        List<?> restoredRows=(List<?>)field(restoredGroups,"playbackRows");
        require(restoredRows.size()==1 && field(restoredRows.getFirst(),"cue")!=null &&
            field(restoredRows.getFirst(),"visibilityKey").equals(allKeys.getFirst()),
            "With Hide originals enabled only the reimported CD1 segment should return");
        hideWhole[0]=false;
        mountCurrent.invoke(page,flow,get.invoke(flow),input,false,stillExcluded,4L);
        require(count.invoke(target,get.invoke(flow)).equals(2),"Restoring original rows still must not expose CD2");
        System.out.println("PASS toggling Hide originals around reimport never restores an exhausted sibling");
        ready.setBoolean(page,wasReady);
        System.out.println("PASS explicit reimport restores only CUE tracks from the accepted source and preserves hidden tracks");
        System.out.println("PASS reimported CUE tracks start unchecked while unrelated selections remain");

        // Sample the actual list builder between the native update and background expansion.
        // Only checking the final StateFlow value misses a single frame of the previous disc.
        Object hooks=hookRegistrar(Files.createDirectory(folder.resolve("songs-replacement-plugins")));
        Method groupEntities=targetType.getMethod("groupEntities",Object.class);
        Method draw=pageType.getDeclaredMethod("groupsForDrawing",Object.class);
        draw.setAccessible(true);
        store.getClass().getMethod("restoreRemoved",Set.class).invoke(store,allExcluded);
        Set<?> excluded=Set.of(allKeys.get(1));
        for (List<?> batch:List.of(List.of(firstDisc),List.of(secondDisc),List.of(),List.of(firstDisc))) {
            Object raw=filter.invoke(target,batch,sort,false,"");
            Object result=afterNativeSongsFilter(hooks,target,page,batch,sort,"",raw);
            require(result==raw,"Changed sources must reach the host before CUE expansion");
            set.invoke(flow,result);
            Object pending=groupEntities.invoke(target,result);
            if (!batch.isEmpty()) {
                verifyListRows(hooks,target,page,pending,1);
                require(draw.invoke(page,pending)==pending,"An import must never show the preceding disc during expansion");
            }
            mountCurrent.invoke(page,flow,get.invoke(flow),get.invoke(latest),false,excluded,4L);
            if (batch.isEmpty()) {
                require(field(page,"publication")==null,"An empty library must retire the last CUE projection");
            } else {
                Object expanded=groupEntities.invoke(target,get.invoke(flow));
                int expected=batch.getFirst()==firstDisc ? 2 : 3;
                verifyListRows(hooks,target,page,expanded,expected);
                require(((Map<?,?>)field(expanded,"visibleCueTracks")).keySet().equals(
                    Set.of(targetType.getMethod("id",Object.class).invoke(target,batch.getFirst()))),
                    "Only the newly imported disc may supply CUE rows");
            }
        }
        System.out.println("PASS Songs never replays removed CUE rows during equal-size replacements or empty-library reimports");
    }

    static void importThroughHostFrame(Path folder,Object page,Object track) throws Exception {
        Object importHook=singleton("spw.cue.NativeSongImport");
        Object binding=importHook.getClass().getMethod("resolve").invoke(importHook);
        Method worker=(Method)field(binding,"worker");
        Set<?> resumes=(Set<?>)field(binding,"importResumes");
        require(resumes.size()>=2,"The native drag and picker import paths must both reach recovery");
        Object catalog=singleton("spw.cue.HostCatalog");
        verifyHookRegistration(catalog,worker);
        for (Object resume:resumes) verifyHookRegistration(catalog,(Method)resume);
        Method resume=(Method)resumes.iterator().next();

        Class<?> frameType=type("com.xuncorp.voxzen.workshop.hooks.WorkshopMethodFrame");
        Constructor<?> frame=frameType.getConstructors()[0];
        Constructor<?> site=frame.getParameterTypes()[1].getConstructor(int.class,Method.class,MethodHandle.class);
        Object importSite=site.newInstance(1,resume,MethodHandles.privateLookupIn(resume.getDeclaringClass(),MethodHandles.lookup()).unreflect(resume));
        Object workerSite=site.newInstance(2,worker,MethodHandles.privateLookupIn(worker.getDeclaringClass(),MethodHandles.lookup()).unreflect(worker));
        Object hooks=hookRegistrar(Files.createDirectory(folder.resolve("song-import-plugins")));

        Class<?> continuationType=type("kotlin.coroutines.Continuation");
        Object context=singleton("kotlin.coroutines.EmptyCoroutineContext");
        Object terminal=function(continuationType.getName(),context);
        Constructor<?> importCaller=resume.getDeclaringClass().getDeclaredConstructor(List.class,continuationType);
        importCaller.setAccessible(true);
        Object explicit=importCaller.newInstance(List.of(),terminal);
        Constructor<?> workerConstructor=worker.getDeclaringClass().getDeclaredConstructor(List.class,continuationType);
        workerConstructor.setAccessible(true);

        Method restore=page.getClass().getMethod("restoreImportedTracks",List.class);
        List<?>[] accepted={null};
        Object observer=callback("kotlin.jvm.functions.Function1",args->{
            accepted[0]=(List<?>)args[0]; return singleton("kotlin.Unit");
        });
        Object onImported=callback("kotlin.jvm.functions.Function1",args->{
            accepted[0]=(List<?>)args[0]; restore.invoke(page,args[0]); return singleton("kotlin.Unit");
        });
        Class<?> hookArg=type("com.xuncorp.spw.workshop.api.hook.MethodHookParam");
        Class<?> f1=type("kotlin.jvm.functions.Function1");
        Method before=binding.getClass().getMethod("beforeResume",hookArg,f1);
        Method after=binding.getClass().getMethod("afterRepository",hookArg,f1);
        Method box=type("kotlin.Result").getMethod("box-impl",Object.class);
        Object failure=type("kotlin.ResultKt").getMethod("createFailure",Throwable.class)
            .invoke(null,new java.io.IOException("Incomplete import"));
        for (Object ignored:List.of(box.invoke(null,failure),box.invoke(null,List.of()),List.of("input path"))) {
            Object ignoredCall=frame.newInstance(hooks,importSite,explicit,new Object[]{ignored});
            before.invoke(binding,ignoredCall,onImported);
            require(accepted[0]==null,"A failed or empty import must preserve removal records");
        }

        Object success=box.invoke(null,List.of(track));
        Method complete=frameType.getMethod("complete$Voxzen_composeApp",Object.class,Throwable.class);
        Object backgroundWorker=workerConstructor.newInstance(List.of(),terminal);
        Object scanFrame=frame.newInstance(hooks,workerSite,backgroundWorker,new Object[]{null});
        complete.invoke(scanFrame,success,null);
        after.invoke(binding,scanFrame,onImported);
        require(accepted[0]==null,"A repository scan outside an explicit import must preserve the exclusions");

        Object explicitWorker=workerConstructor.newInstance(List.of(),explicit);
        Object finishedWorker=frame.newInstance(hooks,workerSite,explicitWorker,new Object[]{null});
        complete.invoke(finishedWorker,success,null);
        after.invoke(binding,finishedWorker,observer);
        require(List.of(track).equals(accepted[0]),"A synchronous return from explicit import must be recognized");
        accepted[0]=null;

        Object resumed=frame.newInstance(hooks,importSite,explicit,new Object[]{success});
        before.invoke(binding,resumed,onImported);
        require(List.of(track).equals(accepted[0]) && ((Object[])frameType.getMethod("getArgs").invoke(resumed))[0]==success,
            "A resumed drag import must clear the correct removal records while preserving the native result");
    }

    static void verifySongRowInput(Object song) throws Exception {
        Object selection=song.getClass().getMethod("getSelection").invoke(song);
        require(selection!=null,"Songs must keep native checkbox selection");
        Class<?> stateType=((Method)field(selection,"scrollState")).getReturnType();
        Class<?> lazy=type("androidx.compose.foundation.lazy.LazyListState");
        Object state=stateType.getConstructor(lazy).newInstance(lazy.getConstructor(int.class,int.class).newInstance(0,0));
        Method keyboard=Arrays.stream(stateType.getMethods())
            .filter(method->method.getReturnType()==void.class && Arrays.equals(method.getParameterTypes(),new Class<?>[]{boolean.class}))
            .findFirst().orElseThrow();
        Method keys=selection.getClass().getMethod("keys",Object.class);
        Method write=(Method)field(selection,"setSelectedKeys");
        String cue="spw.cue.support:songs:3:wav:1", normal="ordinary";
        Class<?> modifier=type("androidx.compose.ui.Modifier"), f0=type("kotlin.jvm.functions.Function0");
        Class<?> interactionSource=type("androidx.compose.foundation.interaction.MutableInteractionSource");
        Method rowInput=Arrays.stream(type("spw.cue.NativeSongCueKt").getMethods())
            .filter(method->method.getName().startsWith("cueSongRowInput-") && Modifier.isStatic(method.getModifiers()) &&
                method.getReturnType()==modifier && Arrays.equals(method.getParameterTypes(),
                    new Class<?>[]{modifier,boolean.class,long.class,interactionSource,boolean.class,f0}))
            .findFirst().orElseThrow();
        Object base=modifier.getField("Companion").get(null);
        Object interaction=type("androidx.compose.foundation.interaction.InteractionSourceKt")
            .getMethod("MutableInteractionSource").invoke(null);
        int[] plays={0};
        Object play=callback(f0.getName(),unused->{ plays[0]++; return singleton("kotlin.Unit"); });
        for (boolean keyboardUsed:List.of(false,true)) {
            keyboard.invoke(state,keyboardUsed);
            for (Set<String> selected:List.of(Set.of(normal),Set.of(normal,cue))) {
                write.invoke(state,selected);
                Object input=rowInput.invoke(null,base,selected.contains(cue),0L,interaction,true,play);
                Object gesture=modifier.getMethod("foldIn",Object.class,type("kotlin.jvm.functions.Function2"))
                    .invoke(input,null,callback("kotlin.jvm.functions.Function2",args->
                        args[1].getClass().getSimpleName().equals("CombinedClickableElement") ? args[1] : args[0]));
                require(gesture!=null,"CUE song body must distinguish single and double clicks");
                int before=plays[0];
                for(String action:List.of("onClick","onDoubleClick")) {
                    f0.getMethod("invoke").invoke(field(gesture,action));
                }
                require(plays[0]==before+2 && keys.invoke(selection,state).equals(selected),
                    "Both body gestures must play even with native keyboard navigation or existing checkmarks");
            }
        }
        Method toggle=selection.getClass().getMethod("toggle",Object.class,String.class);
        toggle.invoke(selection,state,cue);
        require(keys.invoke(selection,state).equals(Set.of(normal)),"Checkbox must preserve the normal song selection");
        toggle.invoke(selection,state,cue);
        require(keys.invoke(selection,state).equals(Set.of(normal,cue)),"Checkbox must still add the CUE track");
        require(plays[0]==8,"Checkbox selection must never request playback");
        System.out.println("PASS CUE single and double clicks play independently of native keyboard and checkbox selection");
    }

    static void verifyWholeWaveCoverRows(Path folder,Object target,Object page,List<?> originals,Object source)
        throws Exception {
        Object hooks=hookRegistrar(folder);
        Method batch=(Method)target.getClass().getMethod("getItemBatch").invoke(target);
        Method rawPlans=page.getClass().getDeclaredMethod("unprojectedCoverRows",List.class);
        rawPlans.setAccessible(true);
        List<?> plans=(List<?>)rawPlans.invoke(page,originals);
        boolean rawSource=false;
        for (Object plan:plans) {
            for (Object row:(List<?>)field(plan,"rows")) rawSource|=field(row,"unprojectedWave")==source;
        }
        require(rawSource,"The original WAV entity must drive cover lookup");
        List<?> raw=verifyListRows(hooks,target,page,originals,2);
        Object projected=field(page.getClass().getMethod("projectArtistGroups",List.class,boolean.class,Set.class)
            .invoke(page,originals,false,Set.of()),"groups");
        List<?> projectionPlans=(List<?>)field(projected,"entries");
        boolean projectedSource=false;
        Object cueArtwork=null;
        int cueRows=0;
        for (Object plan:projectionPlans) {
            for (Object row:(List<?>)field(plan,"rows")) {
                if (row.getClass().getSimpleName().equals("Cue")) {
                    Object artwork=field(field(row,"song"),"artwork");
                    require(cueArtwork==null || cueArtwork==artwork,"All segments must share the WAV cover resolver");
                    cueArtwork=artwork;
                    cueRows++;
                }
                if (!row.getClass().getSimpleName().equals("Original") || !field(row,"sourceId").equals("source")) continue;
                Object artwork=field(row,"artwork");
                projectedSource=artwork!=null && artwork.getClass().getMethod("isWave").invoke(artwork).equals(true);
            }
        }
        require(projectedSource,"The expanded view must share the WAV source artwork with the original row");
        require(cueRows==2 && cueArtwork!=null,"Both WAV segments must expose the shared cover source");
        Path audio=(Path)target.getClass().getMethod("audioPath",Object.class).invoke(target,source);
        Path cue=(Path)cueArtwork.getClass().getMethod("getCueFile").invoke(cueArtwork);
        require(cue!=null && Files.isRegularFile(cue),"The actual song projection must keep the confirmed CUE path");
        Path cover=audio.resolveSibling("cover.jpg");
        var jpeg=new java.awt.image.BufferedImage(8,8,java.awt.image.BufferedImage.TYPE_INT_RGB);
        var paint=jpeg.createGraphics();
        try {
            paint.setColor(java.awt.Color.RED);
            paint.fillRect(0,0,8,8);
        } finally {
            paint.dispose();
        }
        require(!Files.exists(cover) && javax.imageio.ImageIO.write(jpeg,"jpeg",cover.toFile()),"Write a WAV sidecar JPEG fixture");
        try {
            var thumbnail=type("spw.cue.SongArtworkKt").getMethod("readSongThumbnail",Path.class,
                Path.class,int.class,type("kotlin.jvm.functions.Function0"));
            Object found=thumbnail.invoke(null,audio,cue,192,callback("kotlin.jvm.functions.Function0",
                arguments->{throw new AssertionError("The local WAV cover must not wait for the host library");}));
            require(found!=null && Boolean.TRUE.equals(found.getClass().getMethod("getFromFolder").invoke(found)),
                "The real projected WAV segments must acquire their same-directory cover.jpg");
        } finally {
            Files.deleteIfExists(cover);
        }
        List<?> expanded=verifyListRows(hooks,target,page,projected,4);
        for (List<?> emitted:List.of(raw,expanded)) {
            boolean installed=false;
            for (Object entry:emitted) {
                if (!field(entry,"method").equals(batch)) continue;
                Object content=((Object[])field(entry,"args"))[5];
                Object body=field(content,"_block");
                installed|=body.getClass().getName().startsWith(page.getClass().getName()+"$");
            }
            require(installed,"The real native lazy list must receive the plugin's row content callback");
        }
        System.out.println("PASS whole WAV cover content and local cover.jpg on the real CUE song projection");
    }

    static void artistStateThroughHostFrame(Path folder,Object binding,Object target,Object page,List<?> originals,Object cueSource) throws Exception {
        Constructor<?> success=(Constructor<?>)field(binding,"success");
        Class<?> rawArtist=type("com.xuncorp.voxzen.data.entity.Artist");
        Object identity=rawArtist.getConstructor(String.class,boolean.class,String.class,long.class,int.class,
            String.class,String.class,boolean.class,boolean.class).newInstance("Artist",false,"",0L,0,"","",true,false);
        Class<?> card=success.getParameterTypes()[0];
        Object artist=card==rawArtist ? identity : card.getConstructor(rawArtist,long.class).newInstance(identity,1L);
        List<?> albums=List.of();
        if (card!=rawArtist) {
            Object search=binding.getClass().getMethod("getSearch").invoke(binding);
            Method produce=(Method)search.getClass().getMethod("getProducer").invoke(search);
            Constructor<?> init=produce.getDeclaringClass().getDeclaredConstructor(type("kotlin.coroutines.Continuation"));
            init.setAccessible(true);
            Object lambda=init.newInstance((Object)null);
            Method getter=(Method)field(search,"artistWithTracks");
            Class<?> with=getter.getReturnType();
            List<?> corpus=List.of(cueSource);
            Object artistTracks=with.getConstructor(rawArtist,List.class).newInstance(identity,corpus);
            Object data=getter.getDeclaringClass().getConstructor(with,long.class).newInstance(artistTracks,1L);
            Object input=type("kotlin.Pair").getConstructor(Object.class,Object.class).newInstance(data,albums);
            ((Field)field(search,"tracks")).set(lambda,input);
            ((Field)field(search,"query")).set(lambda,"sEcOnD");
            produce.setAccessible(true);
            Object result=produce.invoke(lambda,singleton("kotlin.Unit"));
            require(success.getDeclaringClass().isInstance(result),"Missing artist state from native producer");
            Object capture=search.getClass().getMethod("read",Object.class,Object.class).invoke(search,lambda,new Object());
            require(field(capture,"tracks")==corpus && "sEcOnD".equals(field(capture,"query")),"Lost paired artist query");
            System.out.println("PASS native paired artist search producer, full source list and debounced query");
        }
        Object original=success.newInstance(artist,originals,false,2,albums,false);
        Class<?> flow=type("kotlinx.coroutines.flow.StateFlow");
        Object mutable=type("kotlinx.coroutines.flow.StateFlowKt").getMethod("MutableStateFlow",Object.class).invoke(null,original);
        Class<?> flowKt=type("kotlinx.coroutines.flow.FlowKt");
        Object source=flowKt.getMethod("asStateFlow",type("kotlinx.coroutines.flow.MutableStateFlow")).invoke(null,mutable);
        Method flowOf=flowKt.getMethod("flowOf",Object.class);
        Class<?> type=type("spw.cue.NativeArtistSongs");
        Method project=page.getClass().getMethod("projectArtistGroups",List.class,boolean.class,Set.class);
        Object hook=type.getConstructors()[0].newInstance(binding,function("kotlin.jvm.functions.Function0",true),
            flowOf.invoke(null,true),function("kotlin.jvm.functions.Function0",true),
            flowOf.invoke(null,Set.of()),flowOf.invoke(null,0L),
            callback("kotlin.jvm.functions.Function4",a->project.invoke(page,a[0],a[1],a[2])),function("kotlin.jvm.functions.Function1",null));

        Method getter=(Method)binding.getClass().getMethod("getStateGetter").invoke(binding);
        Class<?> frameType=type("com.xuncorp.voxzen.workshop.hooks.WorkshopMethodFrame");
        Constructor<?> frame=frameType.getConstructors()[0];
        MethodHandle originalGetter=MethodHandles.privateLookupIn(getter.getDeclaringClass(),MethodHandles.lookup()).unreflect(getter);
        Object site=frame.getParameterTypes()[1].getConstructor(int.class,Method.class,MethodHandle.class)
            .newInstance(1,getter,originalGetter);
        Object hooks=hookRegistrar(folder);
        Object call=frame.newInstance(hooks,site,null,new Object[0]);
        Method complete=Arrays.stream(frameType.getMethods()).filter(m->m.getName().startsWith("complete$")).findFirst().orElseThrow();
        complete.invoke(call,source,null);
        type.getMethod("afterRead",type("com.xuncorp.spw.workshop.api.hook.MethodHookParam")).invoke(hook,call);
        require(frameType.getMethod("getResult").invoke(call)==source,"Artist hook must leave the real getter result intact");

        Method groups=binding.getClass().getMethod("groups",Object.class);
        CompletableFuture<Object> completion=new CompletableFuture<>();
        Object context=singleton("kotlin.coroutines.EmptyCoroutineContext");
        Class<?> continuation=type("kotlin.coroutines.Continuation");
        Object resume=java.lang.reflect.Proxy.newProxyInstance(loader,new Class<?>[]{continuation},(proxy,method,args)->{
            if (method.getName().equals("getContext")) return context;
            if (method.getName().equals("resumeWith")) {
                try {
                    type("kotlin.ResultKt").getMethod("throwOnFailure",Object.class).invoke(null,args[0]);
                    completion.complete(args[0]);
                } catch (InvocationTargetException error) {
                    completion.completeExceptionally(error.getCause());
                }
            }
            return null;
        });
        Object predicate=callback("kotlin.jvm.functions.Function2",a -> groups.invoke(binding,a[0])!=originals);
        Method first=flowKt.getMethod("first",type("kotlinx.coroutines.flow.Flow"),
            type("kotlin.jvm.functions.Function2"),continuation);
        Object mapped;
        try {
            // 1.19.3 always returns the original object even if its Hook frame result changes.
            mapped=first.invoke(null,source,predicate,resume);
            if (!success.getDeclaringClass().isInstance(mapped)) mapped=completion.get(8,TimeUnit.SECONDS);
        } finally {
            ((AutoCloseable)hook).close();
        }
        Object projected=groups.invoke(binding,mapped);
        require(displayed(target,projected).size()==3,"Original Artist StateFlow did not emit two CUE tracks and the regular track");
        List<?> accessors=(List<?>)field(binding,"accessors");
        require(((Method)accessors.get(3)).invoke(mapped).equals(3),"Artist Songs count must include the visible CUE tracks");
        require(((Method)accessors.get(4)).invoke(mapped)==albums && flow.getMethod("getValue").invoke(source)==original,
            "Artist albums must remain intact and closing the hook must restore the original view-model state");
        verifyListRows(hooks,target,page,projected,3);
        Object cueOnly=target.getClass().getMethod("replaceTracks",Object.class,List.class)
            .invoke(target,originals.getFirst(),List.of(cueSource));
        verifyListRows(hooks,target,page,field(project.invoke(page,List.of(cueOnly),true,Set.of()),"groups"),2);
        System.out.println("PASS Original Artist StateFlow and native list builder submit CUE-only and mixed artist rows");
    }

    static Class<?> type(String name) throws Exception { return Class.forName(name, false, loader); }
    static Object singleton(String name) throws Exception { return type(name).getField("INSTANCE").get(null); }
    static Object resolve(String name) throws Exception {
        Object c = type(name).getField("Companion").get(null);
        return c.getClass().getMethod("resolve").invoke(c);
    }
    static Object resolve(String name,Method method) throws Exception {
        Object c=type(name).getField("Companion").get(null);
        return c.getClass().getMethod("resolve",Method.class).invoke(c,method);
    }
    static void require(boolean value, String label) {
        if (!value) throw new AssertionError(label);
    }
    static Object field(Object object, String name) throws Exception {
        Field f = object.getClass().getDeclaredField(name); f.setAccessible(true); return f.get(object);
    }
    static Object function(String name, Object value) throws Exception {
        return java.lang.reflect.Proxy.newProxyInstance(loader, new Class<?>[]{type(name)}, (p, m, args) -> {
            if(m.getName().equals("hashCode"))return System.identityHashCode(p);
            if(m.getName().equals("equals"))return p == args[0];
            if(m.getName().equals("toString"))return "regression-gate";
            return value;
        });
    }
    static Object callback(String name, Action action) throws Exception {
        return java.lang.reflect.Proxy.newProxyInstance(loader, new Class<?>[]{type(name)}, (p,m,args) -> {
            if(m.getName().equals("hashCode"))return System.identityHashCode(p);
            if(m.getName().equals("equals"))return p==args[0];
            if(m.getName().equals("toString"))return "regression-action";
            return action.invoke(args);
        });
    }
    static Object records(Object store) throws Exception {
        Object flow=store.getClass().getMethod("getRecovery").invoke(store);
        return type("kotlinx.coroutines.flow.StateFlow").getMethod("getValue").invoke(flow);
    }
    static List<?> rows(Object target, List<?> groups) throws Exception {
        List<Object> result = new ArrayList<>();
        Method tracks = target.getClass().getMethod("tracksIn",Object.class);
        for(Object group:groups)result.addAll((List<?>)tracks.invoke(target,group));
        return result;
    }
    static List<?> displayed(Object target, Object projection) throws Exception {
        return rows(target,(List<?>)field(projection,"selectableGroups"));
    }
    static Object track(Path path, String id) throws Exception {
        return track(path,id,"Artist","Artist");
    }

    static Object track(Path path, String id, String artist, String albumArtist) throws Exception {
        return track(path,id,artist,albumArtist,false);
    }

    static Object track(Path path, String id, String artist, String albumArtist, boolean fileAddress) throws Exception {
        Constructor<?> ctor = Arrays.stream(type("com.xuncorp.voxzen.data.entity.Track").getConstructors())
            .filter(c -> c.getParameterCount() == 23).findFirst().orElseThrow();
        Class<?>[] types = ctor.getParameterTypes();
        Object[] values = new Object[types.length];
        for(int i=0;i<types.length;i++) {
            values[i]=types[i] == String.class ? "" : types[i] == int.class ? 0 : types[i] == long.class ? 0L :
                types[i] == float.class ? 0f : types[i] == boolean.class ? false : null;
        }
        values[0]=id;values[1]=id.equals("normal")?"Ordinary song":"Whole album";values[2]=artist;values[3]="Album";values[4]=albumArtist;
        values[11]=fileAddress ? "file://"+path.toString() : path.toString();values[12]=true;values[17]=30_000L;
        values[21]=type("com.xuncorp.voxzen.data.entity.ReplayGain").getConstructor().newInstance();
        return ctor.newInstance(values);
    }

    static void verifyMiniPlayerLabelBinding(String placeholder,String artist,String releaseArtist) throws Exception {
        Class<?> layoutType=type("androidx.compose.ui.node.LayoutNode");
        Class<?> textType=type("androidx.compose.foundation.text.modifiers.TextStringSimpleNode");
        Class<?> styleType=type("androidx.compose.ui.text.TextStyle");
        Class<?> localeType=type("androidx.compose.ui.text.intl.LocaleList");
        Class<?> resolverType=type("androidx.compose.ui.text.font.FontFamily$Resolver");
        Object styles=styleType.getField("Companion").get(null);
        Object locales=localeType.getField("Companion").get(null);
        Object style=styles.getClass().getMethod("getDefault").invoke(styles);
        Object locale=locales.getClass().getMethod("getEmpty").invoke(locales);
        Object text=textType.getConstructor(String.class,styleType,resolverType,localeType,
            int.class,boolean.class,int.class,int.class,type("androidx.compose.ui.graphics.ColorProducer"),
            type("kotlin.jvm.internal.DefaultConstructorMarker"))
            .newInstance(placeholder,style,function(resolverType.getName(),null),locale,1,true,1,1,null,null);

        Class<?> bindingType=type("spw.cue.MiniPlayerLabelAnchor$HostTextNode");
        Constructor<?> create=bindingType.getDeclaredConstructor();
        require(create.trySetAccessible(),"Native label binder must be accessible");
        Object binding=create.newInstance();
        Method nodes=(Method)field(binding,"nodes");
        Method visit=(Method)field(binding,"visit");
        require(nodes.getDeclaringClass()==layoutType && nodes.getReturnType()==visit.getDeclaringClass(),
            "The host layout and traversal methods must use the same node chain type");
        Method read=bindingType.getMethod("read",type("androidx.compose.ui.Modifier$Node"));
        Method write=bindingType.getMethod("write",type("androidx.compose.ui.Modifier$Node"),String.class);
        for (Method method:List.of(read,write)) require(method.trySetAccessible(),"Native label method inaccessible");
        require(placeholder.equals(read.invoke(binding,text)),"Expected to read the native placeholder");
        write.invoke(binding,text,artist);
        require(artist.equals(read.invoke(binding,text)),"The resolved album artist must replace the native placeholder");
        write.invoke(binding,text,releaseArtist);
        require(releaseArtist.equals(read.invoke(binding,text)),"A new source's resolved credit must replace the previous artist");
        write.invoke(binding,text,placeholder);
        require(placeholder.equals(read.invoke(binding,text)),"The original label must be restorable");

        var context=type("kotlin.coroutines.EmptyCoroutineContext").getField("INSTANCE").get(null);
        var recomposerType=type("androidx.compose.runtime.Recomposer");
        var recomposer=recomposerType.getConstructor(type("kotlin.coroutines.CoroutineContext")).newInstance(context);
        var compositionType=type("androidx.compose.runtime.CompositionImpl");
        var applier=type("androidx.compose.runtime.Applier");
        var composition=compositionType.getConstructor(type("androidx.compose.runtime.CompositionContext"),applier)
            .newInstance(recomposer,function(applier.getName(),null));
        try {
            var lookup=type("spw.cue.HostMiniPlayerTextKt").getMethod("nativeCompositionComposer",
                type("androidx.compose.runtime.tooling.ObservableComposition"));
            require(type("androidx.compose.runtime.Composer").isInstance(lookup.invoke(null,composition)),
                "The native composition must provide its composer so existing labels can be located");
        } finally {
            try { compositionType.getMethod("dispose").invoke(composition); }
            finally { recomposerType.getMethod("cancel").invoke(recomposer); }
        }
        System.out.println("PASS resolved whole-file credits update and restore the native Compose label");
    }

    static void verifyWholeFileArtist(Object sheet,Method converter,Path audio) throws Exception {
        Class<?> playback=type("spw.cue.HostCurrentPlayback");
        Object current=playback.getConstructor().newInstance();
        Method artist=playback.getMethod("trackArtist",Object.class), albumArtist=playback.getMethod("albumArtist",Object.class);
        Method title=playback.getMethod("title",Object.class);
        Object probe=singleton("spw.cue.LibraryProbe");
        Method fallback=probe.getClass().getMethod("wholeFileArtistFallback",sheet.getClass(),Path.class,
            String.class,String.class,String.class,String.class);
        String placeholder="未知艺术家";
        Object albumOnly=converter.invoke(null,track(audio,"album-only",placeholder,"胡伟立"));
        Object credited=converter.invoke(null,track(audio,"credited","Track Artist","Album Artist"));
        require("Album".equals(playback.getMethod("albumTitle",Object.class).invoke(current,credited)) &&
            "Album Artist".equals(albumArtist.invoke(current,credited)),
            "Album artwork identity must use the album title and album artist, not the changing song artist");
        System.out.println("PASS album artwork metadata independent of track and performer");
        Object unknown=converter.invoke(null,track(audio,"unknown","",""));
        String resolvedAlbum=(String)fallback.invoke(probe,sheet,audio,null,title.invoke(current,albumOnly),
            artist.invoke(current,albumOnly),albumArtist.invoke(current,albumOnly));
        require("胡伟立".equals(resolvedAlbum),"A native unknown-artist placeholder must fall back to the album credit");
        require("Track Artist".equals(artist.invoke(current,credited)) &&
            fallback.invoke(probe,sheet,audio,null,title.invoke(current,credited),
                artist.invoke(current,credited),albumArtist.invoke(current,credited))==null,
            "An existing native track artist must take precedence over the album credit");
        require(fallback.invoke(probe,sheet,audio,null,title.invoke(current,unknown),
            artist.invoke(current,unknown),albumArtist.invoke(current,unknown))==null,
            "A source without a real credit must retain the native unknown-artist label");
        Path release=audio.resolveSibling("成龙&辛晓琪.-.[醉拳Ⅱ 电影原声带].wav");
        Path cue=Files.writeString(audio.resolveSibling("release-credit.cue"),
            "FILE \""+release.getFileName()+"\" WAVE\nTRACK 01 AUDIO\nPERFORMER Guest\nINDEX 01 00:00:00\n");
        Object parser=singleton("spw.cue.CueParser");
        Object releaseSheet=parser.getClass().getMethod("read",Path.class).invoke(parser,cue);
        Object untagged=converter.invoke(null,track(release,"untagged","",""));
        String resolvedRelease=(String)fallback.invoke(probe,releaseSheet,release,null,title.invoke(current,untagged),
            artist.invoke(current,untagged),albumArtist.invoke(current,untagged));
        require("成龙&辛晓琪".equals(resolvedRelease),"An untagged native media item must resolve the explicit release-name credit");
        Object miniText=type("spw.cue.HostMiniPlayerText").getConstructor().newInstance();
        require(((Map<?,?>)field(miniText,"roles")).values().stream().anyMatch(role->((Enum<?>)role).name().equals("ARTIST")),
            "The host mini-player artist label must be a bound text role");
        Method getArtistGroups=miniText.getClass().getDeclaredMethod("getArtistGroups");
        require(getArtistGroups.trySetAccessible() && !((Set<?>)getArtistGroups.invoke(miniText)).isEmpty(),
            "The host mini-player must locate its already-rendered artist text group");
        System.out.println("PASS whole-file artist fallback and existing host artist group");
        verifyMiniPlayerLabelBinding(placeholder,resolvedAlbum,resolvedRelease);
    }

    static void verifyAlbumActionPlacement(Object album,List<?> tracks) throws Exception {
        Method builder=(Method)field(album,"listBuilder");
        builder.setAccessible(true);
        Class<?> scopeType=builder.getParameterTypes()[builder.getParameterCount()-1];
        Method discNumber=(Method)field(album,"discNumber");
        require(discNumber!=null,"Native disc heading binding missing");
        Constructor<?> disc=discNumber.getDeclaringClass().getConstructor(int.class,int.class,long.class);
        Class<?> groupType=((Field)field(album,"entities")).getDeclaringClass();
        Constructor<?> group=groupType.getConstructor(Object.class,List.class);
        Class<?> f0=type("kotlin.jvm.functions.Function0"), f1=type("kotlin.jvm.functions.Function1");
        Class<?> f2=type("kotlin.jvm.functions.Function2"), f3=type("kotlin.jvm.functions.Function3");
        Object unit=type("kotlin.Unit").getField("INSTANCE").get(null);
        Method isDisc=album.getClass().getMethod("isVisibleDiscHeading",Object.class);
        for (List<Integer> numbers:List.of(List.of(1),List.of(0,1,2),List.of(0))) {
            List<Object> groups=new ArrayList<>();
            List<String> ids=new ArrayList<>();
            for (int i=0;i<numbers.size();i++) {
                Object track=tracks.get(i);
                ids.add((String)track.getClass().getMethod("getId").invoke(track));
                groups.add(group.newInstance(disc.newInstance(numbers.get(i),1,30_000L),List.of(track)));
            }
            List<Object[]> replay=new ArrayList<>();
            Object scope=java.lang.reflect.Proxy.newProxyInstance(loader,new Class<?>[]{scopeType},(p,m,a)->{
                replay.add(a.clone());
                return null;
            });
            Object pair=album.getClass().getMethod("recordList",Object.class).invoke(album,scope);
            Object proxy=pair.getClass().getMethod("getFirst").invoke(pair);
            Object recorder=pair.getClass().getMethod("getSecond").invoke(pair);
            Object[] args=new Object[builder.getParameterCount()];
            for (int i=0;i<args.length;i++) {
                if (builder.getParameterTypes()[i]==boolean.class) args[i]=false;
                if (builder.getParameterTypes()[i]==long.class) args[i]=0L;
            }
            args[0]=groups;
            args[args.length-1]=proxy;
            builder.invoke(null,args);
            List<Object[]> original=new ArrayList<>();
            for (Object entry:(List<?>)field(recorder,"entries")) original.add((Object[])field(entry,"args"));
            Method place=recorder.getClass().getMethod("placeAlbumActions",f1,f3,f0);
            place.invoke(recorder,callback(f1.getName(),a->isDisc.invoke(album,a[0])),
                function(f3.getName(),unit),callback(f0.getName(),a->{replay.add(new Object[]{"controls"});return unit;}));
            if (ids.size()==1) {
                recorder.getClass().getMethod("apply",boolean.class,Map.class,f1)
                    .invoke(recorder,false,Map.of(),function(f1.getName(),true));
            } else {
                recorder.getClass().getMethod("applyByTrack",List.class,Set.class,f2,f0,Map.class)
                    .invoke(recorder,ids,Set.of(),function(f2.getName(),unit),function(f0.getName(),unit),Map.of());
            }
            if (numbers.stream().allMatch(n->n==0)) {
                require(replay.size()==original.size()+1 && replay.get(1)[0].equals("controls"),
                    "An unnumbered disc must put the actions above its tracks");
                replay.remove(1);
            }
            require(replay.size()==original.size(),"The native album list must retain its item count");
            boolean wrapped=false;
            for (int i=0;i<original.size();i++) {
                Object[] before=original.get(i), after=replay.get(i);
                if (!wrapped && Boolean.TRUE.equals(isDisc.invoke(album,before[0]))) {
                    require(before.length==3 && after[0]==before[0] && after[1]==before[1] &&
                        after[2]!=before[2] && f3.isInstance(after[2]),"The first visible native disc must gain the actions");
                    wrapped=true;
                } else if (ids.size()==1 && before.length==6) {
                    require(Arrays.equals(Arrays.copyOf(before,5),Arrays.copyOf(after,5)),
                        "Single-disc row metadata must be preserved");
                } else {
                    require(Arrays.equals(before,after),"The other native headers and rows must be replayed unchanged");
                }
            }
            require(wrapped==numbers.stream().anyMatch(n->n!=0),"Disc heading decoration count");

            // Replay the actual host rows with one removed source. No live library writes.
            replay.clear();
            Object hiddenPair=album.getClass().getMethod("recordList",Object.class).invoke(album,scope);
            Object hiddenRecorder=hiddenPair.getClass().getMethod("getSecond").invoke(hiddenPair);
            args[args.length-1]=hiddenPair.getClass().getMethod("getFirst").invoke(hiddenPair);
            builder.invoke(null,args);
            if (ids.size()==1) {
                hiddenRecorder.getClass().getMethod("apply",boolean.class,Map.class,f1)
                    .invoke(hiddenRecorder,true,Map.of(),function(f1.getName(),true));
            } else {
                hiddenRecorder.getClass().getMethod("applyByTrack",List.class,Set.class,f2,f0,Map.class)
                    .invoke(hiddenRecorder,ids,Set.of(ids.getFirst()),function(f2.getName(),unit),
                        callback(f0.getName(),a->{throw new AssertionError("Unexpected album fallback");}),Map.of());
            }
            List<Object> remaining=new ArrayList<>();
            for (Object[] row:replay) {
                if (row.length!=6) continue;
                Method keyAt=f1.getMethod("invoke",Object.class);
                for (int n=0;n<(Integer)row[0];n++) remaining.add(keyAt.invoke(row[1],n));
            }
            require(remaining.equals(ids.subList(1,ids.size())), "Unexpected native rows after removal: "+remaining);
        }
        System.out.println("PASS real single and multi-disc album lists omit the removed physical row and retain its neighbors");
        System.out.println("PASS album actions wrap only the first visible native disc heading, with an unnumbered fallback");
    }

    static void verifyAlbumNote(Object catalog,Object cover,Method body,boolean grid) throws Exception {
        Method discover=Arrays.stream(cover.getClass().getMethods()).filter(m ->
            m.getName().startsWith("albumNoteSite") && Arrays.equals(m.getParameterTypes(),new Class<?>[]{Method.class}))
            .findFirst().orElseThrow();
        Object pair=discover.invoke(cover,body);
        boolean alpha=Arrays.stream(type("com.xuncorp.voxzen.image.AudioCoverImageKt").getMethods())
            .anyMatch(m->m.getName().equals("shouldShowCoverPlaceholder"));
        if(!alpha) {
            require(pair==null,"Legacy host should keep its original image hook");
            return;
        }
        Class<?> caller=(Class<?>)pair.getClass().getMethod("getFirst").invoke(pair);
        Method icon=(Method)pair.getClass().getMethod("getSecond").invoke(pair);
        String marker=grid?"(AlbumCover.kt:":"(AlbumContentScreen.kt:";
        try(var stream=caller.getResourceAsStream("/"+caller.getName().replace('.','/')+".class")){
            require(new String(stream.readAllBytes(),java.nio.charset.StandardCharsets.ISO_8859_1).contains(marker),
                "Icon caller must be specific to this album surface");
        }
        Class<?> composer=type("androidx.compose.runtime.Composer");
        Object receiver=hookResolver(catalog);
        Method resolve=Arrays.stream(receiver.getClass().getMethods())
            .filter(m->Arrays.equals(m.getParameterTypes(),new Class<?>[]{String.class,String.class,String.class,List.class}))
            .findFirst().orElseThrow();
        Object site=resolve.invoke(receiver,icon.getDeclaringClass().getName(),icon.getName(),caller.getName(),
            Arrays.stream(icon.getParameterTypes()).takeWhile(t->t!=composer).map(Class::getName).toList());
        Method resolved=(Method)Arrays.stream(site.getClass().getMethods()).filter(m->m.getReturnType()==Method.class && m.getParameterCount()==0)
            .findFirst().orElseThrow().invoke(site);
        require(resolved.equals(icon),"Album placeholder callback must match the native SaltUI painter icon");
        System.out.println("PASS "+(grid?"grid":"detail")+" dedicated album placeholder in real Workshop Compose resolver");
    }

    static void verifyArtistInitial(Object catalog,Object cover,Method entry) throws Exception {
        Method locate=Arrays.stream(cover.getClass().getMethods()).filter(m ->
            m.getName().startsWith("artistInitialSite") && Arrays.equals(m.getParameterTypes(),new Class<?>[]{Method.class}))
            .findFirst().orElseThrow();
        Method text=(Method)locate.invoke(cover,entry);
        Method adapterMethod=Arrays.stream(cover.getClass().getMethods()).filter(m ->
            m.getName().startsWith("portraitAdapter") && Arrays.equals(m.getParameterTypes(),new Class<?>[]{Method.class}))
            .findFirst().orElseThrow();
        Object adapter=adapterMethod.invoke(cover,entry);
        boolean alpha=Arrays.stream(type("com.xuncorp.voxzen.image.AudioCoverImageKt").getMethods())
            .anyMatch(m->m.getName().equals("shouldShowCoverPlaceholder"));
        if(!alpha) {
            require(text==null,"1.20 should keep its image-level portrait hook");
            require(adapter==null,"Legacy artist images must not use Alpha cover models");
            return;
        }
        Class<?> composer=type("androidx.compose.runtime.Composer");
        Object receiver=hookResolver(catalog);
        Method resolve=Arrays.stream(receiver.getClass().getMethods())
            .filter(m->Arrays.equals(m.getParameterTypes(),new Class<?>[]{String.class,String.class,String.class,List.class}))
            .findFirst().orElseThrow();
        Class<?> caller=entry.getDeclaringClass();
        require(caller.getName().equals(field(cover,"artistCaller")),"Artist caller mismatch");
        var parameters=Arrays.stream(text.getParameterTypes()).takeWhile(t->t!=composer).map(Class::getName).toList();
        require(parameters.size()==17,"Artist placeholder must pass 17 arguments");
        Object site=resolve.invoke(receiver,text.getDeclaringClass().getName(),text.getName(),caller.getName(),parameters);
        Method resolved=(Method)Arrays.stream(site.getClass().getMethods()).filter(m->m.getReturnType()==Method.class && m.getParameterCount()==0)
            .findFirst().orElseThrow().invoke(site);
        require(resolved.equals(text),"Native artist initial text binding mismatch");
        System.out.println("PASS artist initial Text, native default flags and dedicated Workshop caller");
        require(adapter!=null,"Missing outer artist image adapter");
        List<?> owners=(List<?>)catalog.getClass().getMethod("callersOf",Method.class).invoke(catalog,entry);
        boolean listBound=false;
        for(Object o:owners) {
            Class<?> owner=(Class<?>)o;
            if(owner==caller)continue;
            Object entrySite=resolve.invoke(receiver,caller.getName(),entry.getName(),owner.getName(),
                Arrays.stream(entry.getParameterTypes()).takeWhile(t->t!=composer).map(Class::getName).toList());
            Method bound=(Method)Arrays.stream(entrySite.getClass().getMethods()).filter(m->m.getReturnType()==Method.class && m.getParameterCount()==0)
                .findFirst().orElseThrow().invoke(entrySite);
            require(bound.equals(entry),"Wrong ArtistCoverImage binding");
            try(var stream=owner.getResourceAsStream("/"+owner.getName().replace('.','/')+".class")){
                listBound |= new String(stream.readAllBytes(),java.nio.charset.StandardCharsets.ISO_8859_1).contains("(ArtistItem.kt:");
            }
        }
        require(listBound,"Missed the artist list item");
        Object modelFactory=field(adapter,"model");
        Class<?> artist=type("com.xuncorp.voxzen.data.entity.Artist");
        Object raw=artist.getConstructor(String.class,boolean.class,String.class,long.class,int.class,
            String.class,String.class,boolean.class,boolean.class).newInstance("Artist",false,"",123L,5,"","",true,false);
        Object wrapper=entry.getParameterTypes()[0].getConstructor(artist,long.class).newInstance(raw,456L);
        Object model=type("kotlin.jvm.functions.Function2").getMethod("invoke",Object.class,Object.class)
            .invoke(modelFactory,wrapper,raw);
        Class<?> coverModel=type("com.xuncorp.voxzen.image.AudioCover");
        require(coverModel.isInstance(model) && "Artist".equals(coverModel.getMethod("getKind").invoke(model).toString())
            && (int)coverModel.getMethod("getCoverRevision").invoke(model)==5
            && (long)coverModel.getMethod("component2").invoke(model)==123L
            && (long)coverModel.getMethod("component3").invoke(model)==456L,"Lost artist cover provenance");
        Method size=(Method)field(adapter,"size");
        require(size.invoke(null,60,60)!=null,"Native portrait size unavailable");
        System.out.println("PASS ArtistItem -> ArtistCoverImage, native sizing and cover metadata");
    }

    static void verifyAlbumEntities(Object catalog, Object cover, Method body) throws Exception {
        Class<?> album=type("com.xuncorp.voxzen.data.entity.Album");
        Class<?> artist=type("com.xuncorp.voxzen.data.entity.Artist");
        Object rawAlbum=album.getConstructor(String.class,String.class,String.class,long.class,int.class,
            int.class,String.class,boolean.class,int.class).newInstance("Two discs","Demo","demo.wav",901L,7,2013,"",true,2);
        Object rawArtist=artist.getConstructor(String.class,boolean.class,String.class,long.class,int.class,
            String.class,String.class,boolean.class,boolean.class).newInstance("Demo",true,"",11L,2,"","",true,false);
        Object factory=type("spw.cue.CatalogEntityBinding").getField("Companion").get(null);
        Object ui=cover.getClass().getField("Companion").get(null);
        for (boolean grid:List.of(true,false)) {
            String marker=grid?"AlbumCover (AlbumCover.kt:":"ArtistCoverImage (ArtistCoverImage.kt:";
            Class<?> owner=type((String)field(cover,grid?"gridCaller":"artistCaller"));
            Method entry=(Method)ui.getClass().getMethod("catalogEntry",Class.class,String.class,List.class)
                .invoke(ui,owner,marker,grid?List.of(boolean.class):List.of());
            if(grid) verifyAlbumNote(catalog,cover,entry,true);
            else verifyArtistInitial(catalog,cover,entry);
            Class<?> model=entry.getParameterTypes()[0];
            Class<?> entity=grid?album:artist;
            Object data=grid?rawAlbum:rawArtist;
            Object binding=factory.getClass().getMethod("resolve",Class.class,Class.class).invoke(factory,model,entity);
            Object instance=model==entity?data:model.getConstructor(entity,long.class).newInstance(data,785L);
            require(binding.getClass().getMethod("read",Object.class).invoke(binding,instance)==data,"Lost cover metadata");
            List<?> callers=(List<?>)catalog.getClass().getMethod("callersOf",Method.class).invoke(catalog,entry);
            require(!callers.isEmpty(),"Missing catalog context callers");
            for(Object caller:callers) catalog.getClass().getMethod("requireSingleCall",Class.class,Method.class).invoke(catalog,caller,entry);
            System.out.println("PASS "+(grid?"album card":"artist portrait")+" context, entity and "+callers.size()+" call sites");
        }
        Object companion=type("spw.cue.AlbumHeaderStatistics").getField("Companion").get(null);
        Object stats=companion.getClass().getMethod("create",Method.class).invoke(companion,body);
        Constructor<?> init=(Constructor<?>)field(stats,"stateConstructor");
        List<?> readers=(List<?>)field(stats,"stateReaders");
        Class<?> model=init.getParameterTypes()[0];
        Object before=model==album?rawAlbum:model.getConstructor(album,long.class).newInstance(rawAlbum,785L);
        List<?> groups=new ArrayList<>();
        Object state=init.newInstance(before,groups,true,6284000L);
        Object display=stats.getClass().getMethod("stateWithCount",Object.class,int.class).invoke(stats,state,26);
        Object after=((Method)readers.get(0)).invoke(display);
        Object binding=field(stats,"binding");
        Object updated=binding.getClass().getMethod("read",Object.class).invoke(binding,after);
        require(album.getMethod("getTrackCount").invoke(rawAlbum).equals(2) &&
            album.getMethod("getTrackCount").invoke(updated).equals(26),"Only the projected header should show 26 tracks");
        for(String name:List.of("getTitle","getArtist","getCover","getCoverModifiedTime","getCoverRevision","getYear","getAbout","isFavorite"))
            require(Objects.equals(album.getMethod(name).invoke(rawAlbum),album.getMethod(name).invoke(updated)),"Changed "+name);
        require(((Method)readers.get(1)).invoke(display)==groups && ((Method)readers.get(2)).invoke(display).equals(true)
            && ((Method)readers.get(3)).invoke(display).equals(6284000L),"Lost header groups or duration");
        if (model!=album) require(after.equals(model.getConstructor(album,long.class).newInstance(updated,785L)),
            "Lost cover wrapper metadata");
        System.out.println("PASS raw album 2 -> display 26 without changing cover metadata or original state");
    }

    static void verifyArtistCredits(Object catalog, Object artist, Object search, Object song, Object page, Path folder) throws Exception {
        if (!Boolean.TRUE.equals(search.getClass().getMethod("getByResult").invoke(search))) return;
        Class<?> owner=((Method)artist.getClass().getMethod("getStateGetter").invoke(artist)).getDeclaringClass();
        Class<?> binding=type("spw.cue.ArtistCreditBinding");
        Object companion=binding.getField("Companion").get(null);
        Object target=companion.getClass().getMethod("resolve",Class.class).invoke(companion,owner);
        Class<?> panelClass=type("spw.cue.ArtistListPanel");
        Object panel=panelClass.getConstructor().newInstance();
        Method getter=(Method)panelClass.getMethod("getGetter").invoke(panel);
        verifyHookRegistration(catalog,getter);
        Object mode=((Field)field(panel,"sort")).getType().getEnumConstants()[0];
        Method build=panelClass.getMethod("build",List.class,Object.class,String.class);
        Method entries=panelClass.getMethod("entries",Object.class,song.getClass());
        Method count=panelClass.getMethod("count",Object.class);
        Path dir=Files.createDirectory(folder.resolve("artist-credit"));
        List<Object> sources=new ArrayList<>();
        Constructor<?> entry=type("spw.cue.CueSongSource").getConstructor(Object.class,String.class,Path.class);
        for (int disc=1;disc<=3;disc++) {
            String base="Test CD"+disc;
            Path wav=Files.createFile(dir.resolve(base+".wav"));
            Files.writeString(dir.resolve(base+".cue"),"PERFORMER \"Sample Artist\"\nTITLE \"Test\"\nFILE \""+base+
                ".wav\" WAVE\n TRACK 01 AUDIO\n  TITLE \"Repeated title\"\n  INDEX 01 00:00:00\n"+
                " TRACK 02 AUDIO\n  TITLE \"Other\"\n  PERFORMER \""+(disc==3?"Another":"Sample Artist")+"\"\n  INDEX 01 00:10:00\n");
            sources.add(entry.newInstance(track(wav,base,"",""),base,wav));
        }
        Method scan=type("spw.cue.NativeArtistCreditsKt").getMethod("cueCreditIndex",List.class,Set.class,
            type("kotlin.jvm.functions.Function1"),type("kotlin.jvm.functions.Function0"));
        Map<?,?> index=(Map<?,?>)scan.invoke(null,sources,Set.of(),function("kotlin.jvm.functions.Function1",30_000L),
            function("kotlin.jvm.functions.Function0",true));
        Object credit=index.get("sample artist");
        require(index.size()==1 && credit!=null && ((List<?>)field(credit,"sources")).size()==2,"Uncredited or mixed disc was assigned incorrectly");
        Method append=binding.getMethod("append",List.class,Map.class);
        List<?> list=(List<?>)append.invoke(target,List.of(),index);
        require(list.size()==1 && append.invoke(target,list,index)==list,"Duplicate artist record");
        List<Object> existing=new ArrayList<>();
        for(int i=1;i<=7;i++) existing.add(binding.getMethod("item",String.class).invoke(target,"Artist "+i));
        Object loaded=build.invoke(panel,existing,mode,"");
        List<?> nativeRows=(List<?>)entries.invoke(panel,loaded,song);
        List<?> updated=(List<?>)append.invoke(target,nativeRows,index);
        Object combined=panelClass.getMethod("regroup",Object.class,List.class,String.class).invoke(panel,loaded,updated,"");
        require(count.invoke(panel,combined).equals(8) && count.invoke(panel,loaded).equals(7),"Loaded artist screen not merged");
        require(count.invoke(panel,build.invoke(panel,updated,mode,"Sample")).equals(1),"Artist name search failed");
        require(count.invoke(panel,build.invoke(panel,updated,mode,"absent")).equals(0),"Unrelated search leaked a credit");
        Class<?> detailClass=type("spw.cue.CreditDetail");
        Object detail=detailClass.getConstructors()[0].newInstance(target,song,credit,List.of(),"");
        Object input=detailClass.getMethod("search",List.class,type("spw.cue.ArtistSongSearch")).invoke(detail,List.of(),null);
        List<?> tracks=(List<?>)field(input,"tracks");
        require(tracks.size()==2,"Missing a disc");
        Object query=type("spw.cue.ArtistSongSearch").getConstructor(List.class,String.class).newInstance(tracks,"");
        Object expanded=page.getClass().getMethod("projectArtistSearch",search.getClass(),query.getClass(),boolean.class,Set.class)
            .invoke(page,search,query,true,Set.of());
        require(displayed(song,field(expanded,"groups")).size()==4,"Cross-disc duplicate titles lost");
        Object virtual=artist.getClass().getMethod("creditState",Object.class,detailClass,expanded.getClass())
            .invoke(artist,new Object(),detail,expanded);
        List<?> virtualGroups=(List<?>)artist.getClass().getMethod("groups",Object.class).invoke(artist,virtual);
        require(displayed(song,virtualGroups).size()==4,"Missing native artist did not receive tracks");
        System.out.println("PASS loaded artist page 7 to 8, host grouping and search, missing artist detail, mixed disc and duplicate titles");
    }

    public static void main(String[] args) throws Exception {
        require(args.length==2,"Usage: HostRegressionGate.java PLUGIN_JAR HOST_ARCHIVE");
        Path plugin=Path.of(args[0]).toAbsolutePath(), host=Path.of(args[1]).toAbsolutePath();
        require(Files.isRegularFile(plugin) && Files.isRegularFile(host),"Plugin and host archive must exist");
        try(URLClassLoader isolated=new URLClassLoader(new URL[]{plugin.toUri().toURL(),host.toUri().toURL()},ClassLoader.getPlatformClassLoader())) {
            loader=isolated;
            require(type("com.xuncorp.spw.workshop.api.WorkshopApi$Playback").getMethod("isPlaying").getReturnType()==boolean.class,
                "The gate requires the SPW 1.20.0 Workshop playback interface");
            require(Arrays.stream(type("com.moriafly.salt.ui.popup.PopupActionMenuKt").getDeclaredMethods())
                .anyMatch(method -> method.getName().startsWith("PopupActionMenu")),
                "The gate requires the SaltUI menu provided by SPW 1.20.0");
            Object catalog=singleton("spw.cue.HostCatalog");
            catalog.getClass().getMethod("prepare").invoke(catalog);
            Object ui=singleton("spw.cue.HostUiCompatibility");
            Object selectedUi=ui.getClass().getMethod("requireBinding").invoke(ui);
            Object dynamic=ui.getClass().getMethod("inspect",boolean.class).invoke(ui,false);
            Object checked=dynamic.getClass().getMethod("getBinding").invoke(dynamic);
            require(checked!=null, "Dynamic UI compatibility check failed: "+dynamic);
            for (String key : List.of("getColumn","getBuilder")) {
                Method read=selectedUi.getClass().getMethod(key);
                require(read.invoke(selectedUi).equals(read.invoke(checked)),"UI binding mismatch: "+key);
            }
            System.out.println("PASS selected and dynamic UI bindings agree, profile="+
                selectedUi.getClass().getMethod("getKnown").invoke(selectedUi));
            verifyNativeAlbumText(catalog);
            verifySaltUiBindings(plugin);
            nativeRowPalette();
            verifyQueueSnapshots();
            for (String binding:List.of("HostCurrentPlayback","HostLyricsReload","HostCueQueue","HostMiniSeekbar","HostMiniPlayerText",
                    "PlaybackCoverFallback$HostArtwork","NativeMiniPlayerCue$HostAlbumRow")) {
                Constructor<?> constructor=type("spw.cue."+binding).getDeclaredConstructor();
                require(constructor.trySetAccessible(),"Host binding must be accessible: "+binding);
                constructor.newInstance();
            }
            System.out.println("PASS playback state, lyrics reload, mini player progress and cover bindings");
            Object album=resolve("spw.cue.AlbumHookTarget");
            require(album.getClass().getMethod("getCover").invoke(album)!=null,"Album cover binding missing");
            require(album.getClass().getMethod("getPlayback").invoke(album)!=null,"Album playback binding missing");
            Object cover=album.getClass().getMethod("getCover").invoke(album);
            Method image=(Method)cover.getClass().getMethod("getRender").invoke(cover);
            Class<?> coverOwner=type("com.xuncorp.voxzen.service.PlaybackService").getDeclaredField("imageBitmapOwner").getType();
            Class<?> playbackMonitor=type("com.xuncorp.voxzen.service.PlaybackMonitor");
            Class<?> serviceClass=type("com.xuncorp.voxzen.service.PlaybackService");
            boolean tiered=Arrays.stream(serviceClass.getDeclaredFields()).noneMatch(f -> f.getName().equals("imageBitmapOwnerLock"));
            if (tiered) require(serviceClass.getDeclaredField("imageDecodeMutex").getType().getName().equals("kotlinx.coroutines.sync.Mutex"),
                "Missing decoder mutex on tiered cover pipeline");
            Class<?> monitorKt=type(playbackMonitor.getName()+"Kt");
            Method publishCover=tiered ?
                monitorKt.getMethod("updateImageBitmap",playbackMonitor,coverOwner,String.class,boolean.class) :
                monitorKt.getMethod("updateImageBitmap",playbackMonitor,coverOwner,String.class);
            require(publishCover.getReturnType()==void.class,"Cover transition needs the native void publication point");
            Class<?> info=type("org.jetbrains.skia.ImageInfo");
            Class<?> bitmap=type("org.jetbrains.skia.Bitmap");
            bitmap.getConstructor();
            coverOwner.getConstructor(bitmap);
            require(type("com.xuncorp.voxzen.service.PlaybackCoverContent").getMethod("getBitmap").getReturnType()==coverOwner,
                "Native cover events must carry the host bitmap owner");
            require(bitmap.getMethod("installPixels",info,byte[].class,int.class).getReturnType()==boolean.class &&
                info.getField("Companion").getType().getMethod("makeS32",int.class,int.class,
                    type("org.jetbrains.skia.ColorAlphaType")).getReturnType()==info, "Playback cover pixel bindings");
            System.out.println("PASS native cover ownership and prepared Skia pixel upload");
            Class<?> data=type("org.jetbrains.skia.Data");
            Class<?> codec=type("org.jetbrains.skia.Codec");
            require(data.getField("Companion").getType().getMethod("makeFromBytes",byte[].class,int.class,int.class).getReturnType()==data &&
                codec.getField("Companion").getType().getMethod("makeFromData",data).getReturnType()==codec &&
                codec.getMethod("getWidth").getReturnType()==int.class && codec.getMethod("getHeight").getReturnType()==int.class &&
                bitmap.getMethod("allocPixels",info).getReturnType()==boolean.class &&
                codec.getMethod("readPixels",bitmap).getReturnType()==codec &&
                bitmap.getMethod("readPixels",info,int.class,int.class,int.class).getReturnType()==byte[].class,
                "Scaled JPEG codec bindings");
            System.out.println("PASS scaled external JPEG decoder bindings");
            Object artworkPainter = singleton("spw.cue.HostPlaybackPainter");
            Method draw = (Method)artworkPainter.getClass().getMethod("resolve").invoke(artworkPainter);
            verifyHookRegistration(catalog,draw);
            require(type("androidx.compose.ui.awt.ComposeWindow").getMethod("getRenderApi").getReturnType().isEnum(),
                "The rendering backend must come from the actual Compose window");
            System.out.println("PASS OpenGL playback painter resolution and real Workshop draw hook binding");
            verifyHookRegistration(catalog,publishCover);
            System.out.println("PASS playback cover notification accepts the Workshop hook");
            // Isolated host archive. Exercise notification delivery without allocating a GPU image.
            Object receiver=playbackMonitor.getField("INSTANCE").get(null);
            if (tiered) publishCover.invoke(null,receiver,null,"cue-regression",false);
            else publishCover.invoke(null,receiver,null,"cue-regression");
            Object events=monitorKt.getMethod("getCoverContent",playbackMonitor).invoke(null,receiver);
            List<?> replay=(List<?>)type("kotlinx.coroutines.flow.SharedFlow").getMethod("getReplayCache").invoke(events);
            Object latest=replay.getLast();
            require("cue-regression".equals(latest.getClass().getMethod("getSourceId").invoke(latest)) &&
                latest.getClass().getMethod("getBitmap").invoke(latest)==null,"Empty cover event lost its source ID");
            System.out.println("PASS native cover event replay preserves source identity on clear");
            Object headerBinding=field(cover,"albumHeader");
            require(headerBinding!=null,"Missing detail header binding");
            Method headerEntry=(Method)field(headerBinding,"entry");
            Method headerBody=(Method)field(headerBinding,"body");
            verifyAlbumEntities(catalog,cover,headerBody);
            verifyAlbumNote(catalog,cover,headerBody,false);
            Method singleCall=catalog.getClass().getMethod("requireSingleCall",Class.class,Method.class);
            singleCall.invoke(catalog,headerEntry.getDeclaringClass(),image);
            singleCall.invoke(catalog,(Class<?>)field(headerBinding,"decorator"),headerEntry);
            List<?> headerCode=(List<?>)catalog.getClass().getMethod("code",Method.class).invoke(catalog,headerBody);
            Object defaults=type("spw.cue.NativeCoverFallback").getField("Companion").get(null);
            int computed=(int)defaults.getClass().getMethod("coverDefaults",Object.class,Object.class)
                .invoke(defaults,tiered?null:new Object(),new Object());
            boolean foundMask=false;
            for(int i=1;i<headerCode.size();i++) {
                if(headerCode.get(i) instanceof InvokeInstruction call && call.name().stringValue().equals("AudioCoverImage")
                    && headerCode.get(i-1) instanceof java.lang.classfile.instruction.ConstantInstruction constant) {
                    require(Objects.equals(constant.constantValue(),computed),"Lost native album loader default flag");
                    foundMask=true;
                }
            }
            require(foundMask,"No album image call with a verified default mask");
            System.out.println("PASS album detail header binding, two call sites and actual default mask "+computed);
            if (tiered) {
                Class<?> contentType=type("com.xuncorp.voxzen.service.PlaybackCoverContent");
                var artworkCtor=type("spw.cue.PlaybackCoverFallback$HostArtwork").getDeclaredConstructor();
                artworkCtor.setAccessible(true);
                require(field(artworkCtor.newInstance(),"relay")!=null,"Alpha cover event stream not verified");
                Method getKey=contentType.getMethod("getArtworkKey");
                Object identityKey=getKey.invoke(latest);
                Object linked=contentType.getConstructor(String.class,coverOwner,Object.class).newInstance("other-disc",null,identityKey);
                require(getKey.invoke(linked)==identityKey && "other-disc".equals(contentType.getMethod("getSourceId").invoke(linked)),
                    "Cross-disc key must be independent of source identity");
                System.out.println("PASS Alpha artwork key and source ID, verified cover event stream");
            }
            for(String name:List.of("gridCaller","artistCaller","songCaller")) {
                String caller=(String)field(cover,name);
                require(caller!=null,"Missing cover caller: "+name);
                catalog.getClass().getMethod("requireSingleCall",Class.class,Method.class).invoke(catalog,type(caller),image);
            }
            require(field(cover,"platformPath")!=null,"Cover audio-path conversion missing");
            Object song=resolve("spw.cue.SongHookTarget");
            Method nativeList=(Method)song.getClass().getMethod("getNativeList").invoke(song);
            Object songSelection=song.getClass().getMethod("getSelection").invoke(song);
            require(songSelection!=null,"Songs multi-select binding missing");
            verifyCueRowNativeMenuRequest(song,songSelection);
            verifySongsLocate(catalog,nativeList);
            verifySongRowInput(song);
            Object companion=type("spw.cue.ArtistSongTarget").getField("Companion").get(null);
            Object artist=companion.getClass().getMethod("resolve",Method.class).invoke(companion,nativeList);
            require(artist!=null,"Artist Songs binding missing");
            verifyHookRegistration(catalog,(Method)artist.getClass().getMethod("getStateGetter").invoke(artist));
            Class<?> artistSearchType=type("spw.cue.ArtistSongSearchBinding");
            Object search=artist.getClass().getMethod("getSearch").invoke(artist);
            require(search!=null,"Artist search producer binding missing");
            verifyHookRegistration(catalog,(Method)artistSearchType.getMethod("getProducer").invoke(search));
            for (Object start : (List<?>)song.getClass().getMethod("orderedStartCallbacks").invoke(song)) {
                verifyHookRegistration(catalog,(Method)start);
            }
            Object albumEnd=singleton("spw.cue.HostPlaybackEnd");
            Object albumEndBinding=albumEnd.getClass().getMethod("resolve").invoke(albumEnd);
            Method finish=(Method)albumEndBinding.getClass().getMethod("getFinish").invoke(albumEndBinding);
            verifyHookRegistration(catalog,finish);
            verifyHookRegistration(catalog,(Method)albumEndBinding.getClass().getMethod("getPeek").invoke(albumEndBinding));
            System.out.println("PASS Artist Songs search and album end hooks accepted by Salt Player's actual Hook resolver");
            List<?> taskbarMarkers=(List<?>)catalog.getClass().getMethod("candidates",String.class)
                .invoke(catalog,"Failed to update taskbar progress");
            if (host.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".dll") || !taskbarMarkers.isEmpty()) {
                Object taskbar=singleton("spw.cue.HostTaskbarProgress");
                Method progress=(Method)taskbar.getClass().getMethod("resolve").invoke(taskbar);
                require(Arrays.equals(progress.getParameterTypes(),new Class<?>[]{boolean.class,long.class,long.class}),
                    "Windows taskbar playback progress binding missing");
                System.out.println("PASS Windows taskbar progress binding");
            }
            song.getClass().getMethod("probeFilter").invoke(song);
            song.getClass().getMethod("probeList").invoke(song);
            System.out.println("PASS host bindings: main Songs, Artist Songs, Album Details, playback");

            Path folder=Files.createTempDirectory("cue-host-regression-");
            try {
                Path audio=Files.write(folder.resolve("album.wav"),new byte[]{0});
                Path ordinary=Files.write(folder.resolve("ordinary.wav"),new byte[]{0});
                Path cue=Files.writeString(folder.resolve("album.cue"),
                    "FILE album.wav WAVE\nTRACK 01 AUDIO\nTITLE First\nINDEX 01 00:00:00\nTRACK 02 AUDIO\nTITLE Second\nINDEX 01 00:10:00\n");
                Object parser=singleton("spw.cue.CueParser");
                Object sheet=parser.getClass().getMethod("read",Path.class).invoke(parser,cue);
                List<?> endingCueTracks=(List<?>)sheet.getClass().getMethod("getTracks").invoke(sheet);
                albumEndThroughHostFrame(Files.createDirectory(folder.resolve("album-end-plugins")),albumEnd,finish,audio,endingCueTracks);
                if (!taskbarMarkers.isEmpty()) {
                    taskbarProgressThroughHostFrame(Files.createDirectory(folder.resolve("host-plugins")),endingCueTracks);
                    verifyWindowsCueMedia(catalog,Files.createDirectory(folder.resolve("windows-media")),endingCueTracks);
                }
                Object source=track(audio,"source"), normal=track(ordinary,"normal");
                verifyAlbumActionPlacement(album,List.of(source,normal,track(ordinary,"third")));
                Object playback=album.getClass().getMethod("getPlayback").invoke(album);
                Class<?> mediaItem=type("com.xuncorp.spw.workshop.api.PlaybackExtensionPoint$MediaItem");
                Object libraryItem=mediaItem.getConstructor(String.class,String.class,String.class,String.class,String.class,
                    String.class,int.class,String.class,int.class,long.class,boolean.class,boolean.class)
                    .newInstance("Whole album","Artist","Album","Artist",audio.toString(),"source",0,"",0,30_000L,false,true);
                Method librarySource=playback.getClass().getDeclaredMethod("librarySource",mediaItem);
                librarySource.setAccessible(true);
                Object windowMedia=field(librarySource.invoke(playback,libraryItem),"media");
                Method converter=(Method)catalog.getClass().getMethod("getMediaConverter").invoke(catalog);
                verifyWholeFileArtist(sheet,converter,audio);
                Object convertedMedia=converter.invoke(null,source);
                for (Method property:windowMedia.getClass().getDeclaredMethods()) {
                    if (property.getParameterCount()==0 && property.getReturnType()==String.class &&
                        !Modifier.isStatic(property.getModifiers()) && !property.getName().equals("toString")) {
                        require(Objects.equals(property.invoke(windowMedia),property.invoke(convertedMedia)),
                            "The window must hand the host the same native media fields as album playback");
                    }
                }
                System.out.println("PASS window playback builds the same native media as album playback");
                Constructor<?> group=(Constructor<?>)field(song,"group");
                List<?> originals=List.of(group.newInstance("A",List.of(source,normal)));
                Class<?> pageType=type("spw.cue.NativeSongCue");
                Constructor<?> ctor=Arrays.stream(pageType.getConstructors()).filter(c -> c.getParameterCount()==6).findFirst().orElseThrow();
                Object diagnostics=type("spw.cue.SongPageDiagnostics").getConstructor().newInstance();
                Object page=ctor.newInstance(song,function("kotlin.jvm.functions.Function0",false),
                    function("kotlin.jvm.functions.Function0",true),diagnostics,null,function("kotlin.jvm.functions.Function2",null));
                verifyArtistCredits(catalog,artist,search,song,page,folder);
                verifyNativeMixedMenu(catalog,songSelection,folder);
                verifyCtrlAWithHiddenWhole(catalog,song,page,source,normal,songSelection,folder);
                wholeSongThroughHostFrame(Files.createDirectory(folder.resolve("whole-song-plugins")),song,page,source,originals,null);
                Constructor<?> songState=(Constructor<?>)field(song,"songState");
                Object sort=songState.getParameterTypes()[3].getEnumConstants()[0];
                Object lateStore=type("spw.cue.SongVisibility").getConstructor(Path.class)
                    .newInstance(folder.resolve("late-song-visibility").resolve("song-visibility.txt"));
                boolean[] hideWhole={false};
                Object latePage=ctor.newInstance(song,callback("kotlin.jvm.functions.Function0",a->hideWhole[0]),
                    function("kotlin.jvm.functions.Function0",true),type("spw.cue.SongPageDiagnostics").getConstructor().newInstance(),
                    lateStore,function("kotlin.jvm.functions.Function2",null));
                verifyAlreadyLoadedSongs(folder,song,latePage,sort,lateStore,hideWhole);
                for(boolean continuous:List.of(false,true)) for(boolean drop:List.of(false,true))
                    verifyTwelveSongReimport(folder,song,ctor,sort,drop,continuous,false,false);
                for(boolean drop:List.of(false,true)) verifyTwelveSongReimport(folder,song,ctor,sort,drop,true,true,false);
                verifyTwelveSongReimport(folder,song,ctor,sort,false,true,false,true);
                verifyTwelveSongReimport(folder,song,ctor,sort,false,true,false,true,true);
                Object grouped=song.getClass().getMethod("filterTracks",List.class,Object.class,boolean.class,String.class)
                    .invoke(song,List.of(source,normal),sort,false,"");
                List<?> artistGroups=(List<?>)song.getClass().getMethod("groupEntities",Object.class).invoke(song,grouped);
                verifyWholeWaveCoverRows(Files.createDirectory(folder.resolve("whole-wave-artwork-plugins")),song,page,artistGroups,source);
                artistStateThroughHostFrame(Files.createDirectory(folder.resolve("artist-plugins")),artist,song,page,artistGroups,source);
                Method project=pageType.getMethod("projectArtistGroups",List.class,boolean.class,Set.class);
                Object expanded=field(project.invoke(page,originals,false,Set.of()),"groups");
                require(displayed(song,expanded).size()==4,"Artist Songs must retain whole audio and show both CUE tracks plus ordinary song");
                Object hidden=field(project.invoke(page,originals,true,Set.of()),"groups");
                require(Boolean.TRUE.equals(field(hidden,"artistPage")),"Artist rows must render without first mounting main Songs");
                List<?> tracks=displayed(song,hidden);
                require(tracks.size()==3,"Hiding whole audio must retain two CUE tracks and ordinary song");
                retainedSongsOrder(hookRegistrar(Files.createDirectory(folder.resolve("songs-plugins"))),
                    page,group,hidden,tracks,normal);
                Method title=type("com.xuncorp.voxzen.data.entity.Track").getMethod("getTitle");
                require(title.invoke(tracks.get(0)).equals("First") && title.invoke(tracks.get(1)).equals("Second"),"CUE titles/order lost");
                Class<?> searchInput=type("spw.cue.ArtistSongSearch");
                Method searchProject=pageType.getMethod("projectArtistSearch",artistSearchType,searchInput,boolean.class,Set.class);
                Constructor<?> query=searchInput.getConstructor(List.class,String.class);
                Object titleMatch=searchProject.invoke(page,search,query.newInstance(List.of(source,normal),"sEcOnD"),false,Set.of());
                List<?> results=displayed(song,field(titleMatch,"groups"));
                require(results.size()==1 && title.invoke(results.getFirst()).equals("Second"),
                    "Artist search must find a CUE-only title and exclude other segments and the whole audio");
                Object ordinaryMatch=searchProject.invoke(page,search,query.newInstance(List.of(source,normal),title.invoke(normal)),true,Set.of());
                require(displayed(song,field(ordinaryMatch,"groups")).equals(List.of(normal)),
                    "Artist search must preserve ordinary native results");
                Method duration=type("com.xuncorp.voxzen.data.entity.Track").getMethod("getDuration");
                require(duration.invoke(tracks.get(0)).equals(10_000L) && duration.invoke(tracks.get(1)).equals(20_000L),"CUE durations regressed");
                Object cueTrack=field(field(((List<?>)field(((List<?>)field(hidden,"entries")).get(0),"rows")).get(0),"song"),"track");
                Object visCompanion=type("spw.cue.SongVisibility").getField("Companion").get(null);
                Method key=Arrays.stream(visCompanion.getClass().getMethods()).filter(m -> m.getName().equals("key")).findFirst().orElseThrow();
                String hiddenKey=(String)key.invoke(visCompanion,cueTrack);
                Object excluded=field(project.invoke(page,originals,true,Set.of(hiddenKey)),"groups");
                require(displayed(song,excluded).size()==2,"Hidden/removed CUE must disappear from Artist Songs");
                Object excludedMatch=searchProject.invoke(page,search,query.newInstance(List.of(source,normal),"First"),true,Set.of(hiddenKey));
                require(displayed(song,field(excludedMatch,"groups")).isEmpty(),"Artist search must respect hidden and removed cues");
                Object clearQuery=searchProject.invoke(page,search,query.newInstance(List.of(source,normal),""),true,Set.of());
                require(displayed(song,field(clearQuery,"groups")).size()==3,"Clearing Artist search must restore all three rows");
                System.out.println("PASS artist search finds CUE-only titles and respects visibility");
                require(rows(song,originals).size()==2 && title.invoke(source).equals("Whole album"),"Native artist input was mutated");
                Object input=field(page,"latestInput");
                require(type("kotlinx.coroutines.flow.StateFlow").getMethod("getValue").invoke(input)==null,"Artist projection polluted main Songs state");
                Map<?,?> selectionEntries=(Map<?,?>)field(hidden,"selectionEntries");
                Method id=type("com.xuncorp.voxzen.data.entity.Track").getMethod("getId");
                Set<?> selected=Set.of(id.invoke(tracks.get(0)),id.invoke(tracks.get(1)));
                Class<?> storeType=type("spw.cue.SongVisibility");
                Path visibilityFile=folder.resolve("song-visibility.txt");
                Object store=storeType.getConstructor(Path.class).newInstance(visibilityFile);
                Object recoveryWindow=storeType.getConstructor(Path.class).newInstance(visibilityFile);
                Class<?> removal=type("spw.cue.CueRemoval");
                Method select=removal.getDeclaredMethod("selectedEntries",Map.class,Set.class,storeType);select.setAccessible(true);
                require(((Set<?>)select.invoke(null,selectionEntries,selected,store)).size()==2,"Artist batch selection must include both tracks without main Songs state");
                Object unit=type("kotlin.Unit").getField("INSTANCE").get(null);
                Class<?> f0=type("kotlin.jvm.functions.Function0"), f1=type("kotlin.jvm.functions.Function1");
                Method menu=removal.getDeclaredMethod("menu",f0,f0,f0,f1,f1);menu.setAccessible(true);
                Object items=menu.invoke(null,
                    callback(f0.getName(),a->{storeType.getMethod("hide",String.class).invoke(store,hiddenKey);return unit;}),
                    callback(f0.getName(),a->{storeType.getMethod("remove",String.class).invoke(store,hiddenKey);return unit;}),
                    callback(f0.getName(),a->select.invoke(null,selectionEntries,selected,store)),
                    callback(f1.getName(),a->{storeType.getMethod("remove",Set.class).invoke(store,a[0]);return unit;}),
                    callback(f1.getName(),a->{storeType.getMethod("hide",Set.class).invoke(store,a[0]);return unit;}));
                List<Object> cueTracks=new ArrayList<>();
                List<String> cueKeys=new ArrayList<>();
                List<?> planned=(List<?>)field(((List<?>)field(hidden,"entries")).get(0),"rows");
                for(int i=0;i<2;i++) {
                    Object t=field(field(planned.get(i),"song"),"track");
                    cueTracks.add(t);cueKeys.add((String)key.invoke(visCompanion,t));
                }
                Class<?> filterType=type("spw.cue.CueTrackStatusFilter");
                Method filter=type("spw.cue.CueTrackManagementKt").getMethod("filterManagedCueTracks",List.class,List.class,String.class,filterType,type("spw.cue.SongVisibilityRecords"));
                for(int actionIndex:new int[]{1,0}) {
                    List<?> actions=(List<?>)f0.getMethod("invoke").invoke(items);
                    Object action=actions.get(actionIndex);
                    String label=(String)action.getClass().getMethod("getLabel").invoke(action);
                    require(label.endsWith("（2）"),"Batch menu count must be two: "+label);
                    Object click=action.getClass().getMethod("getOnClick").invoke(action);
                    f0.getMethod("invoke").invoke(click);
                    Object state=Arrays.stream(filterType.getEnumConstants()).filter(v->v.toString().equals(actionIndex==1?"Hidden":"All")).findFirst().orElseThrow();
                    int expected=actionIndex==1?2:0;
                    require(((List<?>)filter.invoke(null,cueTracks,cueKeys,"",state,records(recoveryWindow))).size()==expected,
                        "Hidden rows remain manageable and removed rows leave the already-open list");
                    Object reopened=storeType.getConstructor(Path.class).newInstance(visibilityFile);
                    require(((List<?>)filter.invoke(null,cueTracks,cueKeys,"",state,records(reopened))).size()==expected,
                        "The management scope must persist after reopening");
                    if (actionIndex==1) storeType.getMethod("restoreHidden",Set.class).invoke(store,(Object)null);
                    else {
                        Object saved=records(reopened);
                        require(saved.getClass().getMethod("getRemovedFromLibrary").invoke(saved).equals(Set.copyOf(cueKeys)),
                            "Removed keys must remain persisted for reimport");
                        storeType.getMethod("restoreRemoved",Set.class).invoke(store,Set.copyOf(cueKeys));
                        require(((List<?>)filter.invoke(null,cueTracks,cueKeys,"",state,records(recoveryWindow))).size()==2,
                            "Reimport clears the removal entries and returns both tracks to management");
                    }
                }
                System.out.println("PASS real menu -> persistence -> recovery: batch hide and remove, two tracks, already-open and reopened views");
                Files.delete(cue);
                require(project.invoke(page,originals,true,Set.of())==null,"Removing CUE must restore original artist rows");
                System.out.println("PASS real host projection: CUE rows, mixed audio, hiding/removal, duration, isolation, missing CUE");
            } finally {
                try(var paths=Files.walk(folder)) {
                    for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);
                }
            }
        }
    }
}
