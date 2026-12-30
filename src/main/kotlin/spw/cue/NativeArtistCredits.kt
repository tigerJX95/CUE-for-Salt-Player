package spw.cue

import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext

// A credit is a view of real library tracks. It is never persisted as a host artist.
internal data class CueCredit(val name: String, val sources: List<CueSongSource>)

internal fun creditKey(name: String) = name.trim().lowercase(Locale.ROOT)

internal fun cueCreditIndex(
    sources: List<CueSongSource>, excluded: Set<String>, duration: (Any) -> Long, active: () -> Boolean
): Map<String, CueCredit> {
    val found = CueDiscovery.findAll(sources.map { it.audio }, active = active)
    val result = linkedMapOf<String, MutableList<CueSongSource>>()
    val names = mutableMapOf<String, String>()
    for (source in sources.distinctBy { it.id }) {
        if (!active() || Thread.currentThread().isInterrupted) throw InterruptedException()
        val sheet = found[source.audio]?.sheet ?: continue
        val songs = sheet.tracks.filter { it.audio == source.audio }
        // The artist screen expands a whole file. Do not assign a compilation to one performer.
        val name = songs.map { it.performer.artistName() }.distinct().singleOrNull() ?: continue
        if (name.length > 160 || name.any(Char::isISOControl) || source.id.isBlank()) continue
        if (!Files.isRegularFile(source.audio) || !Files.isReadable(source.audio)) continue
        val length = duration(source.entity)
        if (songs.none { CuePlaybackWindow.from(it, length) != null && SongVisibility.key(it) !in excluded }) continue
        val key = creditKey(name)
        names.putIfAbsent(key, name)
        result.getOrPut(key) { mutableListOf() }.add(source)
    }
    return result.mapValues { (key, items) ->
        CueCredit(names.getValue(key), items.sortedBy { it.audio.toString() })
    }
}

