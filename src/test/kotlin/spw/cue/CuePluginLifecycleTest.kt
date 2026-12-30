package spw.cue

import com.xuncorp.spw.workshop.api.Channel
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem
import com.xuncorp.spw.workshop.api.KeyBindingManager
import com.xuncorp.spw.workshop.api.PluginContext
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.PluginPermissionDeniedException
import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.ActionShortcut
import com.xuncorp.spw.workshop.api.config.ConfigHelper
import com.xuncorp.spw.workshop.api.config.ConfigManager
import com.xuncorp.spw.workshop.api.hook.HookRegistrar
import java.nio.file.Path
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.function.Consumer
import javax.swing.SwingUtilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(UnstableSpwWorkshopApi::class)
class CuePluginLifecycleTest {
    @get:Rule val folder = TemporaryFolder()

    private fun checkStartup(version: String, channel: Channel, os: String) {
        assertTrue(hasDesktopCueUi(os))
        val host = Host(keyGranted = true)
        val plugin = plugin(host, version, channel)
        SwingUtilities.invokeAndWait {
            try {
                plugin.start()
                plugin.start()
                assertEquals(1, host.keys)
                assertEquals(0, host.toasts)
                assertTrue(PluginPermission.LIBRARY_READ in host.checked)
                assertTrue(PluginPermission.CLASS_TRANSFORM !in host.checked)
            } finally {
                plugin.stop()
            }
            assertEquals(1, host.closedKeys)
        }
    }

    @Test fun microsoftStoreStartup() = checkStartup("1.21.0", Channel.MS, "Windows 11")
    @Test fun windowsSteamStartup() = checkStartup("1.21.0", Channel.Steam, "Windows 11")
    @Test fun linuxSteamStartup() = checkStartup("1.21.0", Channel.Steam, "Linux")
    @Test fun hostLabelsDoNotOverrideAvailableInterfaces() {
        for (channel in Channel.values()) {
            for (version in listOf("1.20.0", "1.21.1", "1.21.0-alpha", "future-build")) {
                checkStartup(version, channel, "Windows 10")
            }
        }
        assertTrue(!hasDesktopCueUi("unknown"))
    }

    @Test fun missingHostDrawingClassesLeaveOnlyTheShortcut() {
        // The Workshop test class path intentionally has no player UI implementation.
        val host = Host(keyGranted = true, allowNative = true)
        val plugin = plugin(host, "future-build", Channel.MS)
        SwingUtilities.invokeAndWait {
            try {
                plugin.start()
                assertEquals(1, host.keys)
                assertTrue(PluginPermission.CLASS_TRANSFORM in host.checked)
                assertNull(HostUiCompatibility.verdict.binding)
                assertTrue(HostUiCompatibility.verdict.report.contains("保留原生绘制"))
                assertEquals(0, host.hookRequests)
            } finally {
                plugin.stop()
            }
        }
    }

    @Test fun ambiguousOrMissingUiOwnersAreRejected() {
        for (names in listOf(emptyList(), listOf("first", "second"))) {
            val error = runCatching { HostUiCompatibility.unique("TrackScreen", names) }.exceptionOrNull()
            assertTrue(error is IllegalStateException)
            assertTrue(error?.message.orEmpty().contains("TrackScreen 候选=${names.size}"))
        }
    }

    @Test fun deniedLibraryDoesNotDisableShortcutRegistration() {
        val host = Host(keyGranted = true)
        val plugin = plugin(host)
        SwingUtilities.invokeAndWait {
            plugin.start()
            assertEquals(1, host.keys)
            plugin.stop()
            assertEquals(1, host.closedKeys)
        }
    }

    @Test fun concurrentPermissionDenialDoesNotAbortStartupAndStop() {
        val host = Host(keyGranted = true, denyRegistration = true)
        val plugin = plugin(host)
        SwingUtilities.invokeAndWait {
            plugin.start()
            plugin.stop()
        }
        assertEquals(1, host.keys)
        assertEquals(1, host.toasts)
    }

