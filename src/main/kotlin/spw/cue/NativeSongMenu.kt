package spw.cue

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composer
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import com.moriafly.salt.ui.Text
import com.moriafly.salt.ui.UnstableSaltUiApi
import com.moriafly.salt.ui.popup.PopupMenuAnchor
import com.moriafly.salt.ui.popup.PopupMenuScope
import com.moriafly.salt.ui.popup.PopupState
import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import java.lang.classfile.constantpool.StringEntry
import java.lang.classfile.instruction.ConstantInstruction.LoadConstantInstruction
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

// One physical audio file, before any search, grouping, hiding or removal.
internal data class CueRemovalSource(val track: AlbumHookTarget.Track, val keys: List<String>) {
    override fun hashCode() = track.id.hashCode()

    fun exhausted(removed: Set<String>): Boolean =
        keys.isNotEmpty() && removed.isNotEmpty() && keys.all { it in removed }

    fun completes(selected: Set<String>, removed: Set<String>): Boolean =
        keys.any { it in selected && it !in removed } && keys.all { it in selected || it in removed }
}

internal class CueMenuEntry(val key: String, val source: CueRemovalSource)

internal data class CueSongMenuSelection @JvmOverloads constructor(
    val nativeTracks: Set<Any>, val cueEntries: Set<String>, val sources: Set<CueRemovalSource> = emptySet()
) {
    fun completedSources(removed: Set<String>): Set<Any> = sources.asSequence()
        .filter { it.track.entity !in nativeTracks && it.completes(cueEntries, removed) }
        .map { it.track.entity }.toCollection(linkedSetOf())

    fun promptWithSources(additional: Set<Any>): String {
        if (additional.isEmpty()) return prompt()
        val ordinary = if (nativeTracks.isEmpty()) "" else "、${nativeTracks.size} 首已勾选的普通歌曲（含整轨）"
        return "确定从音乐库中移除 ${cueEntries.size} 首 CUE 分轨$ordinary 吗？" +
            "其中 ${additional.size} 个音频文件的分轨将全部移除，对应整轨也会从音乐库移除。磁盘文件将保留。"
    }

    fun applyRemoval(removeNative: (Set<Any>) -> Unit, removeCues: (Set<String>) -> Unit) {
        if (nativeTracks.isNotEmpty()) removeNative(nativeTracks)
        removeCues(cueEntries)
    }

    fun prompt(): String = if (nativeTracks.isEmpty()) {
        "确定从音乐库中移除 ${cueEntries.size} 首 CUE 分轨吗？整轨音频和其他分轨将保留。"
    } else {
        "确定从音乐库中移除 ${nativeTracks.size} 首普通歌曲（含整轨）和 ${cueEntries.size} 首 CUE 分轨吗？" +
            "如已勾选整轨，该整轨及其全部分轨将一并离开音乐库。"
    }

    companion object {
        // Eligibility needs only the row IDs. Partition the native tracks when the menu actually opens.
        fun routableKeys(tracks: Set<*>, trackId: (Any) -> String, visibleCueEntry: (Any) -> String?): Set<String> {
            val keys = hashSetOf<String>()
            for (track in tracks) {
                if (track == null) continue
                val id = trackId(track)
                if (!id.startsWith(CUE_SONG_KEY_PREFIX)) continue
                if (visibleCueEntry(track) == null) return emptySet()
                keys.add(id)
            }
            return keys
        }

        fun from(tracks: Set<*>, isCue: (Any) -> Boolean, visibleCueEntry: (Any) -> String?): CueSongMenuSelection? {
            val native = LinkedHashSet<Any>()
            val entries = LinkedHashSet<String>()
            for (track in tracks) {
                if (track == null) continue
                if (isCue(track)) {
                    entries.add(visibleCueEntry(track) ?: return null)
                } else {
                    native.add(track)
                }
            }
            return if (entries.isEmpty()) null else CueSongMenuSelection(native, entries)
        }
    }
}

@OptIn(UnstableSaltUiApi::class)
internal class NativeCueMenuRequest(
    private val popup: PopupState,
    private val activeAnchor: MutableState<PopupMenuAnchor?>,
    private val selectedKeys: () -> Set<*>,
    private val resolveKeys: () -> Set<String>
) {
    // One request is shared by the rows of this list. Subscribe to the host selection even
    // when its track getter uses a cached collection. Never use the preview to commit a click.
    private val preview = derivedStateOf {
        if (selectedKeys().isEmpty()) emptySet() else resolveKeys()
    }

    fun checked(key: String) = key in selectedKeys()

    fun canOpen(key: String): Boolean = key in selectedKeys() && key in preview.value

    fun open(key: String, anchor: PopupMenuAnchor) {
        if (key !in selectedKeys() || key !in resolveKeys()) return
        anchor.open {
            activeAnchor.value = anchor
            popup.expend()
        }
    }
}

