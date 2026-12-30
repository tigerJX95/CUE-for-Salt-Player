package spw.cue

import java.nio.file.Path

// A media ID describes a physical file, not an album. A title alone is also
// ambiguous, especially in a library with several "Greatest Hits" releases.
internal class PlaybackAlbum(
    val audio: Path, private val cue: Path?, title: String?, artist: String?
) {
    private val name = title?.trim()?.replace(discSuffix, "")?.trim()?.lowercase()
        ?.takeUnless { it.isBlank() || it in unknown }
    private val credit = artist?.artistName()?.lowercase()

    fun matches(next: PlaybackAlbum): Boolean {
        if (audio == next.audio || (cue != null && cue == next.cue)) return true
        if (name == null || name != next.name || conflictingCredit(next)) return false
        return PlaybackCoverFallback.sameAlbumFolder(audio, next.audio) ||
            (credit != null && credit == next.credit)
    }

    // During the decoder callback no file reads are permitted. Until the CUE
    // is known a neighbouring disc is only a candidate, never proof of a match.
    fun mayContinue(next: PlaybackAlbum): Boolean = matches(next) ||
        PlaybackCoverFallback.sameAlbumFolder(audio, next.audio)

    fun canLink(next: PlaybackAlbum, identical: Boolean): Boolean =
        matches(next) || (identical && (name == null || next.name == null) &&
            !conflictingCredit(next) && PlaybackCoverFallback.sameAlbumFolder(audio, next.audio))

    private fun conflictingCredit(other: PlaybackAlbum) =
        credit != null && other.credit != null && credit != other.credit

    companion object {
        private val unknown = setOf("unknown", "unknown album", "未知专辑", "未知專輯", "未知")
        private val discSuffix = Regex(
            """(?i)(?:\s+[-–—]?\s*|\s*[(\[（【])(?:cd|disc|disk|光盘|碟片)[ ._-]*\d{1,3}[)\]）】]?$"""
        )
    }
}

internal class PlaybackArtwork(val album: PlaybackAlbum, val pixels: PlaybackCoverPixels) {
    fun continueOn(next: PlaybackAlbum, refresh: Boolean): PlaybackArtwork? =
        if (!refresh && album.matches(next)) PlaybackArtwork(next, pixels) else null

    fun linksTo(next: PlaybackArtwork): Boolean =
        album.canLink(next.album, pixels.sameArtwork(next.pixels))
}
