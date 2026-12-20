package spw.cue

import java.lang.reflect.Modifier
import java.util.RandomAccess

/**
 * Owned by a single visible Songs projection. There is no global cache keyed by ID.
 * Never reuse a converted queue across a search, refresh or reorder.
 */
internal class SongPlaybackList private constructor(
    input: List<AlbumHookTarget.Track>, private val byId: PositionIndex<String>
) :
    AbstractList<AlbumHookTarget.Track>(), RandomAccess {
    constructor(input: List<AlbumHookTarget.Track>) : this(input, PositionIndex<String>(input.size).apply {
        input.forEachIndexed { i, track -> put(track.id, i) }
    })
    private val tracks = input.toTypedArray()
    override val size get() = tracks.size
    override fun get(index: Int) = tracks[index]

    class Prepared(
        val items: List<Any>,
        private val physical: IntArray
    ) {
        val distinct get() = items.size == physical.size
        fun index(tracks: SongPlaybackList, target: AlbumHookTarget.Track): Int {
            val at = tracks.byId[target.id]
            if (at < 0 || tracks[at].entity !== target.entity) return -1
            return physical[at]
        }
    }

    @Volatile private var ready: Prepared? = null
    fun existing(): Prepared? = ready

    @Synchronized
    fun prepare(convert: (AlbumHookTarget.Track) -> CuePlaybackSource): Prepared? {
        ready?.let { return it }
        if (size < 2 || byId.size != size) return null
        val items = ArrayList<Any>(size)
        val unique = PositionIndex<Any>(size)
        val physical = IntArray(size)
        for (i in tracks.indices) {
            val track = tracks[i]
            val source = convert(track)
            val previous = unique.put(source.audio ?: source.id, items.size)
            physical[i] = if (previous >= 0) previous else items.size.also { items.add(source.media) }
        }
        if (items.size < 2) return null
        return Prepared(items, physical).also { ready = it }
    }

    companion object {
        fun fromProjection(input: List<AlbumHookTarget.Track>, byId: PositionIndex<String>) =
            SongPlaybackList(input, byId)

        // Fail closed on a host with mutable fields or a new nested object type.
        fun immutable(type: Class<*>, allowNested: Boolean = true): Boolean =
            Modifier.isFinal(type.modifiers) && type.superclass == Any::class.java &&
                type.declaredFields.all { field ->
                    Modifier.isStatic(field.modifiers) || Modifier.isFinal(field.modifiers) &&
                        (field.type.isPrimitive || field.type == String::class.java ||
                            allowNested && immutable(field.type, false))
                }
    }
}