@OptIn(UnstableSaltUiApi::class, UnstableSpwWorkshopApi::class)
internal class NativeSongMenu @JvmOverloads constructor(
    private val popup: Method,
    private val hide: (Set<String>) -> Unit,
    private val remove: (Set<String>) -> Unit,
    private val removed: () -> Set<String> = { emptySet() }
) {
    private val owner = popup.declaringClass
    private val builder = resolveBuilder(owner)
    private val dialog = resolveDialog(owner)
    private val confirm = resolveRemoval(dialog).apply { check(trySetAccessible()) }
    private val component = HostCatalog.calls(dialog).single {
        it.type().stringValue() == "(Lkotlin/jvm/functions/Function0;Lkotlin/jvm/functions/Function0;Ljava/lang/String;" +
            "Ljava/lang/String;Landroidx/compose/ui/window/DialogProperties;Lkotlin/jvm/functions/Function2;" +
            "Ljava/lang/String;Ljava/lang/String;Landroidx/compose/runtime/Composer;II)V"
    }.let(HostCatalog::resolve)
    private val icon = HostCatalog.calls(dialog).single {
        it.type().stringValue() == "()Lkotlin/jvm/functions/Function2;"
    }.let(HostCatalog::resolve).invoke(null)

    // The native builder can iterate only real library tracks. Even a single CUE row
    // uses the host MultipleTrackPopupMenu, with an empty native set.
    private class MenuTracks(val selection: CueSongMenuSelection, val additional: Set<Any>) : Set<Any> by selection.nativeTracks {
        var removal: PopupState? = null
        val confirmed = AtomicBoolean()
    }
    private val activeEntries = WeakHashMap<PopupMenuAnchor, MenuTracks>()

    fun install(): AutoCloseable {
        val registrar = WorkshopApi.hookRegistrar
        val dialogHook = registrar.replaceComposable(
            dialog.declaringClass.name, dialog.name, owner.name,
            listOf(PopupState::class.java.name, Set::class.java.name), 50
        ) { call ->
            val state = call.arguments[0] as PopupState
            val tracks = call.arguments[1]
            if (tracks is MenuTracks) {
                tracks.removal = state
                if (state.expend) {
                    val cancel: () -> Unit = { state.dismiss() }
                    val accept: () -> Unit = { confirmSelection(tracks, state) }
                    // Same SPW dialog, icon and default buttons as RemoveTracksDialog.
                    component.invoke(null, cancel, accept, "从音乐库中移除", tracks.selection.promptWithSources(tracks.additional),
                        null, icon, null, null, currentComposer, 0, 208)
                }
            } else {
                dialog.invoke(null, state, tracks, currentComposer, 0)
            }
        }
        val items = try {
            registrar.hookMethod(builder.declaringClass.name, builder.name, builder.parameterTypes.map { it.name }, 50) {
                before { buildItems(it) }
            }
        } catch (error: Throwable) {
            dialogHook.close()
            throw error
        }
        return AutoCloseable {
            synchronized(activeEntries) { activeEntries.clear() }
            try { items.close() } finally { dialogHook.close() }
        }
    }

    fun buildItems(call: MethodHookParam) {
        if (call.isOriginalSkipped) return
        val tracks = call.args.firstOrNull() as? MenuTracks ?: return
        val scope = call.args.last() as PopupMenuScope
        val state = tracks.removal
        if (!active(tracks) || state == null || call.args[call.args.size - 3] !== state) {
            call.setResult(Unit)
            return
        }
        // Keep SPW's actual remove action (including the localized title and icon).
        // No album, playlist or file actions are valid for an empty native selection.
        val forwarded = if (tracks.isEmpty()) {
            NativeRemovalAction.copy(scope, state) { isolated ->
                try {
                    call.args[call.args.lastIndex] = isolated
                    call.setResult(call.invokeOriginal())
                } finally {
                    call.args[call.args.lastIndex] = scope
                }
            }
        } else {
            call.setResult(call.invokeOriginal())
            true
        }
        with(scope) {
            if (tracks.isEmpty() && !forwarded) {
                item(text = { Text("从音乐库中移除") }, onClick = { if (active(tracks)) state.expend() })
            }
            divider()
            val entries = tracks.selection.cueEntries
            item(text = { Text("从歌曲页隐藏所选分轨（${entries.size}）") }, onClick = {
                if (active(tracks)) hide(entries)
            })
        }
    }

    fun showing(state: PopupState, tracks: Set<*>) =
        state.expend || (tracks as? MenuTracks)?.removal?.expend == true

    fun confirmSelection(tracks: Set<*>, state: PopupState) {
        if (tracks !is MenuTracks || tracks.removal !== state || !state.expend ||
            !active(tracks) || !tracks.confirmed.compareAndSet(false, true)) return
        val latest = removed()
        if (tracks.selection.cueEntries.any { it in latest } ||
            tracks.selection.completedSources(latest) != tracks.additional) {
            state.dismiss()
            WorkshopApi.ui.toast("分轨状态已变化，请重新选择后再移除", WorkshopApi.Ui.ToastType.Warning)
            return
        }
        val confirmed = if (tracks.additional.isEmpty()) tracks.selection else
            tracks.selection.copy(nativeTracks = tracks.selection.nativeTracks + tracks.additional)
        if (confirmed.nativeTracks.isEmpty()) state.dismiss()
        // Preserve the host's playlist-protection option and its normal confirmation callback.
        // Do not enqueue any CUE changes if the host rejects the invocation.
        try {
            confirmed.applyRemoval({ real -> confirm.invoke(null, state, real) }, remove)
        } catch (error: ReflectiveOperationException) {
            state.dismiss()
            WorkshopApi.ui.toast("椒盐未能完成移除操作，分轨记录未修改", WorkshopApi.Ui.ToastType.Warning)
        }
    }

    fun removeReviewedSources(real: Set<Any>) {
        require(real.isNotEmpty() && real.all(HostCatalog.track::isInstance))
        // Reuse SPW's library-only action and its playlist protection setting.
        confirm.invoke(null, PopupState(true), real)
    }

    private fun active(tracks: MenuTracks) = synchronized(activeEntries) {
        activeEntries.values.any { it === tracks }
    }

    fun select(anchor: PopupMenuAnchor, selection: CueSongMenuSelection?, expanded: Boolean): Set<Any>? =
        synchronized(activeEntries) {
            val prior = activeEntries[anchor]
            if (prior != null && prior.selection == selection && !prior.confirmed.get()) return@synchronized prior
            if (selection == null || !expanded) {
                activeEntries.remove(anchor)
                return@synchronized null
            }
            MenuTracks(selection, selection.completedSources(removed())).also { activeEntries[anchor] = it }
        }

    @Composable
    fun render(state: PopupState, anchor: PopupMenuAnchor, tracks: Set<Any>, options: Any?) {
        key(tracks) {
            DisposableEffect(anchor, tracks) {
                onDispose {
                    synchronized(activeEntries) {
                        if (activeEntries[anchor] === tracks) activeEntries.remove(anchor)
                    }
                }
            }
            popup.invoke(null, state, tracks, options, anchor, currentComposer, 0, if (options == null) 4 else 0)
        }
    }

    companion object {
        fun resolveBuilder(owner: Class<*>): Method = owner.declaredMethods.single { method ->
            val types = method.parameterTypes
            types.firstOrNull() == Set::class.java && types.getOrNull(1) == HostCatalog.track &&
                types.takeLast(3) == listOf(PopupState::class.java, PopupState::class.java, PopupMenuScope::class.java) &&
                method.returnType == Unit::class.java && Modifier.isStatic(method.modifiers)
        }

        fun resolveDialog(caller: Class<*>): Method =
            caller.declaredMethods.flatMap(HostCatalog::calls)
                .filter { it.type().stringValue() ==
                    "(Lcom/moriafly/salt/ui/popup/PopupState;Ljava/util/Set;Landroidx/compose/runtime/Composer;I)V" }
                .map(HostCatalog::resolve).distinct().single { method ->
                    HostCatalog.code(method).filterIsInstance<LoadConstantInstruction>().any {
                        (it.constantEntry() as? StringEntry)?.stringValue()?.contains("RemoveTracksDialog (RemoveTracksDialog.kt:") == true
                    }
                }.also { HostCatalog.requireSingleCall(caller, it) }

        private fun resolveRemoval(dialog: Method): Method =
            dialog.declaringClass.declaredMethods.single { method ->
                method.parameterTypes.contentEquals(arrayOf(PopupState::class.java, Set::class.java)) &&
                    HostCatalog.calls(method).any {
                        it.owner().asInternalName() == "com/xuncorp/voxzen/service/RepoService" &&
                            it.name().stringValue() == "deleteTrack" &&
                            it.type().stringValue() == "(Z[Lcom/xuncorp/voxzen/data/entity/Track;)V"
                    }
            }
    }
}
