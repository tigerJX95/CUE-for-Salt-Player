package spw.cue

import java.lang.classfile.Opcode
import java.lang.classfile.instruction.FieldInstruction
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Modifier
import java.util.WeakHashMap

/** The host stores keyboard keys separately from the pointer eligibility of each row. */
internal class NativeSongKeyboardKeys(private val batch: Method) {
    private val readKeys = batch.declaringClass.methods.single {
        it.parameterCount == 0 && it.returnType == List::class.java
    }
    private val scopes = object : ClassValue<Storage>() {
        override fun computeValue(type: Class<*>): Storage = bind(type)
    }

    fun include(scope: Any, cueKeys: Set<String>): NativeSongRange.Rows {
        val storage = scopes.get(scope.javaClass)
        @Suppress("UNCHECKED_CAST")
        val keys = storage.field.get(scope) as MutableList<Any>
        // Prepare a detached snapshot first so a binding failure cannot leave partial keyboard updates.
        val snapshot = ArrayList<Any>(keys.size)
        for (entry in keys) {
            val key = if (storage.pointerOnly.isInstance(entry)) storage.keyValue.invoke(entry) else null
            snapshot.add(if (key is String && key in cueKeys) storage.keyboard.newInstance(key) else entry)
        }
        for (index in snapshot.indices) if (keys[index] !== snapshot[index]) keys[index] = snapshot[index]
        return NativeSongRange.Rows(snapshot, storage.keyValue, storage.keyboard.declaringClass)
    }

    private fun bind(type: Class<*>): Storage {
        val implementation = type.getMethod(readKeys.name)
        val field = HostCatalog.code(implementation).filterIsInstance<FieldInstruction>().single {
            it.opcode() == Opcode.GETFIELD && it.type().stringValue() == "Ljava/util/List;" &&
                it.owner().asInternalName() == type.name.replace('.', '/')
        }.let { type.getDeclaredField(it.name().stringValue()) }
        check(field.trySetAccessible())
        val keyType = (readKeys.genericReturnType as ParameterizedType).actualTypeArguments.single() as Class<*>
        val keyValue = keyType.methods.single { it.parameterCount == 0 && it.returnType == Any::class.java &&
            it.declaringClass == keyType }

        // Ask the original row builder which key classes correspond to its two selection modes.
        val probe = type.getConstructor().newInstance()
        val key: (Int) -> Int = { it }
        val contentType: (Int) -> Any? = { null }
        val selectable: (Int) -> Boolean = { it == 0 }
        val content: (Any, Int, Any, Int) -> Unit = { _, _, _, _ -> }
        batch.invoke(probe, 2, key, contentType, selectable, content, content)
        val keys = readKeys.invoke(probe) as List<*>
        val keyboard = checkNotNull(keys[0]).javaClass
        val pointerOnly = checkNotNull(keys[1]).javaClass
        check(keys.size == 2 && keyboard != pointerOnly &&
            keyValue.invoke(keys[0]) == 0 && keyValue.invoke(keys[1]) == 1)
        return Storage(field, keyValue, pointerOnly, keyboard.getConstructor(Any::class.java))
    }

    private data class Storage(
        val field: Field, val keyValue: Method, val pointerOnly: Class<*>, val keyboard: Constructor<*>
    )
}

/** Share the exact anchor and ordered row keys used by Salt's ordinary Shift-click handler. */
internal class NativeSongRange private constructor(
    private val readAnchor: Method, private val writeAnchor: Method,
    private val selectRange: Method, private val multiple: Any
) {
    class Rows(val entries: List<Any>, private val key: Method, private val selectable: Class<*>) {
        fun keyAt(index: Int?): Any? = index?.let(entries::getOrNull)?.takeIf(selectable::isInstance)?.let { key.invoke(it) }
        fun indexOf(value: Any): Int? = entries.indices.firstOrNull { keyAt(it) == value }

        // A rendered position includes headings. Recheck the key in case the host has
        // already published a different sort or search while an old row is still visible.
        fun indexOf(value: Any, hint: Int): Int? = if (keyAt(hint) == value) hint else indexOf(value)
    }

    private val lists = WeakHashMap<Any, Rows>()

    @Synchronized
    fun update(state: Any, rows: Rows?) {
        val previous = if (rows == null) lists.remove(state) else lists.put(state, rows)
        if (previous == null && rows == null) return
        // A native index includes group headings. Never carry a numeric position into a new
        // sort, search or import. Follow the same song if it is still selectable.
        val anchor = readAnchor.invoke(state) as? Int ?: return
        val next = if (previous == null) null else previous.keyAt(anchor)?.let { rows?.indexOf(it, anchor) }
        if (next != anchor) writeAnchor.invoke(state, next)
    }

    @Synchronized
    @JvmOverloads
    fun press(state: Any, key: String, shift: Boolean, hint: Int = -1): Boolean {
        val rows = lists[state] ?: return false
        val index = rows.indexOf(key, hint) ?: return false
        if (!shift) {
            writeAnchor.invoke(state, index)
            return false // Unmodified clicks continue to the existing play or checkbox action.
        }
        if (rows.keyAt(readAnchor.invoke(state) as? Int) == null) writeAnchor.invoke(state, index)
        selectRange.invoke(null, key, rows.entries, state, multiple)
        return true
    }

    companion object {
        fun resolve(builder: Method, state: Class<*>): NativeSongRange? = runCatching {
            val read = state.methods.single { it.parameterCount == 0 && it.returnType == Int::class.javaObjectType }
            val write = state.methods.single { it.returnType == Void.TYPE &&
                it.parameterTypes.contentEquals(arrayOf(Int::class.javaObjectType)) }
            val pointer = builder.parameterTypes[TrackListLayout.of(builder).pointer]
            val range = pointer.methods.single { method ->
                val types = method.parameterTypes
                Modifier.isStatic(method.modifiers) && method.returnType == Void.TYPE &&
                    types.size == 4 && types[0] == Any::class.java && types[1] == List::class.java &&
                    types[2] == state && types[3].isEnum && HostCatalog.calls(method).any {
                        it.owner().asInternalName() == state.name.replace('.', '/') &&
                            it.name().equalsString(read.name) && it.type().equalsString(read.hostDescriptor())
                    }
            }
            val mode = range.parameterTypes[3].enumConstants.single { (it as Enum<*>).name == "Multiple" }
            NativeSongRange(read, write, range, mode)
        }.getOrNull()
    }
}
