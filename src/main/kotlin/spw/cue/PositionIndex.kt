package spw.cue

/**
 * Build once, then read from a published list. Positions are non-negative.
 * Store positions in an int array rather than allocating a map node and Integer per row.
 * A bounded probe and a regular map for overflow keep clustered keys from stalling the scan.
 */
internal class PositionIndex<K>(maximum: Int) {
    private val slots = IntArray(maxOf(8, maximum + maximum / 3 + 1))
    private val keys = arrayOfNulls<Any>(slots.size)
    private var overflow: HashMap<K, Int>? = null
    var size = 0
        private set

    private fun slot(key: K): Int {
        val hash = (key?.hashCode() ?: 0) * -1640531527
        var i = ((hash xor (hash ushr 16)) and Int.MAX_VALUE) % slots.size
        repeat(minOf(slots.size, 24)) {
            if (slots[i] == 0 || keys[i] == key) return i
            if (++i == slots.size) i = 0
        }
        return -1
    }

    operator fun get(key: K): Int {
        val i = slot(key)
        return if (i >= 0) slots[i] - 1 else overflow?.get(key) ?: -1
    }

    /** Return the previous position, or -1 for a new key. */
    fun put(key: K, position: Int, replace: Boolean = false): Int {
        require(position in 0 until Int.MAX_VALUE)
        val i = slot(key)
        if (i < 0) {
            val map = overflow ?: HashMap<K, Int>().also { overflow = it }
            val old = if (replace) map.put(key, position) else map.putIfAbsent(key, position)
            if (old == null) size++
            return old ?: -1
        }
        val old = slots[i] - 1
        if (old < 0) {
            keys[i] = key
            size++
        }
        if (old < 0 || replace) slots[i] = position + 1
        return old
    }

    @Suppress("UNCHECKED_CAST")
    fun forEach(visit: (K, Int) -> Unit) {
        for (i in slots.indices) if (slots[i] != 0) visit(keys[i] as K, slots[i] - 1)
        overflow?.forEach { (key, position) -> visit(key, position) }
    }
}
