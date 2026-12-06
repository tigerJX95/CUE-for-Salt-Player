package spw.cue

import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat
import java.util.UUID

/** Process-local contract shared by the two isolated Workshop plugin loaders. */
internal class CueDiscLink : AutoCloseable {
    private val owner = UUID.randomUUID()
    private var published: String? = null
    private var publishedArtists: String? = null
    private var closed = false

    @Synchronized
    fun publish(path: String?, startFrame: Long?, trackArtist: String? = null, albumArtist: String? = null) {
        if (closed) return
        if (path.isNullOrBlank() || startFrame == null || startFrame < 0) {
            clear()
            return
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(path.toByteArray(Charsets.UTF_8))
        val value = "${HexFormat.of().formatHex(digest)}:$startFrame:$owner"
        val artists = "$value:${encode(trackArtist)}:${encode(albumArtist)}"
        if (value == published && artists == publishedArtists) return
        try {
            System.setProperty(KEY, value)
            published = value
        } catch (_: SecurityException) {
            // Playback and labels remain usable if this optional link is unavailable.
        }
        try {
            System.setProperty(ARTISTS, artists)
            publishedArtists = artists
        } catch (_: SecurityException) {
            // Older receivers still use the segment marker.
        }
    }

    private fun clear() {
        for ((key, value) in listOf(KEY to published, ARTISTS to publishedArtists)) {
            if (value == null) continue
            try {
                System.getProperties().remove(key, value)
            } catch (_: SecurityException) {
                // The runtime does not allow the optional link.
            }
        }
        published = null
        publishedArtists = null
    }

    @Synchronized
    override fun close() {
        closed = true
        clear()
    }

    companion object {
        internal const val KEY = "spw.cue.support.playback.segment.v1"
        internal const val ARTISTS = "spw.cue.support.playback.artists.v1"
        private fun encode(value: String?): String {
            val name = value?.trim()?.takeIf { it.length in 1..256 } ?: return ""
            return Base64.getUrlEncoder().withoutPadding().encodeToString(name.toByteArray(Charsets.UTF_8))
        }
    }
}
