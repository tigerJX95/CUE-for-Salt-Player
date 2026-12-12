# CUE for Salt Player

[中文](README.md) | [English](README_EN.md)

A desktop Salt Player plugin for external CUE sheets and CUE data embedded in FLAC files. Browse, search, and play individual tracks in Album Details and Songs.

**Current version v1.2.0 · 2026-12-12**

- **External lyrics for CUE tracks.** Supports WAV, FLAC, and APE with external CUE sheets, plus text and binary CUE data embedded in FLAC. Matches per-track `.lrc` files by audio filename and track number or by track number and title, then synchronizes them in the native lyrics view.
- **Digital Disc booklet integration.** Browse and play CUE tracks in the booklet, following album order across discs. Leaving the booklet restores the Songs playback scope and preserves the current track and position.
- **Native context menus and multiple selection.** Shift-click selects a range of songs and CUE tracks across groups without starting playback. Fixed Ctrl+A occasionally missing CUE tracks or failing to respond when full-length tracks were hidden. Mixed selections retain native song actions and add commands to hide or remove CUE tracks.
- **Removal and reimport.** Removed tracks leave the library views and track manager. Reimporting the original audio brings the tracks back unchecked. Separately hidden tracks remain manageable under Hidden.
- **Windows lock screen.** Fixed unresponsive track controls and stale titles and artists. Media information updates when switching between tracks in the same audio file.
- **Songs refresh.** Fixed a brief flash of previously removed CUE tracks when importing a different batch of audio files.
- **Shuffle and appearance.** Fixed shuffle skipping CUE tracks when starting from a regular song. Album track labels use the host’s SaltUI styling.

[Version history](CHANGELOG_EN.md)

> [!IMPORTANT]
> **A full-length WAV file requires an external CUE sheet.** Put the matching `.cue` next to the WAV file, or share a CUE sheet from the parent album folder for a multi-disc album. The plugin does not interpret WAV cue markers as tracks.
>
> FLAC embedded CUE support covers `CUESHEET` text tags and binary CUESHEET metadata blocks.

## Background

A CD rip can be stored as one audio file, with its track titles and start positions in a separate CUE sheet. The plugin brings those tracks into Salt Player's native interface. Selecting a track seeks to the corresponding position in the original audio file.

## Features

- **Album Details.** Shows the number, title, and duration of each CUE track under its disc. Multi-disc albums group CUE tracks by disc. The album’s Songs count includes visible CUE tracks and regular songs.
- **Songs.** Browse, search, play, and select individual CUE tracks. Entries include artwork, artist, an audio quality badge, and duration.
- **Playback controls.** The playback bar and Now Playing show the current track's title, artist, and track-relative progress. The Windows taskbar progress bar also follows the current CUE track. Sequential mode moves between adjacent CUE tracks and continues through the current queue after the source ends. Random mode selects individual CUE tracks and regular songs from that queue. Multi-disc albums can continue across disc boundaries.
- **Artist credits and desktop titles.** Credits come from the track-level or album-level CUE `PERFORMER`, then the audio file or the library's album artist. Windows taskbar and Ubuntu Dock window titles follow the current track.
- **Folder artwork.** When Salt Player has no artwork for the album, the plugin can use a cover image next to the audio file. For a multi-disc album, the header can also use artwork from the common parent folder of the disc folders.
- **Digital Disc integration.** SPW Digital Disc v1.11.0 and later can play the eject animation when switching CUE tracks. Versions with artist signatures can also match signature images using the current CUE track’s performer and album credit.

## Installation and use

