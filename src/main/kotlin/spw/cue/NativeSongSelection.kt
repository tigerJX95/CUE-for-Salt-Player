package spw.cue

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.currentComposer
import com.moriafly.salt.ui.UnstableSaltUiApi
import com.moriafly.salt.ui.popup.PopupMenuAnchor
import com.moriafly.salt.ui.popup.PopupState
import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import java.lang.classfile.constantpool.StringEntry
import java.lang.classfile.instruction.ConstantInstruction.LoadConstantInstruction
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.util.WeakHashMap

internal const val CUE_SONG_KEY_PREFIX = "spw.cue.support:songs:"

@OptIn(UnstableSpwWorkshopApi::class, UnstableSaltUiApi::class)
internal class NativeSongSelection private constructor(
    val groupSetter: Method,
    private val scrollState: Method,
    private val selectedKeys: Method,
    private val setSelectedKeys: Method,
    private val selectedTracks: Method?,
    private val popup: Method,
    private val listOwner: Class<*>
) {
    @Volatile private var mixedMenuRoute: ((Set<*>) -> Set<String>)? = null
    @Volatile var songMenu: NativeSongMenu? = null
        private set
    private val projectedStates = WeakHashMap<Any, Int>()

    val stateType: Class<*> get() = scrollState.returnType
    fun state(selector: Any?): Any? = selector?.let { scrollState.invoke(it) }
    fun keys(state: Any): Set<*> {
        val keys = selectedKeys.invoke(state) as Set<*>
        synchronized(projectedStates) {
            val count = projectedStates[state]
            if (count != null && count != keys.size) {
                projectedStates[state] = keys.size
                CueSessionTrace.add("宿主勾选 $count→${keys.size}", if (keys.size < count) CueSessionTrace.Mark.SELECTION_DROP else null)
            }
        }
        return keys
    }

    fun rememberProjectedState(state: Any) {
        synchronized(projectedStates) {
            if (state !in projectedStates) {
                val count = (selectedKeys.invoke(state) as Set<*>).size
                projectedStates[state] = count
                CueSessionTrace.add("连接选择器 已选=$count")
            }
        }
    }

    fun deselectCueRows(rowKeys: Set<String>) {
        val states = synchronized(projectedStates) { projectedStates.keys.toList() }
        for (state in states) {
            val selected = keys(state)
            if (selected.any { it in rowKeys }) {
                val kept = selected - rowKeys
                setSelectedKeys.invoke(state, kept)
                CueSessionTrace.add("移除清理 ${selected.size}→${kept.size}")
            }
        }
    }

    fun toggle(state: Any, key: String) {
        val current = keys(state)
        val next = if (key in current) current - key else current + key
        setSelectedKeys.invoke(state, next)
        CueSessionTrace.add("分轨勾选 ${current.size}→${next.size}")
    }

    fun reconcileCueKeys(selector: Any, previous: Map<String, String>, visible: Map<String, String>) {
        val state = state(selector) ?: return
        val current = keys(state)
        // The same source ID + track number can refer to another segment after an edit.
        val retained = current.filterNot { key ->
            key is String && key.startsWith(CUE_SONG_KEY_PREFIX) &&
                (key !in visible || key in previous && previous[key] != visible[key])
        }
        if (retained.size != current.size) {
            setSelectedKeys.invoke(state, retained.toSet())
            CueSessionTrace.add("核对选择 ${current.size}→${retained.size} 可见分轨=${visible.size}", CueSessionTrace.Mark.RECONCILE)
        }
    }

    fun removeHiddenCueKeys(selector: Any, visibleCueKeys: Set<String>) {
        val state = state(selector) ?: return
        val current = keys(state)
        val hidden = current.filter { it is String && it.startsWith(CUE_SONG_KEY_PREFIX) && it !in visibleCueKeys }
        if (hidden.isNotEmpty()) setSelectedKeys.invoke(state, current - hidden.toSet())
    }

    fun cueMenuRequest(builder: Method, args: Array<Any?>, selector: Any): NativeCueMenuRequest? {
        val selection = selectedTracks ?: return null
        if (mixedMenuRoute == null || args.getOrNull(5) !== selector ||
            builder.parameterTypes.getOrNull(10) != PopupState::class.java ||
            builder.parameterTypes.getOrNull(11) != MutableState::class.java) return null
        val state = args[10] as? PopupState ?: return null
        val anchor = args[11] as? MutableState<*> ?: return null
        val currentAnchor = anchor.value
        if (currentAnchor != null && currentAnchor !is PopupMenuAnchor) return null
        val selectionState = this.state(selector) ?: return null
        @Suppress("UNCHECKED_CAST")
        return NativeCueMenuRequest(state, anchor as MutableState<PopupMenuAnchor?>,
            { keys(selectionState) },
            { mixedMenuRoute?.invoke(selection.invoke(selector) as Set<*>).orEmpty() }
        )
    }

    fun guardBatchMenu(
        trackId: (Any) -> String, cueEntry: (Any) -> CueMenuEntry?, removed: () -> Set<String>,
        hide: (Set<String>) -> Unit, remove: (Set<String>) -> Unit
    ): AutoCloseable {
        val native = runCatching { NativeSongMenu(popup, hide, remove, removed) }
            .mapCatching { it to it.install() }.getOrNull()
        val isCue: (Any) -> Boolean = { trackId(it).startsWith(CUE_SONG_KEY_PREFIX) }
        fun menuSelection(tracks: Set<*>): CueSongMenuSelection? {
            val sources = linkedSetOf<CueRemovalSource>()
            val selected = CueSongMenuSelection.from(tracks, isCue) { track ->
                cueEntry(track)?.also { sources += it.source }?.key
            } ?: return null
            return selected.copy(sources = sources)
        }
        val guard = try {
            WorkshopApi.hookRegistrar.replaceComposable(
                popup.declaringClass.name, popup.name, listOwner.name, popup.parameterTypes.take(4).map { it.name }, 50
            ) { call ->
                val args = call.arguments
                val state = args[0] as PopupState
                val selected = args[1] as Set<*>
                val anchor = args[3] as? PopupMenuAnchor
                if (selected.none { it != null && isCue(it) }) {
                    if (anchor != null) native?.first?.select(anchor, null, false)
                    renderBatchMenu(args, selected)
                } else {
                    val nativeTracks = if (native != null && anchor != null) {
                        native.first.select(anchor, menuSelection(selected), state.expend)
                    } else null
                    if (nativeTracks != null && native != null && anchor != null) {
                        native.first.render(state, anchor, nativeTracks, args[2])
                    } else if (state.expend) {
                        LaunchedEffect(state) {
                            state.dismiss()
                            WorkshopApi.ui.toast("请右键分轨，使用隐藏或移除分轨操作", WorkshopApi.Ui.ToastType.Warning)
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            native?.second?.close()
            throw error
        }
        if (native != null) {
            songMenu = native.first
            mixedMenuRoute = { tracks -> CueSongMenuSelection.routableKeys(tracks, trackId) { cueEntry(it)?.key } }
        }
        return AutoCloseable {
            songMenu = null
            mixedMenuRoute = null
            try { guard.close() } finally { native?.second?.close() }
        }
    }

    @Composable
    private fun renderBatchMenu(args: List<Any?>, tracks: Set<*>) {
        val composer = currentComposer
        try {
            popup.invoke(null, args[0], tracks, args[2], args[3], composer, 0, if (args[2] == null) 4 else 0)
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }
    }

    companion object {
        fun resolve(nativeList: Method): NativeSongSelection? = runCatching {
            val owner = nativeList.declaringClass
            val selector = nativeList.parameterTypes[2]
            val setter = selector.methods.single {
                it.returnType == Void.TYPE && it.parameterTypes.toList() == listOf(List::class.java)
            }
            val scroll = selector.methods.single { method ->
                method.parameterCount == 0 && method.returnType.methods.any {
                    it.returnType.name == "androidx.compose.foundation.lazy.LazyListState"
                }
            }
            val state = scroll.returnType
            val keys = state.methods.single { it.parameterCount == 0 && it.returnType == Set::class.java }
            val write = state.methods.single {
                it.returnType == Void.TYPE && it.parameterTypes.toList() == listOf(Set::class.java)
            }
            val selectedTracks = selector.methods.singleOrNull { method ->
                method.parameterCount == 0 && method.returnType == Set::class.java &&
                    (method.genericReturnType as? ParameterizedType)
                        ?.actualTypeArguments?.singleOrNull() == HostCatalog.track
            }
            val popup = owner.declaredMethods.flatMap(HostCatalog::calls).filter {
                ";Ljava/util/Set;" in it.type().stringValue() &&
                    it.type().stringValue().endsWith(";Landroidx/compose/runtime/Composer;II)V")
            }.map(HostCatalog::resolve).distinct().single { method ->
                Modifier.isStatic(method.modifiers) && method.parameterCount == 7 &&
                    method.parameterTypes[0] == PopupState::class.java &&
                    method.parameterTypes[1] == Set::class.java &&
                    method.parameterTypes[3] == PopupMenuAnchor::class.java &&
                    HostCatalog.code(method).filterIsInstance<LoadConstantInstruction>().any {
                        (it.constantEntry() as? StringEntry)?.stringValue()?.contains("MultipleTrackPopupMenu (") == true
                    }
            }
            HostCatalog.requireSingleCall(owner, popup)
            NativeSongSelection(setter, scroll, keys, write, selectedTracks, popup, owner)
        }.getOrNull()
    }
}
