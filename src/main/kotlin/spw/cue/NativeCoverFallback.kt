package spw.cue

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.TextUnit
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.UiHookCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.lang.classfile.ClassFile
import java.lang.classfile.Instruction
import java.lang.classfile.instruction.ConstantInstruction
import java.nio.file.Path
import java.lang.classfile.instruction.InvokeInstruction
import java.lang.invoke.MethodType
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier as JvmModifier
import java.lang.reflect.ParameterizedType
import java.io.IOException

@OptIn(UnstableSpwWorkshopApi::class)
internal class NativeCoverFallback private constructor(
    val render: Method,
    private val albumHeader: Header?,
    private val gridCaller: String?,
    private val artistCaller: String?,
    private val songCaller: String?,
    private val platformPath: Method?
) {
    private data class Header(val entry: Method, val body: Method, val decorator: Class<*>, val groups: Field)

    // Only the new loader exposes this check. It reads the player's existing miss
    // cache and handles an empty VRI without waiting for the placeholder lambda.
    private val missingCover = runCatching {
        render.declaringClass.getMethod("shouldShowCoverPlaceholder", render.parameterTypes[2], render.parameterTypes[0])
    }.getOrNull()
    private val listLoader by lazy {
        if (missingCover == null) null else runCatching {
            HostCatalog.type("com.xuncorp.voxzen.image.CoverImageLoaderKt")
                .getMethod("getListCoverLoader").invoke(null) as Lazy<*>
        }.getOrNull()
    }

    private fun nativeMissing(args: List<Any?>): Boolean {
        val check = missingCover ?: return false
        return runCatching {
            val loader = args[2] ?: listLoader?.value ?: return false
            check.invoke(null, loader, args[0]) == true
        }.getOrDefault(false)
    }

    private val localSources = staticCompositionLocalOf<List<AlbumCueSource>> { emptyList() }
    private val localTrackIds = staticCompositionLocalOf<List<String>> { emptyList() }
    private val localAlbumPath = staticCompositionLocalOf<Path?> { null }
    private val localArtist = staticCompositionLocalOf<CatalogCoverQuery?> { null }
    private val artistCovers = CatalogCueCover()

    fun install(
        active: () -> Boolean, trackIds: (List<*>) -> List<List<String>>, refresh: AlbumCueRefresh,
        artwork: () -> NativeAlbumCue.Artwork?,
        onAlbumRead: (List<String>, List<AlbumCueSource>) -> Unit,
        report: (String) -> Unit, reportStatistics: (String) -> Unit
    ): AutoCloseable {
        val header = checkNotNull(albumHeader) { "未找到专辑详情封面调用" }
        val registrar = WorkshopApi.hookRegistrar
        val caller = header.entry.declaringClass
        HostCatalog.requireSingleCall(caller, render)
        HostCatalog.requireSingleCall(header.decorator, header.entry)
        val imageHook = installAlbumNote(header.body, true, active, report) ?: registrar.replaceComposable(
            render.declaringClass.name, render.name, caller.name, render.composeParameters(), 50
        ) { call ->
            cover(call, active, refresh, artwork, report)
        }
        val statistics = try {
            AlbumHeaderStatistics.create(header.body).also {
                reportStatistics("等待识别分轨")
            }
        } catch (error: Exception) {
            reportStatistics("沿用原生计数（${error.javaClass.simpleName}）")
            null
        } catch (error: LinkageError) {
            reportStatistics("宿主接口不兼容，沿用原生计数")
            null
        }
        val headerHook = try {
            registrar.replaceComposable(
                caller.name, header.entry.name, header.decorator.name, header.entry.composeParameters(), 50
            ) { call ->
                albumHeader(call, header, trackIds, active, refresh, onAlbumRead, report, statistics, reportStatistics)
            }
        } catch (error: Throwable) {
            runCatching { imageHook.close() }
            throw error
        }
        return AutoCloseable {
            try {
                headerHook.close()
            } finally {
                imageHook.close()
            }
        }
    }

    fun installGrid(active: () -> Boolean, report: (String) -> Unit): AutoCloseable {
        val album = HostCatalog.type("com.xuncorp.voxzen.data.entity.Album")
        val title = album.getMethod("getTitle")
        val artist = album.getMethod("getArtist")
        return installCatalogContext(checkNotNull(gridCaller) { "未找到专辑卡片封面调用" },
            "AlbumCover (AlbumCover.kt:", album, listOf(Boolean::class.javaPrimitiveType!!), active, report
        ) { item -> CatalogCoverQuery(artist.invoke(item) as String, true, title.invoke(item) as String) }
    }

    fun installArtists(active: () -> Boolean, report: (String) -> Unit): AutoCloseable {
        val artist = HostCatalog.type("com.xuncorp.voxzen.data.entity.Artist")
        val name = artist.getMethod("getName")
        val albumArtist = artist.getMethod("isAlbumArtist")
        return installCatalogContext(checkNotNull(artistCaller) { "未找到艺术家头像封面调用" },
            "ArtistCoverImage (ArtistCoverImage.kt:", artist, emptyList(), active, report
        ) { item -> CatalogCoverQuery(name.invoke(item) as String, albumArtist.invoke(item) as Boolean) }
    }

    private fun installCatalogContext(
        callerName: String, marker: String, entity: Class<*>, extraTypes: List<Class<*>>,
        active: () -> Boolean, report: (String) -> Unit, queryFor: (Any) -> CatalogCoverQuery
    ): AutoCloseable {
        val caller = HostCatalog.type(callerName)
        val entry = catalogEntry(caller, marker, extraTypes)
        val binding = CatalogEntityBinding.resolve(entry.parameterTypes.first(), entity)
        val album = entity.name == "com.xuncorp.voxzen.data.entity.Album"
        val rawCover = if (album) entity.getMethod("getCover") else null
        val portrait = if (!album && missingCover != null) runCatching { portraitAdapter(entry) }.getOrNull() else null
        val callers = HostCatalog.callersOf(entry).filterNot { portrait != null && it == caller }
        check(callers.isNotEmpty()) { "未找到封面上下文调用" }
        val hooks = mutableListOf<AutoCloseable>()
        try {
            for (owner in callers) {
                HostCatalog.requireSingleCall(owner, entry)
                hooks += WorkshopApi.hookRegistrar.replaceComposable(
                    caller.name, entry.name, owner.name, entry.composeParameters(), 50
                ) { call ->
                    val item = call.arguments.firstOrNull()
                    val data = if (item != null && active()) runCatching { binding.read(item) }.getOrNull() else null
                    val query = data?.let { runCatching { queryFor(it) }.getOrNull() }
                    if (portrait != null) {
                        renderPortrait(call, entry, portrait, data, query, active, report)
                        return@replaceComposable
                    }
                    val audio = if (data != null && rawCover != null) remember(data) {
                        runCatching { LibraryProbe.localPath(rawCover.invoke(data) as? String) }.getOrNull()
                    } else null
                    CompositionLocalProvider(localArtist provides query, localAlbumPath provides audio) {
                        val defaults = if (call.arguments.getOrNull(1) == null) 1 shl 1 else 0
                        invoke(entry, call.arguments, currentComposer, defaults)
                    }
                }
            }
            if (portrait == null) {
                val placeholder = if (album) installAlbumNote(entry, false, active, report)
                    else installArtistInitial(entry, active, report)
                hooks += placeholder ?: installFileCover(caller.name, active, report, useArtistArtwork = true)
            }
            if (!album) portraitMode = when {
                portrait != null -> "外层头像 · 等待列表"
                missingCover != null -> "兼容回退 · 等待头像"
                else -> "已注册，等待艺术家头像绘制"
            }
        } catch (error: Throwable) {
            hooks.asReversed().forEach { runCatching { it.close() } }
            throw error
        }
        return AutoCloseable { hooks.asReversed().forEach { runCatching { it.close() } } }
    }

    var portraitMode = "等待艺术家头像"
        private set

    // The 1.21 list supplies the complete artist and already-clipped modifier.
    // Provide the fallback to the host loader here, outside its nested lambdas.
    internal class PortraitAdapter(
        val model: (Any, Any) -> Any, val size: Method, val initial: Method, val unbox: Method
    ) {
        private var entered = 0
        private var missing = 0
        private var painted = 0
        private var result = "等待原生结果"

        @Synchronized fun event(stage: Int, report: (String) -> Unit, message: String? = null) {
            when (stage) {
                0 -> entered++
                1 -> missing++
                2 -> painted++
            }
            if (message != null) result = message
            report("外层头像 · 进入=$entered · 缺图=$missing · 补图=$painted · $result")
        }
    }

    internal fun portraitAdapter(entry: Method): PortraitAdapter? {
        if (missingCover == null) return null
        val wrapper = entry.parameterTypes.first()
        val artist = HostCatalog.type("com.xuncorp.voxzen.data.entity.Artist")
        val metadata = HostCatalog.accessors(wrapper.getConstructor(artist, Long::class.javaPrimitiveType))[1]
        val owner = entry.declaringClass
        val composer = Composer::class.java
        val int = Int::class.javaPrimitiveType
        val body = owner.declaredMethods.single {
            it.parameterTypes.toList() == listOf(wrapper, BoxWithConstraintsScope::class.java, composer, int)
        }
        val initial = owner.declaredMethods.single {
            it.parameterTypes.toList() == listOf(wrapper, Long::class.javaPrimitiveType, BoxScope::class.java, composer, int)
        }
        check(JvmModifier.isStatic(initial.modifiers) && initial.returnType == Unit::class.java && initial.trySetAccessible())
        val calls = HostCatalog.calls(body)
        val model = render.parameterTypes[0]
        val vri = model.getMethod("getVri").returnType
        val toVri = HostCatalog.resolve(calls.single {
            it.type().stringValue() == "(Ljava/lang/String;)" + vri.descriptorString()
        })
        val size = HostCatalog.resolve(calls.single {
            it.type().stringValue() == "(II)" + render.parameterTypes[1].descriptorString()
        })
        check(JvmModifier.isStatic(toVri.modifiers) && JvmModifier.isStatic(size.modifiers))
        val kind = HostCatalog.type("com.xuncorp.voxzen.image.ArtworkKind")
        val portrait = kind.getField("Artist").get(null)
        val long = Long::class.javaPrimitiveType
        val constructor = model.getConstructor(vri, long, long, int, kind)
        val cover = artist.getMethod("getCover")
        val modified = artist.getMethod("getCoverModifiedTime")
        val revision = artist.getMethod("getCoverRevision")
        return PortraitAdapter({ item, data ->
            constructor.newInstance(toVri.invoke(null, cover.invoke(data)), modified.invoke(data),
                metadata.invoke(item), revision.invoke(data), portrait)
        }, size, initial, TextUnit::class.java.getMethod("unbox-impl"))
    }

    @Composable
    private fun renderPortrait(
        call: UiHookCall, entry: Method, adapter: PortraitAdapter, data: Any?, query: CatalogCoverQuery?,
        active: () -> Boolean, report: (String) -> Unit
    ) {
        val item = call.arguments.firstOrNull()
        val modifier = call.arguments.getOrNull(1) as? Modifier
        val model = remember(item, data) {
            if (item == null || data == null) null else runCatching { adapter.model(item, data) }.getOrNull()
        }
        if (!active() || model == null || query == null || query.name.isBlank() || modifier == null) {
            invoke(entry, call.arguments, currentComposer, if (modifier == null) 2 else 0)
            SideEffect { if (active()) adapter.event(3, report, "保留原生头像 · 参数不完整") }
            return
        }
        key(query, model) {
            DisposableEffect(Unit) {
                if (active()) adapter.event(0, report)
                onDispose {}
            }
            BoxWithConstraints(modifier) {
                val size = remember(constraints.maxWidth, constraints.maxHeight) {
                    adapter.size.invoke(null, constraints.maxWidth, constraints.maxHeight)
                }
                val initialsSize = with(LocalDensity.current) { minOf(maxWidth, maxHeight).toSp() * 0.5f }
                val placeholder: @Composable BoxScope.() -> Unit = {
                    DisposableEffect(Unit) {
                        if (active()) adapter.event(1, report, "读取关联封面")
                        onDispose {}
                    }
                    val image = if (active()) artistArtwork(query, null, active, {
                        adapter.event(3, report, it)
                    }, portrait = true) else null
                    if (image == null) {
                        // Use the original BoxScope content, including native font size
                        // and background. No second image request or text interception.
                        invoke(adapter.initial, listOf(item, adapter.unbox.invoke(initialsSize), this), currentComposer)
                    } else {
                        Image(image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                        DisposableEffect(image) {
                            if (active()) adapter.event(2, report, "已绘制关联专辑图")
                            onDispose {}
                        }
                    }
                }
                invoke(render, listOf(model, size, null, Modifier.matchParentSize(), ContentScale.Crop, placeholder),
                    currentComposer, defaults = coverDefaults(null, ContentScale.Crop))
            }
        }
    }

    // ArtistCoverImage has a dedicated BoxScope lambda for the initial. Only
    // intercept its one plain Text call, never artist names elsewhere on the page.
    internal fun artistInitialSite(entry: Method): Method? {
        if (missingCover == null) return null
        val caller = entry.declaringClass
        val body = caller.declaredMethods.single {
            JvmModifier.isStatic(it.modifiers) && it.returnType == Unit::class.java &&
                it.parameterTypes.toList() == listOf(entry.parameterTypes.first(), Long::class.javaPrimitiveType,
                    BoxScope::class.java, Composer::class.java, Int::class.javaPrimitiveType)
        }
        val code = HostCatalog.code(body).filterIsInstance<Instruction>()
        val calls = code.filterIsInstance<InvokeInstruction>()
        check(calls.any { it.owner().asInternalName() == "com/xuncorp/voxzen/data/entity/Artist" &&
            it.name().stringValue() == "getName" })
        check(calls.any { it.name().stringValue() == "firstOrNull" &&
            it.type().stringValue() == "(Ljava/lang/CharSequence;)Ljava/lang/Character;" })
        val call = calls.single { it.owner().asInternalName() == "com/moriafly/salt/ui/TextKt" &&
            it.name().stringValue().startsWith("Text-") }
        val mask = code[code.indexOf(call) - 1] as ConstantInstruction
        check((mask.constantValue() as? Number)?.toInt() == INITIAL_DEFAULTS)
        val text = HostCatalog.resolve(call)
        val types = text.parameterTypes
        check(types.size == 21 && types[0] == String::class.java && types[1] == Modifier::class.java &&
            types[3] == Long::class.javaPrimitiveType && types[17] == Composer::class.java &&
            types.drop(18).all { it == Int::class.javaPrimitiveType })
        HostCatalog.requireSingleCall(caller, text)
        return text
    }

    private fun installArtistInitial(
        entry: Method, active: () -> Boolean, report: (String) -> Unit
    ): AutoCloseable? {
        return try {
            val text = artistInitialSite(entry) ?: return null
            WorkshopApi.hookRegistrar.replaceComposable(
                text.declaringClass.name, text.name, entry.declaringClass.name, text.composeParameters(), 50
            ) { call -> artistInitial(call, text, active, report) }
        } catch (_: Exception) {
            null
        } catch (_: LinkageError) {
            null
        }
    }

    @Composable
    private fun artistInitial(
        call: UiHookCall, text: Method, active: () -> Boolean, report: (String) -> Unit
    ) {
        // The initial is only a consistency check. Use the full artist identity
        // and role from the current card, including when Compose reuses a cell.
        val query = localArtist.current?.takeIf {
            active() && it.album == null && it.name.isNotBlank() && call.arguments.firstOrNull() == it.name.take(1)
        }
        val image = if (query == null) null else key(query) {
            artistArtwork(query, null, active, report, portrait = true)
        }
        if (image != null) {
            Image(image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            SideEffect { if (active()) report("已在首字占位处绘制 CUE 专辑封面") }
        } else {
            // SaltUI Text has 17 arguments and two Compose change words.
            val args = call.arguments + listOf(currentComposer, 0, 0, INITIAL_DEFAULTS)
            try {
                text.invoke(null, *args.toTypedArray())
            } catch (error: InvocationTargetException) {
                throw error.targetException
            }
            if (query == null) SideEffect { if (active()) report("首字占位未关联艺术家，保留原生头像") }
        }
    }

    // Alpha's two empty states have dedicated icon callers. Leave the entire native
    // loader, including default arguments, cache and shared transitions, in control.
    // Resolve only the Function3 passed to this exact AudioCoverImage call.
    internal fun albumNoteSite(body: Method): Pair<Class<*>, Method>? {
        if (missingCover == null) return null
        val calls = HostCatalog.calls(body)
        val index = calls.indices.single { i ->
            val call = calls[i]
            call.owner().asInternalName() == render.declaringClass.name.replace('.', '/') &&
                call.name().stringValue() == render.name && call.type().stringValue() == render.hostDescriptor()
        }
        val getter = calls[index - 1]
        check(getter.type().stringValue() == "()Lkotlin/jvm/functions/Function3;")
        val owner = HostCatalog.type(getter.owner().asInternalName())
        val note = owner.declaredMethods.single {
            JvmModifier.isStatic(it.modifiers) && it.returnType == Unit::class.java &&
                it.parameterTypes.toList() == listOf(BoxScope::class.java, Composer::class.java, Int::class.javaPrimitiveType)
        }
        val icon = HostCatalog.calls(note).single {
            it.owner().asInternalName() == "com/moriafly/salt/ui/IconKt" &&
                it.name().stringValue().startsWith("Icon-") &&
                it.type().stringValue() == "(Landroidx/compose/ui/graphics/painter/Painter;Ljava/lang/String;" +
                    "Landroidx/compose/ui/Modifier;JLandroidx/compose/runtime/Composer;II)V"
        }.let(HostCatalog::resolve)
        HostCatalog.requireSingleCall(owner, icon)
        return owner to icon
    }

    private fun installAlbumNote(
        body: Method, detail: Boolean, active: () -> Boolean, report: (String) -> Unit
    ): AutoCloseable? {
        return try {
            val (owner, icon) = albumNoteSite(body) ?: return null
            WorkshopApi.hookRegistrar.replaceComposable(
                icon.declaringClass.name, icon.name, owner.name, icon.composeParameters(), 50
            ) { call -> albumNote(call, icon, detail, active, report) }
        } catch (_: Exception) {
            null // Preserve the image-level hook on hosts with different placeholder layouts.
        } catch (_: LinkageError) {
            null
        }
    }

    @Composable
    private fun albumNote(
        call: UiHookCall, icon: Method, detail: Boolean, active: () -> Boolean, report: (String) -> Unit
    ) {
        val sources = if (detail) localSources.current else emptyList()
        val ids = if (detail) localTrackIds.current else emptyList()
        val query = if (detail) null else localArtist.current?.takeIf { !it.album.isNullOrBlank() }
        val path = if (detail) null else localAlbumPath.current
        val image = when {
            !active() -> null
            detail && sources.isNotEmpty() -> albumArtwork(ids, sources, active)
            query != null -> key(query, path) { artistArtwork(query, path, active, report) }
            else -> null
        }
        if (image == null) {
            invoke(icon, call.arguments, currentComposer, defaults = 0)
        } else {
            // The original modifier scales just the note to 67%. The surrounding
            // box already owns the square size, rounded clip, border and transition.
            Image(image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
        SideEffect {
            if (active()) report(when {
                image != null -> if (detail) "已在详情音符位置绘制专辑封面" else "已在卡片音符位置绘制专辑封面"
                detail -> "详情音符已进入 · 音源 ${ids.size} · CUE 匹配 ${sources.size} · 暂无图片"
                query == null -> "卡片音符已进入 · 未关联专辑"
                else -> "卡片音符已进入 · 已关联专辑，暂无图片"
            })
        }
    }

    fun installSongs(active: () -> Boolean, report: (String) -> Unit): AutoCloseable =
        installFileCover(checkNotNull(songCaller) { "未找到歌曲封面调用" }, active, report, useSongArtwork = true)

    private fun installFileCover(
        caller: String, active: () -> Boolean, report: (String) -> Unit, useSongArtwork: Boolean = false,
        useArtistArtwork: Boolean = false
    ): AutoCloseable {
        val getVri = render.parameterTypes[0].getMethod("getVri")
        val toPlatformPath = platformPath
        check(useSongArtwork || toPlatformPath != null) { "未找到宿主音频路径转换器" }
        HostCatalog.requireSingleCall(HostCatalog.type(caller), render)
        return WorkshopApi.hookRegistrar.replaceComposable(
            render.declaringClass.name, render.name, caller, render.composeParameters(), 50
        ) { call ->
            val model = call.arguments.firstOrNull()
            val songArtwork = if (useSongArtwork && active()) LocalCueSongArtwork.current else null
            val artistQuery = if (useArtistArtwork && active()) localArtist.current else null
            val path = if (songArtwork == null && active() && model != null && toPlatformPath != null) runCatching {
                LibraryProbe.localPath(toPlatformPath.invoke(null, getVri.invoke(model)) as? String)
            }.getOrNull() else null
            coverWithPlaceholder(call, active(), { found ->
                if (found && active()) report("已绘制同目录封面")
            }) {
                when {
                    !active() -> null
                    songArtwork != null -> songArtwork.image()
                    artistQuery != null -> key(artistQuery, path, model) { artistArtwork(artistQuery, path, active, report) }
                    path != null -> key(path, model) { gridArtwork(path, report) }
                    else -> {
                        SideEffect { report("原生无封面，宿主音频路径不可用") }
                        null
                    }
                }
            }
        }
    }

    @Composable
    private fun artistArtwork(
        query: CatalogCoverQuery, path: Path?, active: () -> Boolean, report: (String) -> Unit,
        portrait: Boolean = false
    ): ImageBitmap? = produceState<ImageBitmap?>(null, query, path) {
        try {
            val image = runInterruptible(gridReads) {
                if (portrait) return@runInterruptible artistCovers.loadPortrait(query, active)?.toComposeImageBitmap()
                val direct = try {
                    path?.takeIf { CueDiscovery.find(it) != null }?.let { FolderCover.loadCatalog(it) }
                } catch (_: IOException) {
                    null
                } catch (_: SecurityException) {
                    null
                } catch (_: IllegalStateException) {
                    null
                } catch (_: IllegalArgumentException) {
                    null
                }
                (direct ?: artistCovers.load(query, path, active))?.toComposeImageBitmap()
            }
            if (active()) {
                value = image
                report(if (image == null) "艺术家关联的 CUE 未找到可读取封面" else "已读取艺术家关联的 CUE 专辑封面")
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (active()) report("读取艺术家封面失败：${error.javaClass.simpleName}")
        }
    }.value

    @Composable
    private fun gridArtwork(path: Path, report: (String) -> Unit): ImageBitmap? =
        produceState<ImageBitmap?>(null, path) {
            report("原生无封面，正在查找同目录 CUE 和图片")
            try {
                val (image, status) = runInterruptible(gridReads) {
                    if (CueDiscovery.find(path) == null) {
                        null to "路径已解析，未找到匹配的同目录 CUE"
                    } else {
                        val cover = FolderCover.loadCatalog(path)?.toComposeImageBitmap()
                        cover to if (cover == null) "CUE 已匹配，未找到可读取的同目录封面" else "已读取同目录封面"
                    }
                }
                value = image
                report(status)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                report("查找同目录封面失败：${error.javaClass.simpleName}")
            }
        }.value

    @Composable
    private fun albumHeader(
        call: UiHookCall, header: Header, trackIds: (List<*>) -> List<List<String>>, active: () -> Boolean,
        refresh: AlbumCueRefresh, onAlbumRead: (List<String>, List<AlbumCueSource>) -> Unit,
        report: (String) -> Unit, statistics: AlbumHeaderStatistics?, reportStatistics: (String) -> Unit
    ) {
        val groups = call.arguments.firstOrNull()?.let { state ->
            (header.groups.get(state) as? List<*>)?.let(trackIds)
        }.orEmpty()
        val ids = groups.flatten()
        val sources = key(ids, refresh.revision(ids)) {
            produceState<List<AlbumCueSource>>(emptyList()) {
                try {
                    val loaded = runInterruptible(gridReads) {
                        val sources = LibraryProbe.findAlbumCueSources(ids, active)
                        if (active() && sources.isNotEmpty()) try {
                            onAlbumRead(ids, sources)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: InterruptedException) {
                            throw error
                        } catch (error: Exception) {
                            // A failed migration must not hide the original album or manual recovery.
                            CueSessionTrace.add("旧记录自动恢复已跳过 ${error.javaClass.simpleName}")
                        }
                        sources
                    }
                    if (active()) value = loaded
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (active()) report("专辑 CUE 读取失败：${error.javaClass.simpleName}")
                }
            }.value
        }
        SideEffect {
            if (active()) report("页头已关联 ${ids.size} 个音源 · CUE 匹配 ${sources.size} 个")
        }
        val counts = albumHeaderCount(groups, sources.associate {
            it.trackId to CueRemoval.visibleAlbum(it.cue).tracks.size
        })
        val state = call.arguments.firstOrNull()
        val displayState = remember(state, counts, statistics, active()) {
            if (state == null || counts == null || statistics == null || !active()) null
            else runCatching { statistics.stateWithCount(state, counts.tracks) }
        }
        val projected = displayState?.getOrNull()
        val arguments = if (projected == null) call.arguments else listOf(projected) + call.arguments.drop(1)
        CompositionLocalProvider(localTrackIds provides ids, localSources provides sources) {
            invoke(header.entry, arguments, currentComposer)
        }
        SideEffect {
            if (active() && statistics != null) {
                val status = when {
                    projected != null && counts != null -> "已应用 · ${counts.discs} 碟 · ${counts.tracks} 轨" +
                        if (counts.tracks == 0 && sources.isNotEmpty() && sources.all { CueRemoval.fullyRemoved(it.cue) })
                            " · ${sources.sumOf { it.cue.tracks.size }} 条分轨均已移除，可在专辑详情恢复" else ""
                    displayState?.isFailure == true -> "无法构建统计视图，沿用原生计数"
                    else -> "未识别到可统计的分轨，沿用原生计数"
                }
                reportStatistics(status)
            }
        }
    }

    @Composable
    private fun cover(
        call: UiHookCall, active: () -> Boolean, refresh: AlbumCueRefresh,
        artwork: () -> NativeAlbumCue.Artwork?, report: (String) -> Unit
    ) {
        val ids = localTrackIds.current
        val sources = localSources.current
        val row = artwork()?.takeIf { it.trackId == ids.singleOrNull() && it.revision == refresh.revision(ids) }
        val model = call.arguments.firstOrNull()
        val path = remember(model) {
            runCatching {
                val vri = render.parameterTypes.first().getMethod("getVri").invoke(model)
                LibraryProbe.localPath(platformPath?.invoke(null, vri) as? String)
            }.getOrNull()
        }
        // The Alpha may compose the cover separately from the list. Use only
        // that model's own verified local CUE when no header sources are available.
        val enabled = active() && (ids.isNotEmpty() || path != null)
        if (active()) SideEffect {
            report(if (enabled) "已进入专辑封面 · 关联 ${ids.size} 个音源" else "已进入封面绘制，未关联整轨")
        }
        coverWithPlaceholder(call, enabled, { found ->
            if (active()) report(if (found) "已绘制专辑目录封面" else "原生封面缺失，等待匹配的目录图片")
        }) {
            when {
                !active() -> null
                row != null -> row.image
                sources.isNotEmpty() -> albumArtwork(ids, sources, active)
                path != null -> key(path, model) { gridArtwork(path, report) }
                else -> null
            }
        }
    }

    @Composable
    private fun albumArtwork(ids: List<String>, sources: List<AlbumCueSource>, active: () -> Boolean): ImageBitmap? =
        key(ids, sources) {
            produceState<ImageBitmap?>(null) {
                if (sources.isEmpty() || !active()) return@produceState
                try {
                    value = runInterruptible(gridReads) {
                        val files = sources.map { it.audio }
                        (FolderCover.loadAlbum(files) ?: artistCovers.albumFallback(
                            sources.map { it.trackId to it.audio }, active
                        ))?.toComposeImageBitmap()
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // Preserve the host placeholder when a library source or image is unavailable.
                }
            }.value
        }

    @Composable
    private fun coverWithPlaceholder(
        call: UiHookCall, useFallback: Boolean, onFallback: (Boolean) -> Unit,
        imageFor: @Composable () -> ImageBitmap?
    ) {
        val args = call.arguments.toMutableList()
        val placeholder = args[5]
        // A confirmed native miss can be filled at the image call itself. Keep
        // the original sizing, clipping and shared-transition modifier. Do not
        // issue a second request when the same composition falls back to Coil.
        val missing = useFallback && nativeMissing(args)
        val prepared = if (missing) imageFor() else null
        if (prepared != null) {
            Image(prepared, null, args[3] as? Modifier ?: Modifier, contentScale = args[4] as? ContentScale ?: ContentScale.Crop)
            SideEffect { onFallback(true) }
            return
        }
        // For an uncached failure the placeholder is reached only after decoding.
        if (useFallback && !missing && (placeholder == null || Function3::class.java.isInstance(placeholder))) {
            val fallback: @Composable BoxScope.() -> Unit = {
                val image = imageFor()
                if (image != null) {
                    Image(image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                } else if (placeholder != null) {
                    invokePlaceholder(placeholder, this, currentComposer)
                }
                SideEffect { onFallback(image != null) }
            }
            args[5] = fallback
        }
        invoke(render, args, currentComposer, defaults = coverDefaults(args[2], args[4]))
    }

    private fun invokePlaceholder(placeholder: Any?, scope: BoxScope, composer: Composer) {
        try {
            placeholderInvoke.invoke(placeholder, scope, composer, 0)
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }
    }

    private fun invoke(method: Method, args: List<Any?>, composer: Composer, defaults: Int? = null) {
        val tail = if (defaults != null) listOf(composer, 0, defaults) else listOf(composer, 0)
        try {
            method.invoke(null, *(args + tail).toTypedArray())
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }
    }

    private fun Method.composeParameters(): List<String> =
        parameterTypes.takeWhile { it != Composer::class.java }.map { it.name }

    companion object {
        // The Alpha album header now omits the loader. The Workshop callback exposes
        // the null argument, but not Compose's default mask. Keep explicit loaders intact.
        fun coverDefaults(loader: Any?, scale: Any?): Int =
            (if (loader == null) 1 shl 2 else 0) or (if (scale == null) 1 shl 4 else 0)

        fun catalogEntry(caller: Class<*>, marker: String, extraTypes: List<Class<*>>): Method =
            HostCatalog.tracedMethods(marker).single {
                it.declaringClass == caller && JvmModifier.isPublic(it.modifiers) && JvmModifier.isStatic(it.modifiers) &&
                    it.returnType == Void.TYPE && it.parameterTypes.drop(1) ==
                    listOf(Modifier::class.java) + extraTypes + listOf(
                        Composer::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            }

        // The host supplies text, aligned modifier and font size (bits 0, 1, 3).
        private const val INITIAL_DEFAULTS = 131060
        private val gridReads = Dispatchers.IO.limitedParallelism(2)
        private val placeholderInvoke = Function3::class.java.getMethod(
            "invoke", Any::class.java, Any::class.java, Any::class.java
        )

        fun resolve(
            decorator: Class<*>, groupType: ParameterizedType,
            gridCovers: List<String>, songCovers: List<String>, artistCovers: List<String>
        ): NativeCoverFallback? = try {
            val model = HostCatalog.type("com.xuncorp.voxzen.image.AudioCover")
            val owner = HostCatalog.type("com.xuncorp.voxzen.image.AudioCoverImageKt")
            val render = owner.declaredMethods.single {
                val types = it.parameterTypes
                it.name == "AudioCoverImage" && it.returnType == Void.TYPE && JvmModifier.isStatic(it.modifiers) &&
                    types.size == 9 && types[0] == model && types[5] == Function3::class.java &&
                    types[6] == Composer::class.java && types[7] == Int::class.javaPrimitiveType &&
                    types[8] == Int::class.javaPrimitiveType
            }
            val path = resolvePlatformPath(model.getMethod("getVri").returnType)
            val header = runCatching { resolveHeader(decorator, render, groupType) }.getOrNull()
            NativeCoverFallback(render, header, gridCovers.singleOrNull(), artistCovers.singleOrNull(), songCovers.singleOrNull(), path)
        } catch (_: Exception) {
            null
        } catch (_: LinkageError) {
            null
        }

        private fun resolvePlatformPath(vri: Class<*>): Method? = runCatching {
            val signature = MethodType.methodType(String::class.java, vri).descriptorString()
            HostCatalog.calls(HostCatalog.mediaConverter).filter {
                it.type().stringValue() == signature
            }.map(HostCatalog::resolve).distinct().single {
                JvmModifier.isStatic(it.modifiers) && it.returnType == String::class.java
            }
        }.getOrNull()

        private fun resolveHeader(decorator: Class<*>, render: Method, groupType: ParameterizedType): Header? {
            val owner = decorator.enclosingClass ?: return null
            val resource = "/${owner.name.replace('.', '/')}.class"
            val bytes = owner.getResourceAsStream(resource)?.use { it.readNBytes(262_145) } ?: return null
            check(bytes.size <= 262_144)
            val renderOwner = render.declaringClass.name.replace('.', '/')
            val renderType = render.hostDescriptor()
            val caller = ClassFile.of().parse(bytes).methods().singleOrNull { method ->
                method.code().orElse(null)?.elementList()?.filterIsInstance<InvokeInstruction>()?.any {
                    it.owner().asInternalName() == renderOwner &&
                        it.name().stringValue() == render.name && it.type().stringValue() == renderType
                } == true
            } ?: return null
            val header = owner.declaredMethods.single {
                JvmModifier.isStatic(it.modifiers) && it.returnType == Void.TYPE &&
                    it.name == caller.methodName().stringValue() && it.hostDescriptor() == caller.methodType().stringValue()
            }
            val state = header.parameterTypes.first()
            val groups = state.declaredFields.singleOrNull { field ->
                val type = field.genericType as? ParameterizedType
                type?.rawType == List::class.java && type.actualTypeArguments.singleOrNull() == groupType
            } ?: return null
            if (header.parameterTypes.drop(1) != listOf(Function2::class.java, Composer::class.java, Int::class.javaPrimitiveType)) return null
            val entry = owner.declaredMethods.singleOrNull {
                JvmModifier.isPublic(it.modifiers) && JvmModifier.isStatic(it.modifiers) &&
                    it.returnType == Void.TYPE && it.parameterTypes.contentEquals(header.parameterTypes)
            } ?: return null
            return Header(entry, header, decorator, groups).takeIf { groups.trySetAccessible() }
        }

    }
}