    @Test fun startingAgainRejectsConfigWorkFromTheStoppedSession() {
        val host = Host(keyGranted = false)
        val plugin = plugin(host)
        SwingUtilities.invokeAndWait(plugin::start)
        assertTrue(host.firstLookup.await(5, TimeUnit.SECONDS))
        try {
            SwingUtilities.invokeAndWait {
                plugin.stop()
                plugin.start()
            }
            assertTrue(host.registered.await(5, TimeUnit.SECONDS))
        } finally {
            host.releaseFirstLookup.countDown()
            assertTrue(host.completedFirstLookup.await(5, TimeUnit.SECONDS))
            SwingUtilities.invokeAndWait(plugin::stop)
        }
        assertEquals(0, host.keys)
        assertEquals(0, host.first.added)
        assertEquals(1, host.second.added)
        assertEquals(1, host.second.removed)
    }

    @Test fun incompatiblePermissionsNeverEnableHooksOrKeys() {
        val host = Host(keyGranted = true, missingPermissionApi = true)
        val plugin = plugin(host, "1.19.3", Channel.MS)
        SwingUtilities.invokeAndWait {
            try { plugin.start() } finally { plugin.stop() }
        }
        assertEquals(0, host.keys)
        assertTrue(PluginPermission.CLASS_TRANSFORM !in host.checked)
    }

    @Test fun suppliesNativeLyricsOnlyInTheSelectedLoadPhaseAndOnlyWhileEnabled() {
        val audio = folder.newFile("Audio.wav").toPath()
        Files.writeString(audio.resolveSibling("Audio.cue"), """
            FILE "Audio.wav" WAVE
            TRACK 01 AUDIO
              TITLE "Song"
              INDEX 01 00:00:00
        """.trimIndent())
        Files.writeString(audio.resolveSibling("Artist - 01. Song.lrc"), "[00:01]Line")
        val media = MediaItem("", "", "", "", audio.toString())
        val callbacks = PlaybackProbe()
        for (prefer in listOf(false, true)) {
            val host = Host(keyGranted = false)
            host.first.preferCueLyrics = prefer
            host.releaseFirstLookup.countDown()
            val plugin = plugin(host)
            SwingUtilities.invokeAndWait(plugin::start)
            try {
                val output = "[00:01.000]Line"
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                if (prefer) {
                    while (callbacks.onBeforeLoadLyrics(media) == null && System.nanoTime() < deadline) {
                        Thread.sleep(10)
                    }
                    assertEquals(output, callbacks.onBeforeLoadLyrics(media))
                    assertNull(callbacks.onAfterLoadLyrics(media))
                } else {
                    assertNull(callbacks.onBeforeLoadLyrics(media))
                    assertEquals(output, callbacks.onAfterLoadLyrics(media))
                }
            } finally {
                SwingUtilities.invokeAndWait(plugin::stop)
            }
            assertNull(callbacks.onBeforeLoadLyrics(media))
            assertNull(callbacks.onAfterLoadLyrics(media))
        }
    }

    @Test fun initialPlaybackQueryDoesNotOverrideANewerCallback() {
        val host = Host(keyGranted = false, playbackQuery = {
            PlaybackProbe().onIsPlayingChanged(false)
            true
        })
        WorkshopApi.instance = host
        PlaybackProbe.clearPlaying()
        try {
            PlaybackProbe.readInitialPlaying()
            assertEquals(false, PlaybackProbe.playing)
        } finally {
            PlaybackProbe.clearPlaying()
        }
    }

    private fun plugin(host: Host, version: String = "1.20.0", channel: Channel = Channel.Steam): CuePlugin {
        WorkshopApi.instance = host
        // The fallback can stay closed in a headless test.
        return CuePlugin(PluginContext("spw.cue.support", "0.3.0-test5", "test.spmod", version, channel))
    }

