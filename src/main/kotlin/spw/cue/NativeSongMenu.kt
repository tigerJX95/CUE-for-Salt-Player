package spw.cue

import androidx.compose.runtime.Composer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import com.moriafly.salt.ui.Text
import com.moriafly.salt.ui.UnstableSaltUiApi
import com.moriafly.salt.ui.popup.PopupMenuAnchor
import com.moriafly.salt.ui.popup.PopupActionMenu
import com.moriafly.salt.ui.popup.PopupMenuScope
import com.moriafly.salt.ui.popup.PopupState
import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import java.lang.classfile.constantpool.StringEntry
import java.lang.classfile.instruction.ConstantInstruction.LoadConstantInstruction
import java.lang.reflect.Method
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal data class CueSongMenuSelection(val nativeTracks: Set<Any>, val cueEntries: Set<String>) {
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
internal class NativeSongMenu(
    private val popupItems: Method,
    private val caller: Class<*>,
    private val hide: (Set<String>) -> Unit,
    private val remove: (Set<String>) -> Unit
) {
    // The host's remembered dialog callback must refresh when only the CUE selection changes.
    private class MenuTracks(val selection: CueSongMenuSelection) : Set<Any> by selection.nativeTracks {
        val confirmed = AtomicBoolean()
    }
    private val activeEntries = WeakHashMap<PopupMenuAnchor, MenuTracks>()

    fun install(): AutoCloseable {
        val items = WorkshopApi.hookRegistrar.appendContent(
            popupItems.declaringClass.name, popupItems.name, caller.name, "items", PopupMenuScope::class.java,
            popupItems.parameterTypes.takeWhile { it != Composer::class.java }.map { it.name }, 50
        ) { scope, call ->
            val anchor = call.arguments.filterIsInstance<PopupMenuAnchor>().singleOrNull()
            if (anchor != null) appendForAnchor(scope, anchor)
        }
        val confirmation = runCatching {
            val method = resolveRemoval(caller)
            WorkshopApi.hookRegistrar.hookMethod(
                method.declaringClass.name, method.name, method.parameterTypes.map { it.name }, 50
            ) {
                after { afterRemoval(it) }
            }
        }.getOrNull()
        return AutoCloseable {
            synchronized(activeEntries) { activeEntries.clear() }
            try { confirmation?.close() } finally { items.close() }
        }
    }

    fun afterRemoval(call: MethodHookParam) {
        if (call.throwable != null || call.isOriginalSkipped) return
        val tracks = call.args.getOrNull(1) as? MenuTracks ?: return
        if (tracks.isEmpty()) return
        val confirmed = synchronized(activeEntries) {
            activeEntries.values.any { it === tracks } && tracks.confirmed.compareAndSet(false, true)
        }
        if (confirmed) remove(tracks.selection.cueEntries)
    }

    fun appendForAnchor(scope: PopupMenuScope, anchor: PopupMenuAnchor) {
        val tracks = activeEntriesFor(anchor) ?: return
        val entries = tracks.selection.cueEntries
        with(scope) {
            if (tracks.isNotEmpty()) divider()
            item(text = { Text("从曲库移除所选分轨（${entries.size}）") }, onClick = {
                if (activeEntriesFor(anchor) === tracks) remove(entries)
            })
            item(text = { Text("从歌曲页隐藏所选分轨（${entries.size}）") }, onClick = {
                if (activeEntriesFor(anchor) === tracks) hide(entries)
            })
        }
    }

    @Composable
    fun cueOnlyMenu(state: PopupState, anchor: PopupMenuAnchor) {
        PopupActionMenu(expanded = state.expend, onDismissRequest = state::dismiss, anchor = anchor) {
            appendForAnchor(this, anchor)
        }
    }

    fun select(anchor: PopupMenuAnchor, selection: CueSongMenuSelection?, expanded: Boolean): Set<Any>? =
        synchronized(activeEntries) {
            val prior = activeEntries[anchor]
            if (prior != null && prior.selection == selection) return@synchronized prior
            if (selection == null || !expanded) {
                activeEntries.remove(anchor)
                return@synchronized null
            }
            MenuTracks(selection).also { activeEntries[anchor] = it }
        }

    private fun activeEntriesFor(anchor: PopupMenuAnchor): MenuTracks? =
        synchronized(activeEntries) { activeEntries[anchor] }

    companion object {
        fun resolve(popup: Method): Method {
            val owner = popup.declaringClass
            val call = owner.declaredMethods.flatMap(HostCatalog::calls).single {
                it.owner().asInternalName() == "com/moriafly/salt/ui/popup/PopupActionMenuKt" &&
                    it.name().stringValue().startsWith("PopupActionMenu-")
            }
            return HostCatalog.resolve(call).also { HostCatalog.requireSingleCall(owner, it) }
        }

        fun resolveRemoval(caller: Class<*>): Method {
            val dialog = caller.declaredMethods.flatMap(HostCatalog::calls)
                .filter { it.type().stringValue() ==
                    "(Lcom/moriafly/salt/ui/popup/PopupState;Ljava/util/Set;Landroidx/compose/runtime/Composer;I)V" }
                .map(HostCatalog::resolve).distinct().single { method ->
                    HostCatalog.code(method).filterIsInstance<LoadConstantInstruction>().any {
                        (it.constantEntry() as? StringEntry)?.stringValue()?.contains("RemoveTracksDialog (RemoveTracksDialog.kt:") == true
                    }
                }
            return dialog.declaringClass.declaredMethods.single { method ->
                method.parameterTypes.contentEquals(arrayOf(PopupState::class.java, Set::class.java)) &&
                    HostCatalog.calls(method).any {
                        it.owner().asInternalName() == "com/xuncorp/voxzen/service/RepoService" &&
                            it.name().stringValue() == "deleteTrack" &&
                            it.type().stringValue() == "(Z[Lcom/xuncorp/voxzen/data/entity/Track;)V"
                    }
            }
        }
    }
}
