package spw.cue

import kotlinx.coroutines.flow.StateFlow
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.nio.file.Path

/** All obfuscated accessors are resolved from constructor slots and validated return types. */
internal class HostCueQueue {
    private val controllerType = HostCatalog.type("com.xuncorp.voxzen.service.PlaybackController")
    private val instance = controllerType.getField("INSTANCE")
    private val queueGetter = controllerType.getMethod("getPlaybackQueueState")
    private val stateType = ((queueGetter.genericReturnType as ParameterizedType)
        .actualTypeArguments.single() as ParameterizedType).rawType as Class<*>
    private val constructor = stateType.constructors.single { constructor ->
        val t = constructor.parameterTypes
        t.size == 6 && t[0].isEnum && t[1] == List::class.java && t[2] == Int::class.javaPrimitiveType &&
            t[3] == List::class.java && t[4] == Int::class.javaPrimitiveType && t[5] == Boolean::class.javaPrimitiveType
    }
    private val fields = HostCatalog.accessors(constructor)
    private val entryType = ((fields[1].genericReturnType as ParameterizedType)
        .actualTypeArguments.single() as ParameterizedType).rawType as Class<*>
    private val entry = HostCatalog.accessors(entryType.getConstructor(Int::class.javaPrimitiveType, Any::class.java))[1]
    // Resolve the already validated public getter once. No per-row reflection array.
    private val unwrap = MethodHandles.lookup().unreflect(entry)
        .asType(MethodType.methodType(Any::class.java, Any::class.java))
    private fun mediaOf(row: Any?): Any? = unwrap.invokeExact(row)

    private val media = HostCatalog.media
    private val mediaFields = HostCatalog.accessors(media.getConstructor(*Array(6) { String::class.java }))
    private val textGetter = MethodType.methodType(String::class.java, Any::class.java)
    private val mediaId = MethodHandles.lookup().unreflect(mediaFields.first()).asType(textGetter)
    private val mediaPath = MethodHandles.lookup().unreflect(mediaFields.last()).asType(textGetter)
    private fun idOf(item: Any): String = mediaId.invoke(item) as String
    private fun pathOf(item: Any): String? = mediaPath.invoke(item) as String?
    private val setQueue = controllerType.getMethod("setPlaybackQueue", List::class.java, Int::class.javaPrimitiveType)
    private val prepare = controllerType.getMethod("prepare")
    private val seek = controllerType.getMethod("seekToQueued", Long::class.javaPrimitiveType)
    private val play = controllerType.getMethod("play")
    private val speed = controllerType.getMethod("getPlaybackSpeed")

    init {
        check(Modifier.isStatic(instance.modifiers) && instance.type == controllerType)
        check(queueGetter.returnType == StateFlow::class.java && entry.returnType == Any::class.java)
        check(constructor.parameterTypes[0].enumConstants.map { (it as Enum<*>).name }
            .toSet() == setOf("Circle", "CircleEnd", "RepeatOne", "Random"))
        check(listOf(setQueue, prepare, seek, play).all { !Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE })
        check(speed.returnType == Float::class.javaPrimitiveType)
    }

    val flow: StateFlow<*> get() = queueGetter.invoke(instance.get(null)) as StateFlow<*>
    fun mode(): String? = flow.value?.let { (fields[0].invoke(it) as Enum<*>).name }
    fun nativeStep(direction: Int) {
        controllerType.getMethod(if (direction < 0) "previous" else "next").invoke(instance.get(null))
    }
    fun speed(): Float = speed.invoke(instance.get(null)) as Float

    data class Source(val index: Int, val media: Any, val id: String, val audio: Path?)
    data class Snapshot(val items: List<Any>, val sources: List<Source>)

    // Only reuse identities on hosts where a media item's ID and path cannot be changed in place.
    private val immutableMedia = Modifier.isFinal(media.modifiers) && media.declaredFields.all {
        Modifier.isStatic(it.modifiers) || Modifier.isFinal(it.modifiers) && it.type == String::class.java
    }

    // A matching size or ID alone is insufficient after a drag, album switch or reimport.
    fun holdsExactly(items: List<Any>): Boolean = flow.value?.let { holdsExactly(it, items) } == true

    fun holdsExactly(state: Any, items: List<Any>): Boolean {
        if (!immutableMedia) return false
        val wrapped = fields[1].invoke(state) as List<*>
        if (wrapped.size != items.size || wrapped.size > 100_000) return false
        var i = 0
        return wrapped.all { mediaOf(it) === items[i++] }
    }