// Read the library and album sources. The UI keeps its own state and collection jobs.
internal class ArtistCreditBinding private constructor(
    private val tracksFactory: Method, private val tracksFlow: Method,
    private val albumsFactory: Method, private val albumsFlow: Method, private val wrapper: Class<*>,
    private val albumType: Class<*>
) {
    private val artist = HostCatalog.type("com.xuncorp.voxzen.data.entity.Artist")
    private val album = HostCatalog.type("com.xuncorp.voxzen.data.entity.Album")
    private val long = Long::class.javaPrimitiveType
    private val bool = Boolean::class.javaPrimitiveType
    private val string = String::class.java
    private val newArtist = artist.getConstructor(string, bool, string, long, Int::class.javaPrimitiveType,
        string, string, bool, bool)
    private val newItem = wrapper.getConstructor(artist, long)
    private val raw = wrapper.declaredMethods.single { it.returnType == artist && it.parameterCount == 0 }
    private val artistName = artist.getMethod("getName")
    private val readAlbum = albumType.declaredMethods.single { it.returnType == album && it.parameterCount == 0 }
    private val title = album.getMethod("getTitle")
    private val by = album.getMethod("getArtist")
    private val albumTitle = HostCatalog.track.getMethod("getAlbum")
    private val albumBy = HostCatalog.track.getMethod("getAlbumArtist")

    private fun create(name: String): Any = newArtist.newInstance(name, false, "", 0L, 0, "", "", false, false)
    fun trackStream(): Flow<*> = tracksFlow.invoke(tracksFactory.invoke(null)) as Flow<*>
    fun albumStream(): Flow<*> = albumsFlow.invoke(albumsFactory.invoke(null)) as Flow<*>

    fun item(name: String): Any = newItem.newInstance(create(name), 0L)

    fun append(original: List<*>, index: Map<String, CueCredit>): List<*> {
        if (index.isEmpty()) return original
        val known = original.mapTo(hashSetOf()) { creditKey(artistName.invoke(raw.invoke(it)) as String) }
        val extra = index.filterKeys { it !in known }.values.map { item(it.name) }
        return if (extra.isEmpty()) original else original + extra
    }

    // Match the same album key as the host. No album is created from a display title.
    fun mergeAlbums(current: List<*>, add: List<Any>, albums: List<*>): List<*> {
        val wanted = add.mapTo(hashSetOf()) { albumTitle.invoke(it) to albumBy.invoke(it) }
        fun key(item: Any?): Pair<Any?, Any?> {
            val record = readAlbum.invoke(item)
            return title.invoke(record) to by.invoke(record)
        }
        current.forEach { wanted.remove(key(it)) }
        val extra = albums.filter { wanted.remove(key(it)) }
        return if (extra.isEmpty()) current else current + extra
    }

    companion object {
        private fun Method.arg() = (genericReturnType as ParameterizedType).actualTypeArguments.single()
        private fun factory(type: Class<*>) = type.declaredFields.filter { Modifier.isStatic(it.modifiers) &&
            it.type.name.startsWith(type.name + "$") }.flatMap { it.type.declaredMethods.asList() }
            .single { Modifier.isStatic(it.modifiers) && it.parameterCount == 0 && it.returnType == type }
            .apply { check(trySetAccessible()) }

        fun resolve(view: Class<*>): ArtistCreditBinding {
            val query = HostCatalog.type("com.xuncorp.voxzen.service.RepoService\$autoUpdateOtherRepo\$1")
                .declaredMethods.single { it.name == "invokeSuspend" }
            val tracks = HostCatalog.calls(query).single { it.type().stringValue() == "()Lkotlinx/coroutines/flow/Flow;" }
                .let(HostCatalog::resolve)
            check((tracks.arg() as ParameterizedType).actualTypeArguments.single() == HostCatalog.track)
            val constructor = view.getConstructor(String::class.java)
            val detail = HostCatalog.constructorCalls(constructor).single {
                it.type().stringValue() == "(Ljava/lang/String;)Lkotlinx/coroutines/flow/Flow;"
            }.let(HostCatalog::resolve)
            val owner = detail.declaringClass
            val list = owner.declaredMethods.single { it.returnType == Flow::class.java && it.parameterCount == 0 &&
                it.genericReturnType.typeName.contains("java.util.List<") }
            val pair = detail.arg() as ParameterizedType
            val albumItem = (pair.actualTypeArguments[1] as ParameterizedType).actualTypeArguments.single() as Class<*>
            val producer = HostCatalog.calls(detail).single { it.name().stringValue() == "<init>" }
            val worker = HostCatalog.type(producer.owner().asInternalName()).declaredMethods.single { it.name == "invokeSuspend" }
            val albumRepo = HostCatalog.calls(worker).single { it.name().stringValue() == "<init>" &&
                it.type().stringValue() == "(Lcom/xuncorp/voxzen/data/AppDatabase;)V" }.owner().asInternalName()
            val albums = HostCatalog.type(albumRepo).declaredMethods.single { it.returnType == Flow::class.java &&
                it.parameterCount == 0 && it.arg() == pair.actualTypeArguments[1] }
            return ArtistCreditBinding(factory(tracks.declaringClass), tracks,
                factory(albums.declaringClass), albums, (list.arg() as ParameterizedType).actualTypeArguments.single() as Class<*>,
                albumItem)
        }
    }
}

// Portrait lookup is confined to the current session's verified source paths.
internal object CreditPortraits {
    @Volatile private var current: Pair<Any, Map<String, List<Path>>>? = null
    @Synchronized fun publish(owner: Any, index: Map<String, CueCredit>) {
        current = owner to index.mapValues { (_, value) -> value.sources.map { it.audio }.take(16) }
    }
    @Synchronized fun clear(owner: Any) {
        if (current?.first === owner) current = null
    }
    fun files(name: String): List<Path> = current?.second?.get(creditKey(name)).orEmpty()
}