    private class Host(
        private val keyGranted: Boolean,
        private val denyRegistration: Boolean = false,
        private val allowNative: Boolean = false,
        private val missingPermissionApi: Boolean = false,
        private val playbackQuery: (() -> Boolean)? = null
    ) : WorkshopApi {
        val checked = java.util.concurrent.ConcurrentHashMap.newKeySet<PluginPermission>()
        var keys = 0
        var closedKeys = 0
        var toasts = 0
        val firstLookup = CountDownLatch(1)
        val releaseFirstLookup = CountDownLatch(1)
        val completedFirstLookup = CountDownLatch(1)
        val registered = CountDownLatch(1)
        val first = Config()
        val second = Config(registered)
        private val lookups = java.util.concurrent.atomic.AtomicInteger()
        override val ui = object : WorkshopApi.Ui {
            override fun toast(text: String, type: WorkshopApi.Ui.ToastType) { toasts++ }
        }
        override val playback: WorkshopApi.Playback
            get() {
                val query = checkNotNull(playbackQuery) { "Unexpected playback" }
                return object : WorkshopApi.Playback {
                    override fun isPlaying() = query()
                    override fun getCurrentMediaItem() = error("Unexpected media query")
                    override fun seekTo(position: Long) = error("Unexpected seek")
                    override fun changeExclusive(exclusive: Boolean) = error("Unexpected exclusive change")
                    override fun pause() = error("Unexpected pause")
                    override fun play() = error("Unexpected play")
                    override fun previous() = error("Unexpected previous")
                    override fun next() = error("Unexpected next")
                }
            }
        override val library: WorkshopApi.Library get() = error("Unexpected library")
        var hookRequests = 0
        override val hookRegistrar: HookRegistrar get() {
            hookRequests++
            error("Unexpected Hook")
        }
        override val manager = object : WorkshopApi.Manager {
            override val keyBindingManager = object : KeyBindingManager {
                override fun register(
                    actionId: String, title: String, defaultShortcut: ActionShortcut?, hasGlobal: Boolean, handler: Runnable
                ): AutoCloseable {
                    assertTrue(SwingUtilities.isEventDispatchThread())
                    keys++
                    if (denyRegistration) throw PluginPermissionDeniedException("spw.cue.support", PluginPermission.KEY_BINDINGS)
                    return AutoCloseable { closedKeys++ }
                }

                override fun unregister(actionId: String) = error("Unexpected unregister")
            }

            @Deprecated("Implements the legacy Workshop API overload")
            override fun createConfigManager(pluginId: String): ConfigManager = createConfigManager()
            override fun createConfigManager(): ConfigManager {
                if (lookups.getAndIncrement() != 0) return second
                firstLookup.countDown()
                try {
                    releaseFirstLookup.await(5, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    // Allow an in-flight host call to return after stop.
                } finally {
                    completedFirstLookup.countDown()
                }
                return first
            }

            override fun isPermissionGranted(permission: PluginPermission): Boolean {
                checked.add(permission)
                if (missingPermissionApi) throw NoSuchMethodError("permission lookup unavailable")
                return when (permission) {
                    PluginPermission.KEY_BINDINGS -> keyGranted
                    PluginPermission.LIBRARY_READ, PluginPermission.CLASS_TRANSFORM -> allowNative
                    else -> false
                }
            }
        }
    }

    private class Config(private val registered: CountDownLatch? = null) : ConfigManager, ConfigHelper {
        var added = 0
        var removed = 0
        var preferCueLyrics = false
        override fun getConfig() = this
        override fun getConfig(fileName: String) = this
        override fun addConfigChangeListener(listener: Consumer<ConfigHelper>) =
            addConfigChangeListener("config.json", listener)
        override fun addConfigChangeListener(fileName: String, listener: Consumer<ConfigHelper>) {
            assertTrue(SwingUtilities.isEventDispatchThread())
            added++
            registered?.countDown()
        }
        override fun removeConfigChangeListener(listener: Consumer<ConfigHelper>) { removed++ }
        @Suppress("UNCHECKED_CAST")
        override fun <T> get(key: String, defaultValue: T): T =
            if (key == "preferCueLyrics") preferCueLyrics as T else defaultValue
        override fun set(key: String, value: Any) = error("Unexpected configuration write")
        override fun save() = false
        override fun reload() = true
        override fun getConfigPath(): Path = error("No writable test configuration")
    }
}