    fun snapshot(state: Any): Snapshot = snapshot(state, null)

    fun snapshot(state: Any, previous: Snapshot?): Snapshot {
        val wrapped = fields[1].invoke(state) as List<*>
        check(wrapped.size <= 100_000) { "当前播放队列过大" }
        if (!immutableMedia || previous == null || previous.items.isEmpty()) {
            val items = wrapped.map { checkNotNull(mediaOf(it)) }
            return Snapshot(items, items.mapIndexed(::decode))
        }
        val delta = wrapped.size - previous.items.size
        val iterator = wrapped.listIterator()
        val prefix = commonPrefix(iterator, previous.items)
        if (delta == 0 && prefix == wrapped.size) return previous

        val items = ArrayList<Any>(wrapped.size)
        val sources = ArrayList<Source>(wrapped.size)
        for (i in 0 until prefix) {
            items.add(previous.items[i])
            sources.add(previous.sources[i])
        }
        while (iterator.hasNext()) {
            val item = checkNotNull(mediaOf(iterator.next()))
            val index = items.size
            val same = previous.sources.getOrNull(index)
            val source = if (same != null && same.media === item) same
                else movedSource(previous.sources, index, delta, item) ?: decode(index, item)
            items.add(item)
            sources.add(source)
        }
        check(items.size == wrapped.size) { "播放队列在读取时发生变化" }
        return Snapshot(items, sources)
    }

    // Inserting or removing a block shifts its suffix. Moving one song within
    // the same queue shifts all rows between its old and new positions by one.
    // Only reuse a path for the identical immutable media, never for a matching ID.
    private fun movedSource(old: List<Source>, index: Int, delta: Int, item: Any): Source? {
        val original = when {
            delta != 0 -> old.getOrNull(index - delta)
            index > 0 && old[index - 1].media === item -> old[index - 1]
            else -> old.getOrNull(index + 1)
        }
        return if (original != null && original.media === item) original.copy(index = index) else null
    }

    // A cursor-only update checks all identities without allocating a new queue.
    // Leave the iterator just before the first changed row.
    private fun commonPrefix(rows: ListIterator<*>, items: List<Any>): Int {
        var index = 0
        while (index < items.size && rows.hasNext()) {
            if (mediaOf(rows.next()) !== items[index]) {
                rows.previous()
                break
            }
            index++
        }
        return index
    }

    private fun decode(index: Int, item: Any): Source {
        check(media.isInstance(item))
        return Source(index, item, idOf(item), LibraryProbe.localPath(pathOf(item)))
    }

    fun snapshot(): Snapshot? = flow.value?.let(::snapshot)

    fun matches(expected: Snapshot): Boolean = flow.value?.let { matchesState(it, expected) } == true

    // Equivalent to snapshot(state, expected) == expected without building a second
    // queue when a navigation callback races a library update.
    fun matchesState(state: Any, expected: Snapshot): Boolean {
        val wrapped = fields[1].invoke(state) as List<*>
        if (wrapped.size != expected.sources.size || wrapped.size > 100_000) return false
        var index = 0
        for (row in wrapped) {
            val item = mediaOf(row) ?: return false
            val source = expected.sources.getOrNull(index) ?: return false
            if (!immutableMedia || item !== source.media) {
                if (item != source.media || decode(index, item) != source) return false
            }
            index++
        }
        return index == expected.sources.size
    }

    fun currentIndex(): Int? = flow.value?.let { fields[2].invoke(it) as Int }

    fun currentSourceIndex(snapshot: Snapshot, current: Any): Int? =
        currentSourceIndex(snapshot, current, currentIndex())

    fun currentSourceIndex(snapshot: Snapshot, current: Any, index: Int?): Int? {
        if (immutableMedia && index != null && snapshot.items.getOrNull(index) === current) return index
        return currentQueueIndex(snapshot.sources, index, current, idOf(current), LibraryProbe.localPath(pathOf(current)))
    }

    fun play(snapshot: Snapshot, sourceIndex: Int, positionMs: Long, sameSource: Boolean) {
        check(sourceIndex in snapshot.items.indices)
        val controller = instance.get(null)
        if (!sameSource) {
            // Preserve the host's complete scope instead of replacing it with a one-file queue.
            setQueue.invoke(controller, ArrayList(snapshot.items), sourceIndex)
            prepare.invoke(controller)
        }
        seek.invoke(controller, positionMs)
        play.invoke(controller)
    }
}
