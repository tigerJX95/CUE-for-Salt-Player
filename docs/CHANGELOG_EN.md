# Changelog

[中文](CHANGELOG.md) | [English](CHANGELOG_EN.md)

[v1.6.0 · 2026-12-31 · release notes](README_EN.md)

## v1.5.0 — 2026-12-30

- **Salt Player compatibility.** Removes the Microsoft Store 1.21.0 startup restriction. The same package targets Windows Microsoft Store, Windows Steam and Linux Steam. Updates lists, selection, context menus, playback, queue insertion and automatic transitions between discs. Retains 1.20.0 support.
- **Album and artist views.** Restores album counts, grid artwork, detail covers and missing artist portraits. On Salt Player 1.21.0, enable CUE tracks in Songs to show performers from CUE sheets when both artist tags are empty on a library file and the tracks share a performer. This leaves files and library tags unchanged.
- **Playback and lock screen.** When skipping between discs of the same album on Salt Player 1.21.0, CUE keeps matching fallback artwork visible while updating the source. On Windows, it requests a lock screen refresh after supplying missing artwork.
- **Local files.** Limits parsing of external CUE files and embedded FLAC metadata. Protects damaged or oversized hide and removal records from being overwritten.
- **Lyrics.** Each CUE track uses its own lyrics. Switching tracks reloads the matching LRC file. When the folder supports change notifications, adding, editing or deleting that file also refreshes the current track.
- **Albums.** Ordinary albums hide both CUE actions. Albums with tracks to show or recover retain the controls.
- **Queues.** Playback reuses unchanged queue entries and limits duration lookups to CUE sources. The diagnostics report queue preparation times.
- **Artwork.** Under OpenGL, playback draws current CUE fallback artwork in an isolated layer. Direct3D 12 retains native drawing. Fixes intermittent artwork loss when opening and closing the player.
- **Diagnostics.** Press **Ctrl+Alt+U**. See [How to view, copy and submit diagnostic reports](README_EN.md#how-to-view-copy-and-submit-diagnostic-reports).

## v1.4.0 — 2026-12-20

- **Empty albums.** Opening Album Details automatically checks and recovers playable tracks when older removal records have left the whole album empty.
- **Removal and recovery.** Removing the last CUE track from an audio file includes the full-length entry in the confirmation. Songs, Album Details and playback queues skip removed content. Use “检查残留整轨” to review leftover entries before removing them from the library. [#41](https://github.com/tigerJX95/CUE-for-Salt-Player/issues/41)
- **Shuffle.** Reimport an audio file to bring its tracks back into the current shuffle session. Previous retraces songs played since the reimport, then draws from the current list.
- **Selection and context menus.** Valid selections survive list refreshes. Select regular songs and CUE tracks together and confirm removal once through Salt Player’s **Remove from music library** command.
- **Large libraries.** Repeated clicks in the same list can reuse the prepared queue. Songs and shuffle allocate index space according to the mix of regular songs and CUE tracks.
- **Diagnostics.** Press **Ctrl+Alt+U** and open Diagnostics to copy selection and shuffle events, a recognition summary or the native interface report. See [How to view, copy and submit diagnostic reports](README_EN.md#how-to-view-copy-and-submit-diagnostic-reports).

## v1.3.0 — 2026-12-19

- **Browsing and skipping in large libraries.** Fixed an issue that could limit shuffle or list loop to one album when Songs mixed standalone FLAC files and CUE tracks. Switching modes keeps the current position in the song list. Skipping reuses resolved paths when the queue items and their order are unchanged.
- **Playing and selecting CUE tracks.** Clicking or Shift-clicking a track uses its position in the current list to reduce lookups. When you scroll after selecting all songs, rows share a single check for context menu availability. Right-clicking checks the current selection again before opening the menu.
- **Playback bar artwork.** Salt Player’s own artwork takes priority when switching between regular songs and CUE tracks. The plugin can scale large external and embedded JPEGs during decoding. When you skip tracks, it stops reading the previous cover. Songs, Album Details and the playback bar share decoded folder artwork and combine simultaneous requests for the same file.
- **Track manager.** Long lists preload nearby rows as you scroll. Click the circles to select tracks, use × to clear a search, or choose Locate playback to reset filters and jump to the current track.
- **Controls and colors.** Album actions, the Songs locator and the playback time preview use Salt Player’s SaltUI components. Text contrast adapts to row backgrounds in light and dark themes.
- **Embedded FLAC tracks.** Songs and the shuffle queue can reuse track lists from unchanged FLAC files when rebuilding the library or queue. This works for both text and binary CUESHEET data. Scans skip large lyrics and image payloads unrelated to track discovery.
- **Shared CUE sheets.** When the album folder contains bonus audio as well as disc folders, a single scan can reuse the same CUE sheet for both. A matching sheet next to the audio still takes priority.
- **External lyrics.** The plugin now looks for local CUE sheets and per-track lyrics in one pass. Lines with only a line timestamp skip word-level processing. See [Where to put CUE and LRC files](README_EN.md#where-to-put-cue-and-lrc-files) for single-disc and two-disc examples.

## v1.2.0 — 2026-12-12

- **External lyrics for CUE tracks.** Supports WAV, FLAC, and APE with external CUE sheets, plus text and binary CUE data embedded in FLAC. Matches per-track `.lrc` files by audio filename and track number or by track number and title, then synchronizes them in the native lyrics view.
- **Digital Disc booklet integration.** Browse and play CUE tracks in the booklet, following album order across discs. Leaving the booklet restores the Songs playback scope and preserves the current track and position.
- **Native context menus and multiple selection.** Shift-click selects a range of songs and CUE tracks across groups without starting playback. Fixed Ctrl+A occasionally missing CUE tracks or failing to respond when full-length tracks were hidden. Mixed selections retain native song actions and add commands to hide or remove CUE tracks.
- **Removal and reimport.** Removed tracks leave the library views and track manager. Reimporting the original audio brings the tracks back unchecked. Separately hidden tracks remain manageable under Hidden.
- **Windows lock screen.** Fixed unresponsive track controls and stale titles and artists. Media information updates when switching between tracks in the same audio file.
- **Songs refresh.** Fixed a brief flash of previously removed CUE tracks when importing a different batch of audio files.
- **Shuffle and appearance.** Fixed shuffle skipping CUE tracks when starting from a regular song. Album track labels use the host’s SaltUI styling.

## v1.1.0 — 2026-12-06

- **Rapid cross-disc selection.** Playback continues from the last selected disc and retains the album’s track order. List loop can return to the first track after the last track.
- **CUE folder artwork.** Songs looks for local artwork first for whole-file WAV entries with a matching CUE sheet and for their CUE tracks. Album Details can use a shared cover one level above the disc folder even when only one disc matches a CUE sheet. Supports `cover.jpg`, `cover.jpeg`, and capitalization variants up to 32 MiB.
- **Digital Disc signatures.** Provides the current CUE track’s explicitly credited performer and the CUE album’s artist as separate fields so SPW Digital Disc can match signature images.
- **Regression checks.** Cover rapid cross-disc selections, folder JPEGs for CUE sources, and the signature metadata used by Digital Disc.

## v1.0.0 — 2026-12-05

- **Salt Player 1.20.0.** Updated to Workshop API dev25 and Compose Multiplatform 1.13.0 and adopted the host’s SaltUI 3.1.0. Updated the Songs, Artist Songs, Album Details, playback queue, and cover notification bindings.
- **Track management and CUE diagnostics.** Manage Tracks follows the player’s accent color. View each audio file’s matching CUE sheet and parsed and visible track counts, restore this album’s tracks, or copy the diagnostic summary.
- **Context menus and playback state.** Hide and remove CUE tracks through a keyboard-accessible SaltUI menu. The plugin reads the host theme and initializes playback state through the public Workshop API.
- **Full-length track artist credits.** Fixed a playback bar regression that showed “Unknown Artist” even when an artist credit was available.
- **Playback scope.** Starting in Album Details uses the album queue for sequential and shuffle playback, and list loop returns to the first track. Starting in Songs uses the current Songs list.
- **Regression checks.** Cover full-length track artist credits, album loop from the last track to the first, and queue changes between Album Details and Songs.

## v0.9.0 — 2026-11-28

- **One CUE sheet across disc folders.** Place a CUE sheet in the album folder and reference audio in CD1, CD2, or other disc folders. Refresh CUE updates the tracks for discs that share the sheet.
- **Track management.** Manage tracks updates when the album’s CUE sheets are refreshed and retains search, filters, and selections that still exist. Each disc uses its matching sheet when audio tags lack an album or artist.
- **Playback bar refresh.** Refreshing CUE during playback updates track details without briefly showing the full-length file title.
- **Full-length artist credits.** When the track artist is missing, the plugin checks the album artist, the CUE album credit, and the library entry for the same audio file. It can also read a credit from names in the form `Artist.-.[Album]` when tags are unavailable. Playing a full-length entry from Songs gives the playback bar the credit already available in the list, avoiding a brief “Unknown Artist” label.
- **Previous and Next.** Skip tracks removed from the library and continue to playable tracks on adjacent discs.
- **Source link.** The mod manager can open the plugin’s GitHub repository.

## v0.8.0 — 2026-11-25

- **Play or select a CUE track.** After adding CUE audio to a library that already has regular songs, click or double-click the body of a CUE row to play it. Use the checkbox or Ctrl+A for multiple selection.
- **Playback artwork transitions.** The playback controls and now-playing view transition directly to the folder cover. During rapid track changes, only the current track’s artwork is applied. The default music note appears when no artwork is available.
- **Shared artwork for multi-disc albums.** Disc folders such as CD1 and CD2 can share a cover in the album folder. The playback controls, lyrics view, and Digital Disc view can use this cover.
- **Reuse and refresh playback artwork.** Track changes reuse unchanged folder covers. Choose **Refresh CUE** while playing an album to reload its playback cover immediately.
- **Songs page at startup.** When Salt Player already has a song list, the plugin uses it to identify and display CUE tracks.
- **Track visibility diagnostics.** The Songs diagnostics report separate counts for hidden and removed tracks. If all recognized playable tracks are excluded, the report points to **Manage tracks** to restore them.

## v0.7.0 — 2026-11-20

- **Follow the Songs list order.** Sequential playback and list loop follow the sort order and search results in use when playback starts. Automatic transitions and Previous/Next follow that order across regular songs, full-length audio, and individual CUE tracks.
- **Continue across discs in Album Details.** Sequential playback and list loop follow the album’s disc and track order. The last CUE track on CD1 can continue into the first playable CUE track on CD2.
- **Album-wide CUE actions.** Refresh CUE and Manage tracks appear to the right of the first visible disc heading and apply to the entire album.
- **Play full-length audio from Songs.** Selecting the original row plays the entire audio file. Its title remains visible, and the accent color follows the actual CUE track during CUE playback.
- **Artwork for full-length WAV files in Songs.** Fixes the default placeholder on full-length WAV rows with a matching external CUE sheet. Visible full-length rows can display folder artwork with or without individual CUE tracks shown.
- **Locate playback and keep Songs steady.** Locate Current Song finds the playing CUE track or its full-length audio by row key and keeps the scroll position when the row is already fully visible. Songs retains the current results and loaded artwork during equivalent host refreshes to prevent flicker or jumping to the end of the list.
- **Search Artist Details.** The Songs tab finds CUE tracks alongside regular songs and applies existing hidden and removed records.
- **Play across files in the CUE window.** Select a track in another library-matched audio file from the same CUE sheet or multi-disc album.
- **Hover stability.** The Songs locate hint and seek preview are rendered within the page to avoid pointer events going to a separate hover layer during navigation.

## v0.6.0 — 2026-11-19

- **Shuffle individual CUE tracks.** In the host’s Random mode, CUE sheets in the current queue are expanded into individual candidates alongside regular songs. Finishing a CUE track or pressing Next no longer forces playback into the next segment of the same audio file.
- **Preserve the playback scope.** When switching to an audio file already in the current queue, keep the complete queue rather than replacing it with one full-length file. Shuffle does not add songs from outside that queue.
- **Continue after the full-length file.** Sequential playback continues to the song after the current CUE source. Preserve complete queues and repair a former one-file queue from the current page; match by audio path when a dragged item has a different library ID.
- **Consecutive skip state.** Sequential and random transitions release their waiting state when the target is reached, so completed switches do not keep blocking skips until timeout. Disabling clears pending transition state.
- **Batch restoration and status filters.** Check multiple tracks or all displayed results and restore them together. Combine title and artist search with Hidden or Removed filters.
- **Multi-disc management and playback location.** Group entries by source audio without renumbering groups after filtering. The playing track is marked; Locate playback clears the filters and scrolls to it.
- **Artwork on artist pages.** Fill in missing album covers for single- and multi-disc albums that use external CUE sheets.
- **Songs in Artist Details.** Open an artist from their avatar and select Songs to see CUE tracks from single- and multi-disc albums. The song count follows the list, and CUE tracks can be played, selected, hidden, or removed.
- **Restoration across discs.** While a multi-disc album is playing, the CUE window combines hidden and removed records for its discs. Tracks across discs can be selected and restored together.
- **Windows taskbar progress.** The progress bar uses the start and duration of the current CUE track and resets at the start of the next track.
- **Digital Disc integration.** With SPW Digital Disc v1.11.0 enabled, switching CUE tracks triggers the disc eject animation.

## v0.5.0 — 2026-11-18

- **Playback highlighting.** Album Details and Songs use the accent color for the playing CUE track, following track and disc changes. Its original audio row uses the normal color while the CUE track is visible.
- **Search in the CUE window.** Filter by title or artist using multiple keywords and see the matching count. Playback and restoration still target the original track. Clear the search to restore the full list.
- **External CUE cache.** Library snapshots reuse parsing results for unchanged files. The cache limits file and track counts and removes files no longer encountered during scanning.
- **Scoped refresh and original-entry restoration.** Refreshing an album rebuilds CUE entries only for affected audio files, including multiple library records pointing to the same file. The original audio entry returns if its CUE match is lost.
- **Refresh playback metadata.** Refresh CUE forces the affected files to be read again and re-reads the current playback file’s CUE data, updating the title, artist, and track time range without switching audio files first.

## v0.4.0

- **Playback across discs.** After starting a CUE track in Album Details, Next at the end of a disc goes to the first track on the next disc, and Previous at the start goes to the last track on the previous disc. Playback can continue automatically to the next adjacent disc with CUE tracks.
- **Refresh CUE.** Re-read an album’s CUE sheets from Album Details or Manage tracks. The track lists, Songs, and album count are recalculated. Songs shows the original audio entry again if its CUE match is lost.
- **Scoped track restoration.** Restore the selected track, the current album’s affected tracks, or all tracks. The CUE window distinguishes tracks hidden from Songs from tracks removed from the library.
- **CUE window.** Updated buttons, list styling, and selection colors, clarified the **Open CUE file…** button, and replaced the start and end columns with one centered duration column.

## v0.3.0 — 2026-11-15

- **Multi-disc albums.** Supports a separate external CUE sheet for each disc or a single sheet with multiple `FILE` entries for audio files in the same folder. Album Details follows Salt Player’s disc order and shows CUE tracks directly after the corresponding full-length entry. Selecting a track loads the correct audio file and seeks to its start.
- **Album count and artwork.** The Songs count in the album header includes visible CUE tracks and regular songs. If native artwork is missing, the plugin checks the album’s common parent folder first and then each disc folder in disc order.
- **Permissions and lifecycle.** Shortcut registration and native UI integration check their own permissions. With only shortcut permission, the CUE window can still open external sheets for preview. Settings load in the background. Disabling the plugin cancels its tasks and cleans up its windows and listeners.
- **Fixed hiding original tracks in multi-disc albums.** With the hide option enabled, Album Details hides an original row when it has visible CUE tracks. On discs with a single full-length entry, the CUE count and track list then appear directly below the disc heading. Discs without visible CUE tracks keep their original rows.

## v0.2.0 — 2026-11-13

- **Embedded FLAC CUE.** Supports `CUESHEET` text tags and binary CUESHEET metadata blocks. A matching external sheet takes priority. Full-length WAV files use an external sheet in the same folder.
- **Batch hide and remove.** The Songs context menu can hide or remove one or more CUE tracks and shows the number affected. Hiding affects Songs and its search results. Removing also takes tracks out of Album Details. Press **Ctrl+Alt+U** to restore tracks hidden or removed through the plugin.
- **List display.** Aligns full-length and CUE track durations in Album Details, uses tabular numerals for CUE track durations, and supplies folder artwork for full-length WAV entries in Songs.

## v0.1.0 — 2026-11-12

- **External CUE sheets.** Finds a matching sheet next to an album audio file. Album Details shows the track number, title, and duration. Selecting a track plays it from its `INDEX 01` position. The original audio entry can be hidden in settings.
- **CUE tracks on Songs.** Individual entries can be searched, played, and selected. Hide a track from its context menu and restore hidden entries from the CUE window. Album Details continues to show all tracks.
- **Track playback controls.** The playback bar and Now Playing show the current CUE track and its progress. Previous and Next can move between adjacent tracks.
- **Artist credits and desktop titles.** Uses valid CUE performer credits with audio and album artist fallbacks. Windows taskbar and Ubuntu Dock window titles update as tracks change.
- **Folder artwork.** Supplies artwork to album cards, Album Details, the Songs list, and playback views when Salt Player has no native cover.
- **Separate CUE window.** Press **Ctrl+Alt+U** to find the current sheet, open one manually, restore hidden Songs entries, or view the native interface report.

This version supports playback from external CUE sheets. Embedded sheets are planned for a later version.
