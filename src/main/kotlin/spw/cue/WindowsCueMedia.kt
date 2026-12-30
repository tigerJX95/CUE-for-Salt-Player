package spw.cue

import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import java.io.File
import java.lang.classfile.Opcode
import java.lang.classfile.instruction.FieldInstruction
import java.lang.classfile.instruction.LoadInstruction
import java.lang.reflect.Modifier
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/** The Windows button callback calls the same controller as MiniPlayerControl. */
internal fun isCueNavigationCaller(className: String, miniPlayer: String): Boolean =
    className == miniPlayer || className == "io.github.selemba1000.windows.ButtonPressedCallback"

/** Reuse the host's media session and its cover cache. No queue or database item is modified. */
@OptIn(UnstableSpwWorkshopApi::class)
internal class WindowsCueMedia {
    private val controller = HostCatalog.type("com.xuncorp.voxzen.service.PlaybackController")
    private val service = HostCatalog.type("com.xuncorp.voxzen.service.PlaybackService")
    private val getService = controller.methods.single { it.parameterCount == 0 && it.returnType == service }
    private val refresh = service.getDeclaredMethod(
        "access\$updateJMTC", service, HostCatalog.media, Continuation::class.java
    ).also { check(Modifier.isStatic(it.modifiers) && it.returnType == Any::class.java) }

    // This ordinary method runs on JMTC's serial executor immediately before Windows receives
    // the properties. A delayed cover update must use the latest segment, even after a seek.
    private val manager = HostCatalog.type("com.xuncorp.voxzen.service.JmtcManager")
    val publish = manager.declaredMethods.single { method ->
        Modifier.isStatic(method.modifiers) && method.returnType == Void.TYPE && method.parameterCount == 2 &&
            method.parameterTypes[0].name == "kotlinx.coroutines.CompletableDeferred" &&
            HostCatalog.calls(method).any { it.name().stringValue() == "setMediaProperties" }
    }
    private val properties = publish.parameterTypes[1]
    private val constructor = properties.getConstructor(
        String::class.java, Array<String>::class.java, String::class.java, Array<String>::class.java,
        Array<String>::class.java, Integer.TYPE, Integer.TYPE, File::class.java
    )
    private val writes = HostCatalog.code(constructor).windowed(2).mapNotNull { (load, write) ->
        if (load is LoadInstruction && write is FieldInstruction && write.opcode() == Opcode.PUTFIELD &&
            write.owner().asInternalName() == properties.name.replace('.', '/')
        ) load.slot() to properties.getField(write.name().stringValue()) else null
    }.toMap()
    private val title = writes.getValue(1).also { check(it.type == String::class.java) }
    private val artists = writes.getValue(2).also { check(it.type == Array<String>::class.java) }

    private val cover = writes[8]?.takeIf { it.type == File::class.java }

    fun coverStatus(payload: Any): String = try {
        if (cover == null) "未知" else windowsCoverStatus(cover.get(payload) as? File)
    } catch (_: Exception) {
        "未知"
    }

    fun install(current: () -> Pair<String, CueTrack>?, report: (String) -> Unit): AutoCloseable =
        WorkshopApi.hookRegistrar.hookMethod(
            manager.name, publish.name, publish.parameterTypes.map { it.name }, 50
        ) {
            before { call ->
                if (call.isOriginalSkipped) return@before
                val payload = call.args[1] ?: return@before
                try {
                    val (sourceTitle, track) = current() ?: return@before
                    if (applyTrack(payload, sourceTitle, track)) {
                        report("第 ${track.number} 轨 · 封面=${coverStatus(payload)}")
                    }
                } catch (error: Exception) {
                    report("元数据更新失败（${error.javaClass.simpleName}）")
                }
            }
        }

    // The host creates a fresh properties object for each publication. Leave all other
    // fields (including the cover file, album and album artists) to the host.
    fun applyTrack(payload: Any, sourceTitle: String, track: CueTrack): Boolean {
        if (!properties.isInstance(payload) || title.get(payload) != sourceTitle) return false
        track.performer.artistName()?.let { artists.set(payload, arrayOf(it)) }
        title.set(payload, track.title)
        return true
    }

    fun restore() {
        controller.getMethod("refreshCurrentCover").invoke(controller.getField("INSTANCE").get(null))
    }

    suspend fun refresh(item: Any) {
        val instance = getService.invoke(controller.getField("INSTANCE").get(null))
        suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
            refresh.invoke(null, instance, item, continuation)
        }
    }
}