1. Download the `.spmod` file from the [releases page](https://github.com/tigerJX95/CUE-for-Salt-Player/releases), import it in Salt Player's mod manager, and enable the plugin.
2. Grant the requested shortcut, library read, and method and UI hook permissions.
3. Add the album audio to the library. Place the external `.cue` next to the audio or in the parent album folder using the layout below. For embedded CUE data, add the FLAC file containing it.
4. Open the album and select a CUE track in Album Details. You can also search by track title and play it from Songs.

### Playback highlighting and refreshing

The accent color follows CUE track changes and disc transitions in Album Details and Songs. Pausing keeps the current track highlighted. When the current CUE track is visible, its full-length audio entry uses the normal text color.

After editing a title, artist, track count, timestamp, or album cover, choose **Refresh CUE** beside the first disc heading in Album Details or in the Manage tracks window. This forces a re-read even when an editor preserves the CUE file’s size and modification time. Existing entries from other albums are reused. An audio file’s original entry is restored if its CUE match is lost. If that album is playing, its title, artist, track time range, and folder cover are reloaded.

### Shuffle and playback scope

Select Random using Salt Player’s playback-mode control. Each playable CUE track and each regular song in the current native queue becomes one candidate; the current track is excluded from the immediate next choice. Reaching a CUE boundary and pressing Next both choose a candidate. Previous can return to a previously played track when history is available. Tracks only hidden from Songs remain playable from albums; tracks removed through the plugin are excluded from its shuffle candidates.

The candidate list is prepared in the background and reported under playback/queue diagnostics. Salt Player handles skipping while candidates are unavailable or the host integration is incompatible. The native queue still displays audio files.

Starting from the main Songs page uses the Songs library queue. Sequential playback and list loop follow the current sort and search results. Shuffle draws from that queue. Regular songs, full-length entries, and CUE tracks each retain their position in the list. A full-length entry plays the entire file.

Starting from Album Details builds a queue for that album. Sequential playback follows disc and track order and stops at the last track. List loop returns to the album’s first track, and shuffle draws only from the album.

### Filter and restore tracks in the CUE window

Press **Ctrl+Alt+U**. When a disc image from a multi-disc album is playing, the window looks up the other discs from the same album in the library and combines their CUE tracks and recovery records. Opening a CUE manually shows the tracks referenced by that file. Search title or artist with case-insensitive, space-separated keywords and combine the search with All or Hidden. Reimport the corresponding audio file to bring removed tracks back to the list.

Check individual boxes or choose Select results, then Restore checked tracks (N). Only checked, displayed entries with a hidden record count toward N. With no boxes checked, N is zero and the action is disabled; highlighting a row is only for playback navigation. Changing the search or status filter clears checked entries.

Restore current results (N) restores hidden tracks in this window’s current filtered results, leaving other CUE sources and filtered-out tracks unchanged. Restore album unhides available tracks in the current album. Restore all applies to available tracks across all albums. Reimport the corresponding audio to display removed tracks again.

Playback accent and checkboxes are independent. Locate playback clears filters and scrolls to the playing segment. Multi-audio results are grouped in source order, which may differ from disc-number tags. Double-click a library-matched track to play it. The button shows Jump to track start for a track in the current file and Play track for another matched file. Playback is disabled when the selected row is filtered out.

### Remove, hide, and restore CUE tracks

Select one or more CUE tracks in Songs and right-click one of them to access CUE track actions. The number in parentheses is the number of CUE tracks the action will affect. If no CUE tracks are selected, the action applies to the track you right-clicked and the menu shows “（1）”.

- **Remove selected CUE tracks from the library (N)** (“从曲库移除所选分轨（N）”). Removes the tracks from Songs, Songs search results, and Album Details.
- **Hide selected CUE tracks from Songs (N)** (“从歌曲页隐藏所选分轨（N）”). Hides the tracks from Songs and its search results. They remain visible and playable in Album Details.

**Range selection.** Click a song, then hold Shift and click another. The selection includes both endpoints and all songs between them in the displayed order, including CUE tracks across groups. Shift-clicking a CUE track does not start playback.

**Select all and mixed selection.** Ctrl+A selects all visible songs and CUE tracks, including when the full-length rows are hidden. Right-click any selected row in a mixed selection to open the native menu. After confirmation, **Remove from music library** also removes the selected CUE tracks. The two CUE menu actions apply only to CUE tracks. Selections containing only CUE tracks use the same SaltUI popup component with the applicable CUE actions.

If the host menu hook is unavailable, use the two menus separately. Right-click a CUE track to open its menu. To remove regular songs, select only those songs and use Salt Player's **Remove from music library** (“从音乐库中移除”). Library items include standalone tracks and full-length audio entries.

The plugin remembers hidden and removed CUE tracks across restarts. Both actions leave the original audio and CUE files on disk. After a successful reimport, affected CUE tracks reappear unless they also have a hidden record. Open **Manage tracks** (“管理分轨”) in Album Details or press **Ctrl+Alt+U** to open the CUE window.

Consecutive hide/remove operations accumulate their records. The recovery window shows tracks that can be unhidden. Batch actions use the checked CUE tracks in the current list, including Artist Details, without depending on the main Songs page.

- **Restore checked tracks (N)** (“恢复勾选分轨”). Check one or more hidden tracks, then restore them.
- **Restore current results (N)** (“恢复当前结果”). Restore all hidden tracks in the window’s current filtered results.
- **Restore this album** (“恢复本专辑”). Open **Manage tracks** from Album Details to restore hidden tracks in that album.
- **Restore all** (“全部恢复”). Unhide available tracks across all albums.

Choose **Refresh CUE** (“重新识别 CUE”) in Album Details or **Manage tracks** to read that album’s CUE sheets again.

## Where to put CUE sheets and artwork

Put `Album.flac`, `Album.cue`, and an optional `cover.png` in the same folder. The CUE `FILE` line should point to the audio file, for example `FILE "Album.flac" WAVE`. The plugin checks for a matching sheet with the same base name first, then for a unique matching sheet in the folder. It reads UTF-8, GBK, and UTF-16 with a byte order mark.

If no external sheet matches, the plugin reads the CUE embedded in the FLAC file. Text tags take priority and can supply track titles and artists. Binary CUESHEET blocks supply track numbers and positions. Those tracks are displayed as `TRACK 01`, `TRACK 02`, and so on.

If Salt Player has no native cover, the plugin checks these filenames in order and skips images it cannot decode.

| Priority | Filename |
| --- | --- |
| 1 | `cover.png` |
| 2 | `cover.jpg` |
| 3 | `cover.jpeg` |
| 4 | `folder.png` |
| 5 | `folder.jpg` |
| 6 | `folder.jpeg` |

For recognized WAV+CUE files in Songs, whole-file and split entries check the audio folder first, followed by the matched CUE's album folder or the parent of a disc folder such as `CD1` or `CD2`. Case variants are supported, with a 32 MiB file limit.

Album Details and the playback views can also use the shared cover in the album folder. Salt Player’s own artwork takes precedence in these views, with folder artwork filling in when it is unavailable.

You can put separate CUE sheets in `Album/CD1/` and `Album/CD2/`, or put one shared sheet in `Album/` with entries such as `FILE "CD1/Disc1.wav" WAVE` and `FILE "CD2/Disc2.wav" WAVE`. A matching CUE sheet beside the audio has priority. Album Details groups discs according to the Salt Player library.

## External lyrics for CUE tracks

Place timestamped `.lrc` files next to the corresponding full-length audio. Start each file's timeline at that track's own `00:00`. The plugin matches `Artist - 02. Title.lrc` and `02. Title.lrc` against the CUE track number and title. If tracks share a number and title, use the audio filename to identify the correct disc. The plugin gives `Live.02.lrc` priority for the second track of `Live.wav` or `Live.flac`. It assembles the available lyrics on the audio timeline and passes them to Salt Player through the Workshop lyrics loader.

By default, CUE lyrics are supplied when Salt Player finds no lyrics for the audio file. To give the track files priority, turn on **Prefer CUE track lyrics** and reload the audio. In priority mode, tracks without an external lyric file have no lyrics.

## Settings

| Setting | Default | Behavior |
| --- | --- | --- |
| 在歌曲页显示 CUE 分轨 (Show CUE tracks on Songs) | On | Lists CUE tracks in Songs and Artist Details; includes them in Songs search |
| 识别 CUE 后隐藏整轨 (Hide the original track when a CUE sheet is found) | Off | In Album Details, hides original rows with visible CUE tracks. On discs with a single full-length entry, the CUE list then follows the disc heading directly. In Songs, hides the original entries that match a CUE sheet |
| 优先使用 CUE 分轨歌词 (Prefer CUE track lyrics) | Off | Uses matching track `.lrc` files first the next time the audio's lyrics are loaded |

## Compatibility

CUE v1.2.0 requires Salt Player 1.20.0.

Windows Microsoft Store and Linux Steam installations also require Salt Player 1.20.0 from their respective channels.

| Platform | Distribution channel | Salt Player version | v1.2.0 verification |
| --- | --- | --- | --- |
| Windows | Steam | 1.20.0 | Host archive checks passed |

## Diagnostics and limitations

- Album Details follows the album grouping in Salt Player. Discs assigned to the same album can be stored in separate folders.
- Press **Ctrl+Alt+U** to find the current CUE sheet or select an external sheet with **Open CUE file…** (“打开 CUE 文件…”). The CUE window can display sheets that reference several files. Double-click a library-matched track to play it from the start.
- If tracks are missing in Album Details, open Manage Tracks → Recognition Diagnostics (“管理分轨 → 识别诊断”) to see which files matched and which tracks can be displayed. The `FILE` line in an external CUE sheet should point to the full-length audio file in the library. The CUE window also offers a native interface report.
- The native UI integrates through Workshop. Some integration points may need to be updated after a Salt Player upgrade.

## Build from source

Use **JDK 25**. The Gradle Wrapper uses **Gradle 9.8.0**. Run the appropriate command from the project root.

| Platform | Command |
| --- | --- |
| Windows | `build.cmd` |
| Linux | `bash gradlew clean test plugin` |

The build writes `build/libs/CUE_for_Salt_Player_v1.2.0.spmod`.

Licensed under the [MIT License](../LICENSE).

Development and release checks: [开发与发布检查](DEVELOPMENT.md).
