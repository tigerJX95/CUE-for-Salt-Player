package spw.cue

import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.awt.image.BufferedImage
import java.nio.file.Path
import java.lang.reflect.Modifier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal fun readPlaybackCover(
    audio: Path, cache: FolderCover.DecodedCache? = null,
    cue: LocatedCue? = CueDiscovery.find(audio), libraryArtwork: () -> ByteArray? = { null }
): BufferedImage? {
    if (cue == null) return null
    return FolderCover.loadSong(audio, cache = cache, cueFile = cue.path)
        ?: libraryArtwork()?.let { FolderCover.decodeEmbedded(it, 512) }
}

@OptIn(UnstableSpwWorkshopApi::class)
internal class PlaybackCoverFallback(
    private val lookup: PlaybackCueLookup,
    private val windowsCoverSync: WindowsCoverSync,
    private val active: () -> Boolean,
    private val report: (String) -> Unit
) : AutoCloseable {
    private val playback = HostCurrentPlayback()
    private val host = HostArtwork()
    private val stopped = AtomicBoolean()
    private val transition = PlaybackCoverTransition<PlaybackArtwork>()
    private val folderCovers = FolderCover.shared
    private val refresh = MutableStateFlow<Refresh?>(null)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    @Volatile private var published: Published? = null
    private val blankEvents = AtomicInteger()
    private val fills = AtomicInteger()
    private val continued = AtomicInteger()
    private val pinned = AtomicInteger()
    private val handoffs = AtomicInteger()
    private val expired = AtomicInteger()
    private val keyChanges = AtomicInteger()
    @Volatile private var held: Any? = null
    private val coverLayer = PlaybackCoverLayer(currentFallback = {
        val current = published
        current != null && running() && playback.current.value === current.item &&
            host.owner.get(current.service) === current.image
    })

    // Only the diagnostics window samples these existing references. Never acquire
    // a bitmap or hold the service lock on the UI thread.
    fun diagnostics(): String {
        if (!running()) return "未启用"
        val state = try {
            val item = playback.current.value
            val service = host.service()
            val cover = host.events.replayCache.lastOrNull()
            val owner = host.owner.get(service)
            val publication = published
            val summary = playbackCoverSummary(
                item?.let { playback.id.invoke(it) as? String },
                cover != null, cover?.let(host::sourceId), cover?.let(host::bitmap),
                owner, publication?.takeIf { it.service === service }?.image, owner?.let(host::closed),
                owner?.let(host::closeRequested)
            )
            if (item !== playback.current.value || service !== host.service() ||
                owner !== host.owner.get(service) || publication !== published ||
                cover !== host.events.replayCache.lastOrNull()) "切换中，请刷新" else summary
        } catch (_: Exception) {
            "状态不可读"
        } catch (_: LinkageError) {
            "状态接口不可用"
        }
        return "$state · 本次会话空图通知=${blankEvents.get()} · CUE 补图=${fills.get()} · 同图延续=${continued.get()} · 专辑沿用=${pinned.get()} · 延续时标识变更=${keyChanges.get()} · 跨碟保留=${host.linked.get()} · 跨碟回退=${host.declined.get()} · 同步交接=${handoffs.get()} · 交接超时=${expired.get()}\n封面绘制  ${coverLayer.diagnostics()} · ${when {
            !host.usesDecoderMutex -> "原生通知核对"
            monitorHook == null -> "解码后核对"
            host.relay == null -> "跨碟接口不匹配，沿用原生通知"
            else -> "同图延续已启用"
        }}"
    }

    private fun interceptNativeCover(nativeCover: Any?, sourceId: String?): Boolean {
        if (!running()) return false
        var skip = false
        guarded {
            val service = host.service()
            synchronized(host.lock.get(service)) {
                if (!running()) return@synchronized
                val item = playback.current.value
                if (sourceId != item?.let { playback.id.invoke(it) as? String }) return@synchronized
                if (nativeCover != null) {
                    transition.nativePublished()
                } else {
                    val audio = audioOf(item)
                    val canRead = item != null && audio != null && !lookup.ordinary(item, audio)
                    if (canRead && transition.needsLookup(item)) {
                        refresh.value = Refresh(item, force = false)
                    }
                    skip = transition.interceptMissing(item, canRead) { image ->
                        publish(service, checkNotNull(item), image)
                    }
                }
            }
        }
        return skip
    }

    // Called by the 1.21 decoder while its mutex is held. Never wait for it
    // here, never read files here, and never reuse a close-requested bitmap.
    private fun handoffAlphaClear(call: MethodHookParam): Boolean {
        if (!running() || call.args[1] != null) return false
        val prior = published ?: return false
        val item = playback.current.value
        val sourceId = call.args[2] as? String
        if (item != null) {
            val path = audioOf(item) ?: return false
            if (lookup.ordinary(item, path)) return false
            if (!prior.artwork.album.mayContinue(albumOf(item, path, null))) return false
            if (sourceId != null && sourceId != playback.id.invoke(item) &&
                sourceId != playback.id.invoke(prior.item)) return false
        } else if (sourceId != null) return false
        val service = host.service()
        if (prior.service !== service || !host.decoderLocked(service)) return false
        val event = host.events.replayCache.lastOrNull() ?: return false
        if (host.bitmap(event) !== prior.image) return false
        val previousId = host.sourceId(event)
        val confirmed = prior.item === item && previousId == playback.id.invoke(prior.item)
        val fresh = PlaybackCoverHandoff.replace(
            call, previousId, { host.createOwner(prior.artwork.pixels) },
            { running() && published === prior && playback.current.value === item &&
                host.owner.get(service) == null && host.events.replayCache.lastOrNull() === event },
            { host.installOwner(service, it) }
        ) ?: return false

        val replacement = Published(service, prior.item, fresh, prior.artwork)
        handoffs.incrementAndGet()
        if (host.retainedKey(event, fresh, previousId)) continued.incrementAndGet() else keyChanges.incrementAndGet()
        if (confirmed) {
            held = null
            recordPublication(replacement)
            return true
        }
        // The next file has not yet been confirmed as CUE. Keep the current
        // pixels available, without attributing them to it or notifying JMTC.
        published = replacement
        val ticket = Any()
        held = ticket
        scope.launch {
            delay(350)
            guarded {
                host.withCoverLock(service) {
                    if (held !== ticket || !running() || published !== replacement) return@withCoverLock
                    held = null
                    if (host.owner.get(service) !== fresh) return@withCoverLock
                    published = null
                    expired.incrementAndGet()
                    try {
                        host.publish(service, null, playback.current.value?.let { playback.id.invoke(it) as? String })
                    } finally { fresh.close() }
                }
            }
        }
        return true
    }

    private val monitorHook = try {
        host.interceptMonitor { call ->
            var skip = false
            guarded {
                skip = if (host.usesDecoderMutex) handoffAlphaClear(call)
                    else interceptNativeCover(call.args[1], call.args[2] as? String)
            }
            skip
        }
    } catch (failure: Exception) {
        report("已订阅封面状态 · 切歌过渡接口不可用（${failure.javaClass.simpleName}）")
        null
    } catch (failure: LinkageError) {
        report("已订阅封面状态 · 切歌过渡接口不兼容（${failure.javaClass.simpleName}）")
        null
    }

    init {
        scope.launch {
            coverLayer.update()
            host.events.collect { cover ->
                if (running()) coverLayer.update()
                if (cover != null && host.bitmap(cover) == null && running()) {
                    blankEvents.incrementAndGet()
                    guarded { restoreAfterNativeClear(host.sourceId(cover)) }
                }
            }
        }
        scope.launch {
            combine(playback.current, refresh) { item, request ->
                item to request?.takeIf { it.item === item }
            }.distinctUntilChanged().collectLatest { (item, request) ->
                guarded {
                    if (!running()) return@guarded
                    if (item == null) {
                        // A queue replacement can pass through a transient null item.
                        // collectLatest cancels this grace period on the next track.
                        if (host.usesDecoderMutex && published != null) delay(150)
                        lookup.invalidate()
                        clearPublished()
                    } else follow(item, refreshCover = request?.force == true)
                }
            }
        }
    }

    fun refreshAlbum(trackIds: List<String>) {
        if (trackIds.isEmpty()) return
        val item = playback.current.value ?: return
        scope.launch {
            guarded {
                if (!running() || playback.current.value !== item) return@guarded
                val audio = audioOf(item) ?: return@guarded
                val id = playback.id.invoke(item) as? String
                val matches = id in trackIds || runInterruptible(Dispatchers.IO) {
                    LibraryProbe.albumContainsAudio(trackIds, audio) { running() && playback.current.value === item }
                }
                if (matches && running() && playback.current.value === item) refresh.value = Refresh(item)
            }
        }
    }

    private fun running() = !stopped.get() && active()

    private fun audioOf(item: Any?): Path? =
        item?.let { playback.audioPath(it) }

    private fun albumOf(item: Any, audio: Path, cue: LocatedCue?) = PlaybackAlbum(
        audio, cue?.path, playback.albumTitle(item) ?: cue?.sheet?.title,
        playback.albumArtist(item) ?: cue?.sheet?.albumPerformer
    )

    private suspend fun restoreAfterNativeClear(sourceId: String?) {
        val service = host.service()
        host.withCoverLock(service) {
            if (!running() || host.owner.get(service) != null) return
            if (host.events.replayCache.lastOrNull()?.let(host::bitmap) != null) return
            val item = playback.current.value ?: return
            if (playback.id.invoke(item) != sourceId) return
            transition.restoreAfterNativeClear(item) { publish(service, item, it) }
        }
    }

    private suspend fun useCurrentNativeCover(item: Any): Boolean {
        // Without the monitor hook a later clear cannot restart a skipped lookup.
        if (monitorHook == null || host.usesDecoderMutex) return false
        val service = host.service()
        host.withCoverLock(service) {
            if (playback.current.value !== item || !running()) return false
            val owner = host.owner.get(service) ?: return false
            if (ownedFallback(service, owner) != null) return false
            val cover = host.events.replayCache.lastOrNull() ?: return false
            val id = playback.id.invoke(item) as? String ?: return false
            if (id.isBlank() || host.sourceId(cover) != id || host.bitmap(cover) !== owner) return false
            transition.useNative(item)
            return true
        }
    }

    private suspend fun follow(item: Any, refreshCover: Boolean) {
        val audio = audioOf(item)
        report("正在查找当前音频的同目录封面")
        val image = try {
            audio?.let read@{ path ->
                val cue = lookup.find(item, path) ?: return@read null
                if (!refreshCover && useCurrentNativeCover(item)) {
                    report("已保留播放器原生封面")
                    return
                }
                val album = albumOf(item, path, cue)
                // Retain only the decoded pixels. The host can close its old owner
                // immediately after a clear, even when the source ID stays the same.
                if (host.usesDecoderMutex && !refreshCover) {
                    val prior = published
                    if (prior != null && prior.service === host.service() &&
                        host.events.replayCache.lastOrNull()?.let(host::bitmap) === prior.image) {
                        prior.artwork.continueOn(album, refreshCover)?.let { return@read it }
                    }
                }
                runInterruptible(Dispatchers.IO) {
                    readPlaybackCover(path, folderCovers, cue) {
                        val id = playback.id.invoke(item) as? String
                        id?.takeIf(String::isNotBlank)?.let { trackId ->
                            WorkshopApi.library.getCoverById(trackId).toCompletableFuture().get(5, TimeUnit.SECONDS)
                        }
                    }?.let { PlaybackArtwork(album, folderCovers.pixels(it)) }
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (refreshCover) {
                if (playback.current.value === item) report("刷新播放封面失败：${error.javaClass.simpleName}")
                return
            }
            null
        } catch (error: LinkageError) {
            if (refreshCover) {
                if (playback.current.value === item) report("刷新播放封面接口不兼容：${error.javaClass.simpleName}")
                return
            }
            null
        }
        val service = host.service()
        host.withCoverLock(service) {
            if (!running()) return
            val owner = host.owner.get(service)
            val fallback = ownedFallback(service, owner)
            // Commit a verified disc switch without discarding the live handoff
            // image. Only the source ID changes, not the scaled cache or painter.
            if (host.usesDecoderMutex && fallback != null && !refreshCover && image != null &&
                playback.current.value === item && fallback.artwork.linksTo(image) &&
                fallback.artwork.pixels.sameArtwork(image.pixels)) {
                val event = host.events.replayCache.lastOrNull()
                val source = playback.id.invoke(item) as? String
                if (!source.isNullOrBlank() && event != null &&
                    host.bitmap(event) === owner && host.closeRequested(fallback.image) != true &&
                    host.closed(fallback.image) != true) {
                    val relabel = host.sourceId(event) != source
                    if (relabel) host.notifyCover(fallback.image, source, event)
                    if (transition.complete(item, playback.current.value, image, true) {}) {
                        recordPublication(Published(service, item, fallback.image, image))
                        held = null
                        if (!relabel || host.retainedKey(event, fallback.image, source)) continued.incrementAndGet()
                        else keyChanges.incrementAndGet()
                        if (relabel) pinned.incrementAndGet()
                        report("已沿用当前分轨封面")
                    }
                    return
                }
            }
            val replacingFallback = fallback != null && (refreshCover || host.usesDecoderMutex)
            val keepOwner = owner != null && !replacingFallback
            if (!transition.complete(item, playback.current.value, image, keepOwner, replacingFallback) {
                    publish(service, item, it)
                }) return
            if (keepOwner) {
                report(if (fallback != null) "已补齐播放封面" else "已保留播放器原生封面")
            } else if (image == null) {
                report(if (audio == null) "当前播放路径不可用" else "当前音频没有匹配的 CUE 或目录封面")
            }
        }
    }

    // Called under the cover lock. The native loader closes the old owner after its callback.
    // A refresh that replaces a fallback still installed in the owner slot releases it here.
    private fun publish(service: Any, item: Any, image: PlaybackArtwork?) {
        val fallback = image?.pixels?.let(host::createOwner)
        if (!running() || playback.current.value !== item) {
            fallback?.close()
            return
        }
        val previous = ownedFallback(service, host.owner.get(service))
        val sourceId = playback.id.invoke(item) as? String
        try {
            val prior = published
            val replay = if (host.usesDecoderMutex) host.events.replayCache.lastOrNull() else null
            val reuse = prior != null && prior.service === service && image != null &&
                replay != null && host.bitmap(replay) === prior.image && !sourceId.isNullOrBlank() &&
                prior.artwork.linksTo(image) && prior.artwork.pixels.sameArtwork(image.pixels)
            if (fallback == null) published = null
            host.publish(service, fallback, sourceId, if (reuse) replay else null)
            held = null
            if (fallback != null) recordPublication(Published(service, item, fallback, checkNotNull(image)))
            if (reuse) {
                if (host.retainedKey(checkNotNull(replay), fallback, sourceId)) continued.incrementAndGet()
                else keyChanges.incrementAndGet()
                if (prior.artwork.pixels === image.pixels) pinned.incrementAndGet()
            }
            if (fallback != null) fills.incrementAndGet()
        } catch (error: Throwable) {
            if (fallback != null) {
                published = null
                held = null
                try {
                    host.publish(service, null, sourceId)
                } finally {
                    fallback.close()
                }
            }
            throw error
        } finally {
            if (previous != null && host.owner.get(service) !== previous.image) {
                if (published === previous) published = null
                previous.image.close()
            }
        }
        if (fallback != null) report("已补齐播放封面")
    }

    private fun recordPublication(cover: Published) {
        published = cover
        windowsCoverSync.published(cover.item) {
            running() && published === cover && playback.current.value === cover.item &&
                host.owner.get(cover.service) === cover.image && host.closeRequested(cover.image) != true &&
                host.closed(cover.image) != true
        }
    }

    private fun ownedFallback(service: Any, owner: Any?): Published? =
        published?.takeIf { it.service === service && it.image === owner }

    private suspend fun clearPublished() {
        val service = host.service()
        host.withCoverLock(service) {
            if (!stopped.get() && playback.current.value != null) return
            val sourceId = playback.current.value?.let { playback.id.invoke(it) as? String }
            val deferred = transition.reset() || held != null
            held = null
            val previous = published
            published = null
            val owner = host.owner.get(service)
            if (previous != null && previous.service === service && owner === previous.image) {
                try {
                    host.publish(service, null, sourceId)
                } finally {
                    previous.image.close()
                }
            } else if (deferred && owner == null) {
                host.publish(service, null, sourceId)
            }
        }
    }

    private inline fun guarded(action: () -> Unit) {
        try {
            action()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            report("播放封面处理失败：${error.cause?.javaClass?.simpleName ?: error.javaClass.simpleName}")
        } catch (error: LinkageError) {
            report("播放封面接口不兼容：${error.javaClass.simpleName}")
        }
    }

    override fun close() {
        if (!stopped.compareAndSet(false, true)) return
        scope.cancel()
        // Serialize release with the host's playback-state changes.
        try {
            try { coverLayer.close() } finally { monitorHook?.close() }
        } finally {
            CoroutineScope(Dispatchers.Main).launch { guarded { clearPublished() } }
        }
    }

    private class Published(
        val service: Any, val item: Any, val image: AutoCloseable, val artwork: PlaybackArtwork
    )

    companion object {
        fun sameAlbumFolder(a: Path?, b: Path?): Boolean {
            val first = a?.parent ?: return false
            val second = b?.parent ?: return false
            return first == second || (discAlbumDirectory(first) ?: first) == (discAlbumDirectory(second) ?: second)
        }
    }
    private class Refresh(val item: Any, val force: Boolean = true)

    private class HostArtwork {
        private val playbackService = HostCatalog.type("com.xuncorp.voxzen.service.PlaybackService")
        val owner = playbackService.getDeclaredField("imageBitmapOwner").also { check(it.trySetAccessible()) }
        // 1.20 also has a decoder mutex, but protects publication with the owner lock.
        val lock = (playbackService.declaredFields.firstOrNull { it.name == "imageBitmapOwnerLock" }
            ?: playbackService.getDeclaredField("imageDecodeMutex")).also {
            val expected = if (it.name == "imageDecodeMutex") Mutex::class.java else Any::class.java
            check(it.type == expected && !Modifier.isStatic(it.modifiers) && it.trySetAccessible())
        }
        val usesDecoderMutex = lock.type == Mutex::class.java

        suspend inline fun <R> withCoverLock(service: Any, action: () -> R): R {
            val token = lock.get(service)
            return if (usesDecoderMutex) (token as Mutex).withLock { action() }
                else synchronized(token) { action() }
        }
        private val controller = HostCatalog.type("com.xuncorp.voxzen.service.PlaybackController")
        private val serviceField = controller.declaredFields.single {
            Modifier.isStatic(it.modifiers) && it.type == playbackService
        }.also { check(it.trySetAccessible()) }
        private val monitor = HostCatalog.type("com.xuncorp.voxzen.service.PlaybackMonitor")
        private val monitorInstance = monitor.getField("INSTANCE").get(null)
        private val monitorMethods = HostCatalog.type(monitor.name + "Kt")
        private val content = HostCatalog.type("com.xuncorp.voxzen.service.PlaybackCoverContent")
        private val readBitmap = content.getMethod("getBitmap")
        private val readSourceId = content.getMethod("getSourceId")
        val events = monitorMethods.getMethod("getCoverContent", monitor).invoke(null, monitorInstance) as SharedFlow<*>
        private val update = if (usesDecoderMutex) monitorMethods.getMethod(
            "updateImageBitmap", monitor, owner.type, String::class.java, Boolean::class.javaPrimitiveType
        ) else monitorMethods.getMethod("updateImageBitmap", monitor, owner.type, String::class.java)
        private val cache = HostCatalog.type("com.xuncorp.voxzen.image.ScaledImageBitmapCacheKt")
            .getMethod("getSharedScaledImageBitmapCache")
        private val onSourceChanged = cache.returnType.getMethod("onSourceChanged", owner.type)
        private val ownerConstructor = owner.type.getConstructor(org.jetbrains.skia.Bitmap::class.java)

        init {
            check(AutoCloseable::class.java.isAssignableFrom(owner.type))
            check(Modifier.isStatic(update.modifiers) && update.returnType == Void.TYPE)
        }

        // This name may have a Kotlin module suffix. Missing optional diagnostics
        // must never prevent the fallback from registering on a different host.
        private val closedGetter by lazy {
            owner.type.methods.singleOrNull {
                it.name.substringBefore('$') == "isClosed" && it.parameterCount == 0 &&
                    !Modifier.isStatic(it.modifiers) && it.returnType == Boolean::class.javaPrimitiveType
            }
        }

        // An existing reference can still display its image after close was requested,
        // while a newly composed player can no longer acquire a reference.
        private val closeRequestField by lazy {
            try {
                owner.type.getDeclaredField("closeRequested").takeIf {
                    it.type == Boolean::class.javaPrimitiveType && !Modifier.isStatic(it.modifiers) && it.trySetAccessible()
                }
            } catch (_: ReflectiveOperationException) {
                null
            }
        }

        fun closeRequested(image: Any): Boolean? = try {
            val field = closeRequestField
            if (field == null) null else synchronized(image) { field.getBoolean(image) }
        } catch (_: Exception) {
            null
        } catch (_: LinkageError) {
            null
        }

        fun closed(image: Any): Boolean? = try {
            closedGetter?.invoke(image) as? Boolean
        } catch (_: Exception) {
            null
        } catch (_: LinkageError) {
            null
        }

        fun bitmap(cover: Any): Any? = readBitmap.invoke(cover)

        fun sourceId(cover: Any): String? = readSourceId.invoke(cover) as? String

        fun interceptMonitor(intercept: (MethodHookParam) -> Boolean): AutoCloseable =
            WorkshopApi.hookRegistrar.hookMethod(
                update.declaringClass.name, update.name, update.parameterTypes.map { it.name }, 50
            ) {
                before { call ->
                    if (!call.isOriginalSkipped && intercept(call)) call.setResult(null)
                }
            }

        fun service(): Any = checkNotNull(serviceField.get(null))

        fun createOwner(image: PlaybackCoverPixels): AutoCloseable {
            val bitmap = image.newBitmap()
            try {
                return ownerConstructor.newInstance(bitmap) as AutoCloseable
            } catch (failure: Throwable) {
                bitmap.close()
                throw failure
            }
        }

        val linked = AtomicInteger()
        val declined = AtomicInteger()
        val relay = if (usesDecoderMutex) runCatching {
            PlaybackArtworkRelay(update, content, owner.type, events)
        }.getOrNull() else null

        private val readKey by lazy { content.getMethod("getArtworkKey") }
        fun retainedKey(previous: Any, image: AutoCloseable?, id: String?): Boolean = runCatching {
            val latest = events.replayCache.lastOrNull() ?: return false
            latest !== previous && image != null && bitmap(latest) === image && sourceId(latest) == id &&
                readKey.invoke(latest) === readKey.invoke(previous)
        }.getOrDefault(false)

        fun decoderLocked(service: Any): Boolean = (lock.get(service) as? Mutex)?.isLocked == true

        fun installOwner(service: Any, image: AutoCloseable?) {
            owner.set(service, image)
            onSourceChanged.invoke(cache.invoke(null), image)
        }

        fun publish(service: Any, image: AutoCloseable?, sourceId: String?, reuse: Any? = null) {
            installOwner(service, image)
            notifyCover(image, sourceId, reuse)
        }

        fun notifyCover(image: AutoCloseable?, sourceId: String?, reuse: Any?) {
            if (!usesDecoderMutex) {
                update.invoke(null, monitorInstance, image, sourceId)
            } else {
                val valid = reuse != null && image != null && !sourceId.isNullOrBlank() &&
                    events.replayCache.lastOrNull() === reuse
                if (reuse != null && image != null && sourceId != null && sourceId(reuse) != sourceId) {
                    if (valid && runCatching { relay?.send(reuse, image, sourceId) == true }.getOrDefault(false)) {
                        linked.incrementAndGet()
                        return // No second notification with a fresh artwork key.
                    }
                    declined.incrementAndGet()
                }
                update.invoke(null, monitorInstance, image, sourceId, valid)
            }
        }
    }
}

// Compare identities without logging identifiers or retaining artwork between samples.
internal fun playbackCoverSummary(
    itemId: String?, hasEvent: Boolean, sourceId: String?, eventImage: Any?,
    owner: Any?, fallback: Any?, closed: Boolean?, closeRequested: Boolean? = null
): String {
    val source = when {
        !hasEvent || itemId.isNullOrBlank() || sourceId.isNullOrBlank() -> "未知"
        itemId == sourceId -> "匹配"
        else -> "不匹配"
    }
    val monitor = when {
        !hasEvent -> "无记录"
        eventImage == null -> "空图"
        eventImage === owner -> "与持有图一致"
        owner == null -> "有图"
        else -> "与持有图不同"
    }
    val held = when {
        owner == null -> "空"
        owner === fallback -> "CUE 补图"
        else -> "其他来源"
    }
    val lifetime = when {
        owner == null -> ""
        closed == true -> "（已关闭）"
        closeRequested == true -> "（已请求关闭）"
        closed == false && closeRequested == false -> "（未请求关闭）"
        closed == false -> "（未关闭，关闭请求未知）"
        else -> "（关闭状态未知）"
    }
    return "音源=$source · 宿主持有=$held$lifetime · 封面通知=$monitor"
}
