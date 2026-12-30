package spw.cue

import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.hook.MethodHookParam

// The Alpha decoder has already cleared its owner slot. It closes the
// outgoing owner as soon as this method frame returns. Publish a *fresh*
// owner before returning so even a new composition can acquire the picture.
@OptIn(UnstableSpwWorkshopApi::class)
internal object PlaybackCoverHandoff {
    fun replace(
        call: MethodHookParam, previousSource: String?, create: () -> AutoCloseable,
        stillCurrent: () -> Boolean, install: (AutoCloseable?) -> Unit
    ): AutoCloseable? {
        if (previousSource.isNullOrBlank() || call.isOriginalSkipped) return null
        val args = call.args
        if (args.size != 4 || args[1] != null || args[3] !is Boolean || !stillCurrent()) return null
        val source = args[2]
        val resize = args[3]
        val fresh = create()
        var installed = false
        var sent = false
        try {
            if (!stillCurrent()) return null
            installed = true
            install(fresh)
            // The temporary image still belongs to the outgoing source. The
            // normal album lookup will commit the incoming ID or replace it.
            args[1] = fresh
            args[2] = previousSource
            args[3] = true
            call.invokeOriginal()
            sent = true
            return fresh
        } finally {
            args[1] = null
            args[2] = source
            args[3] = resize
            if (!sent) {
                try { if (installed) install(null) } finally { fresh.close() }
            }
        }
    }
}