@OptIn(UnstableSpwWorkshopApi::class, ExperimentalCoroutinesApi::class)
internal class NativeArtistCredits(
    private val binding: ArtistCreditBinding, private val target: SongHookTarget,
    private val scope: CoroutineScope, enabled: Flow<Boolean>, excluded: Flow<Set<String>>, revision: Flow<Long>,
    private val active: () -> Boolean, private val report: (String) -> Unit
) {
    private val token = Any()
    private val closed = MutableStateFlow(false)
    @Volatile private var problem: String? = null
    @Volatile private var counts = "等待曲库"
    private val credits = enabled.distinctUntilChanged().flatMapLatest { on ->
        problem = null
        if (!on) flowOf(emptyMap()) else flow {
            binding.trackStream().collect { emit(it as List<*>) }
        }.combine(revision) { entities, _ -> entities }
            .combine(excluded) { tracks, hidden -> tracks to hidden }
            .mapLatest { (tracks, hidden) ->
                runInterruptible(Dispatchers.IO) {
                    val sources = tracks.filterNotNull().mapNotNull { entity ->
                        if (target.artist(entity) != null) return@mapNotNull null
                        target.audioPath(entity)?.let { CueSongSource(entity, target.id(entity), it) }
                    }
                    counts = "音源 ${tracks.size} · 空署名 ${sources.size}"
                    cueCreditIndex(sources, hidden, target::duration) { !closed.value && active() }
                }
            }.catch {
                if (it !is Exception && it !is LinkageError) throw it
                problem = "保留原生列表 · ${it.javaClass.simpleName}"
                emit(emptyMap())
            }
    }.onEach { if (active() && !closed.value) CreditPortraits.publish(token, it) }
        .shareIn(scope, SharingStarted.WhileSubscribed(3000, 0), replay = 1)

    // Observe what ArtistScreen actually collects, even for a model created before plugin installation.
    private val panel = ArtistListPanel()
    private val lock = Any()
    private var current: MutableStateFlow<Any>? = null
    private var job: Job? = null
    private class Update(val original: Any, val value: Any, val index: Map<String, CueCredit>, val query: String)
    private var update: Update? = null

    fun connect(source: StateFlow<*>, owner: Any) {
        try {
            val flow = source.mutableHostState() ?: return report("已读页面 · 状态流不可更新")
            synchronized(lock) {
                if (closed.value || !active() || current === flow) return
                job?.cancel()
                restore()
                current = flow
                report("已读页面 · 等待列表订阅")
                job = scope.launch {
                    try {
                        while (isActive) {
                            flow.subscriptionCount.first { it > 0 }
                            coroutineScope {
                                val ready = CompletableDeferred<Unit>()
                                val observer = launch {
                                    combine(flow.onSubscription { ready.complete(Unit) }, credits, artistQuery(owner), ::Triple)
                                        .collectLatest { (state, index, query) -> render(flow, state, index, query) }
                                }
                                try {
                                    ready.await()
                                    flow.subscriptionCount.first { it <= 1 }
                                } finally { observer.cancelAndJoin() }
                            }
                            synchronized(lock) { if (current === flow) restore() }
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { report("页面订阅失败 · ${e.javaClass.simpleName}") }
                }
            }
        } catch (e: Exception) { report("读取页面失败 · ${e.javaClass.simpleName}") }
    }

    private fun render(flow: MutableStateFlow<Any>, state: Any, index: Map<String, CueCredit>, query: String) {
        val previous = synchronized(lock) {
            if (current !== flow || flow.value !== state || closed.value || !active()) return
            update?.takeIf { it.value === state }
        }
        if (previous?.index === index && previous.query == query) return
        val original = previous?.original ?: state
        try {
            val rows = panel.entries(original, target) ?: return report("已读页面 · 等待列表就绪")
            val merged = binding.append(rows, index)
            // Search and native results are emitted independently. Never turn a stale
            // filtered page into the new unfiltered page when the input is cleared.
            if (panel.searching(original) != query.isNotEmpty()) return
            val value = if (merged === rows) original else panel.regroup(original, merged, query)
            synchronized(lock) {
                if (current !== flow || closed.value || !active() || flow.value !== state) return
                if (!flow.compareAndSet(state, value)) return
                val actual = flow.value
                // The host can replace the result immediately after compareAndSet.
                // Only track a value we published, never a newer native emission.
                update = when {
                    actual === original -> null
                    actual === value || actual === previous?.value -> Update(original, actual, index, query)
                    else -> return
                }
                report(problem ?: "$counts · 署名 ${index.size} · 原生 ${rows.size} · 显示 ${panel.count(actual)}")
            }
        } catch (e: Exception) {
            report("列表合并失败 · ${(e.cause ?: e).javaClass.simpleName}")
        }
    }

    private fun restore() {
        val published = update
        val flow = current
        if (published != null && flow != null && flow.value === published.value)
            flow.compareAndSet(published.value, published.original)
        update = null
    }

    // A missing artist has no native row or tracks. Read the route's full name independently.
    fun details(owner: Any?): Flow<CreditDetail?> = flow<CreditDetail?> {
        if (owner == null || !active() || closed.value) return@flow
        val field = owner.javaClass.declaredFields.single { it.type == String::class.java && !Modifier.isStatic(it.modifiers) }
        check(field.trySetAccessible())
        val key = creditKey(field.get(owner) as String)
        val matching = credits.map { it[key] }.distinctUntilChanged()
        emitAll(matching.flatMapLatest { credit ->
            if (credit == null) flowOf(null) else {
                val albums = try {
                    withTimeoutOrNull(2000) { binding.albumStream().first() as? List<*> }.orEmpty()
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { emptyList<Any>() }
                artistQuery(owner).map { text -> CreditDetail(binding, target, credit, albums, text) }
            }
        })
    }.onStart { emit(null) }.catch {
        if (it !is Exception && it !is LinkageError) throw it
        report("关联详情失败 · ${it.javaClass.simpleName}")
        emit(null)
    }

    fun install(): AutoCloseable {
        val getter = panel.getter
        val hook = WorkshopApi.hookRegistrar.hookMethod(getter.declaringClass.name, getter.name, emptyList(), 50) {
            after { call ->
                val owner = call.thisObject
                val source = call.result as? StateFlow<*>
                if (source != null && owner != null && call.throwable == null) connect(source, owner)
            }
        }
        report("已注册页面状态 · 等待艺术家页")
        return AutoCloseable {
            synchronized(lock) {
                closed.value = true
                job?.cancel()
                restore()
                current = null
                CreditPortraits.clear(token)
            }
            hook.close()
        }
    }
}

private fun artistQuery(owner: Any): Flow<String> {
    val field = owner.javaClass.declaredFields.single {
        it.type == Flow::class.java && it.genericType.typeName.contains("java.lang.CharSequence")
    }
    check(field.trySetAccessible())
    return (field.get(owner) as Flow<*>).map { it.toString() }.distinctUntilChanged()
}

internal class CreditDetail(
    private val binding: ArtistCreditBinding, private val target: SongHookTarget,
    private val credit: CueCredit, private val albums: List<*>, val query: String
) {
    val item = binding.item(credit.name)
    private val extra = credit.sources.map { it.entity }
    fun mergeAlbums(current: List<*>) = binding.mergeAlbums(current, extra, albums)
    fun search(groups: List<*>, native: ArtistSongSearch?): ArtistSongSearch {
        val existing = native?.tracks ?: groups.filterNotNull().flatMap { target.tracksIn(it) }
        return ArtistSongSearch((existing.filterNotNull() + extra).distinctBy(target::id), query)
    }
}

internal class ArtistListPanel {
    private val screen = HostCatalog.tracedMethods("ArtistScreen (ArtistScreen.kt:").single()
    private val owner = screen.parameterTypes.first()
    val getter = HostCatalog.calls(screen).single {
        it.owner().asInternalName() == owner.name.replace('.', '/') &&
            it.type().stringValue() == "()Lkotlinx/coroutines/flow/StateFlow;"
    }.let(HostCatalog::resolve)
    private val base = (getter.genericReturnType as ParameterizedType).actualTypeArguments.single() as Class<*>
    private val state = screen.declaringClass.declaredMethods.flatMap { it.parameterTypes.asList() }
        .distinct().single { base.isAssignableFrom(it) && it != base && it.declaredConstructors.any { c ->
            c.parameterCount == 4 && c.parameterTypes[0] == List::class.java && c.parameterTypes[3].isEnum
        } }
    private fun field(type: Class<*>) = state.declaredFields.single {
        !Modifier.isStatic(it.modifiers) && it.type == type
    }.apply { check(trySetAccessible()) }
    private val groups = field(List::class.java)
    private val sort = field(state.declaredConstructors.single { it.parameterCount == 4 }.parameterTypes[3])
    private val filtered = field(java.lang.Boolean.TYPE)
    private val total = field(Integer.TYPE)
    private val reducer = owner.declaredConstructors.flatMap(HostCatalog::constructorCalls).filter {
        it.name().stringValue() == "<init>" && it.type().stringValue() == "(Lkotlin/coroutines/Continuation;)V"
    }.map { HostCatalog.type(it.owner().asInternalName()) }.distinct()
        .single { Function4::class.java.isAssignableFrom(it) }
    private val constructor = reducer.getDeclaredConstructor(Continuation::class.java).apply { check(trySetAccessible()) }
    private val invoke = reducer.getDeclaredMethod("invoke", *Array(4) { Any::class.java }).apply { check(trySetAccessible()) }

    fun entries(value: Any, target: SongHookTarget): List<*>? {
        if (!state.isInstance(value)) return null
        return (groups.get(value) as List<*>).filterNotNull().flatMap { target.tracksIn(it) }
    }
    fun count(value: Any) = total.getInt(value)
    fun searching(value: Any) = filtered.getBoolean(value)
    fun regroup(value: Any, rows: List<*>, query: String): Any =
        build(rows, sort.get(value), query)

    fun build(rows: List<*>, mode: Any, query: String): Any {
        val completion = Continuation<Any?>(EmptyCoroutineContext) { error("艺术家分组意外挂起") }
        return state.cast(invoke.invoke(constructor.newInstance(null), rows, mode, query, completion))
    }
}
