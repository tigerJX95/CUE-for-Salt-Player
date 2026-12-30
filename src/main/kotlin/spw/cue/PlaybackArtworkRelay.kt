package spw.cue

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import java.lang.classfile.Opcode
import java.lang.classfile.instruction.FieldInstruction
import java.lang.classfile.instruction.InvokeInstruction
import java.lang.reflect.Method
import java.lang.reflect.Modifier

// Alpha's resize operation changes the artwork key whenever the media ID
// changes. Use the same event stream for a verified CUE disc change only.
// The caller holds the decoder mutex and has already checked album and pixels.
internal class PlaybackArtworkRelay(
    update: Method, content: Class<*>, owner: Class<*>, private val events: SharedFlow<*>
) {
    private val create = content.getConstructor(String::class.java, owner, Any::class.java)
    private val key = content.getMethod("getArtworkKey")
    private val source = content.getMethod("getSourceId")
    private val bitmap = content.getMethod("getBitmap")
    private val output: MutableSharedFlow<*>

    init {
        val flow = MutableSharedFlow::class.java
        val monitor = update.declaringClass
        val code = HostCatalog.code(update)
        val calls = code.filterIsInstance<InvokeInstruction>()
        // Refuse to bypass a future publisher with additional side effects.
        val stream = flow.name.replace('.', '/')
        val event = content.name.replace('.', '/')
        check(calls.map { it.owner().asInternalName() + "." + it.name().stringValue() } == listOf(
            "kotlin/jvm/internal/Intrinsics.checkNotNullParameter", "$stream.getReplayCache",
            "kotlin/collections/CollectionsKt.lastOrNull", "$event.resized", "$event.<init>", "$stream.tryEmit"
        ))
        check(calls.last().type().stringValue() == "(Ljava/lang/Object;)Z")
        val fields = code.filterIsInstance<FieldInstruction>()
        check(fields.size == 2 && fields.all {
            it.opcode() == Opcode.GETSTATIC && it.owner().asInternalName() == monitor.name.replace('.', '/') &&
                it.type().stringValue() == flow.descriptorString()
        })
        val field = monitor.getDeclaredField(fields.map { it.name().stringValue() }.distinct().single())
        check(field.type == flow && Modifier.isStatic(field.modifiers) &&
            Modifier.isFinal(field.modifiers) && field.trySetAccessible())
        output = field.get(null) as MutableSharedFlow<*>
    }

    @Suppress("UNCHECKED_CAST")
    fun send(previous: Any, image: AutoCloseable, id: String): Boolean {
        if (id.isBlank() || (source.invoke(previous) as? String).isNullOrBlank() ||
            source.invoke(previous) == id || bitmap.invoke(previous) == null) return false
        val identity = key.invoke(previous) ?: return false
        val next = create.newInstance(id, image, identity)
        if (key.invoke(next) !== identity || source.invoke(next) != id || bitmap.invoke(next) !== image) return false
        if (events.replayCache.lastOrNull() !== previous || output.replayCache.lastOrNull() !== previous) return false
        return (output as MutableSharedFlow<Any>).tryEmit(next)
    }
}
