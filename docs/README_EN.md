# CUE for Salt Player

[中文](README.md) | [English](README_EN.md)

A desktop Salt Player plugin for external CUE sheets and CUE data embedded in FLAC files. Browse, search, and play individual tracks in Album Details and Songs.

**Current version v1.3.0 · 2026-12-19**

- **Browsing and skipping in large libraries.** Fixed an issue that could limit shuffle or list loop to one album when Songs mixed standalone FLAC files and CUE tracks. Switching modes keeps the current position in the song list. Skipping reuses resolved paths when the queue items and their order are unchanged.
- **Playing and selecting CUE tracks.** Clicking or Shift-clicking a track uses its position in the current list to reduce lookups. When you scroll after selecting all songs, rows share a single check for context menu availability. Right-clicking checks the current selection again before opening the menu.
- **Playback bar artwork.** Salt Player’s own artwork takes priority when switching between regular songs and CUE tracks. The plugin can scale large external and embedded JPEGs during decoding. When you skip tracks, it stops reading the previous cover. Songs, Album Details and the playback bar share decoded folder artwork and combine simultaneous requests for the same file.
- **Track manager.** Long lists preload nearby rows as you scroll. Click the circles to select tracks, use × to clear a search, or choose Locate playback to reset filters and jump to the current track.
- **Controls and colors.** Album actions, the Songs locator and the playback time preview use Salt Player’s SaltUI components. Text contrast adapts to row backgrounds in light and dark themes.
- **Embedded FLAC tracks.** Songs and the shuffle queue can reuse track lists from unchanged FLAC files when rebuilding the library or queue. This works for both text and binary CUESHEET data. Scans skip large lyrics and image payloads unrelated to track discovery.
- **Shared CUE sheets.** When the album folder contains bonus audio as well as disc folders, a single scan can reuse the same CUE sheet for both. A matching sheet next to the audio still takes priority.
- **External lyrics.** The plugin now looks for local CUE sheets and per-track lyrics in one pass. Lines with only a line timestamp skip word-level processing. See [Where to put CUE and LRC files](#where-to-put-cue-and-lrc-files) for single-disc and two-disc examples.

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
- **Digital Disc integration.** SPW Digital Disc v1.11.0 and later can play the eject animation when switching CUE tracks. Compatible booklet versions can list and play CUE tracks across discs. Returning to the primary view keeps your position and restores the Songs playback scope. Versions with artist signatures can also match signature images using the current CUE track’s performer and album credit.

## Installation and use

1. Download the `.spmod` file from the [releases page](https://github.com/tigerJX95/CUE-for-Salt-Player/releases), import it in Salt Player's mod manager, and enable the plugin.
2. Grant the requested shortcut, library read, and method and UI hook permissions.
3. Follow the examples in [Where to put CUE and LRC files](#where-to-put-cue-and-lrc-files) and add the full audio files to the library.
4. Open the album and select a CUE track in Album Details. You can also search by track title and play it from Songs.

### Playback highlighting and refreshing

The accent color follows CUE track changes and disc transitions in Album Details and Songs. Pausing keeps the current track highlighted. When the current CUE track is visible, its full-length audio entry uses the normal text color.

After editing a title, artist, track count, timestamp, or album cover, choose **Refresh CUE** beside the first disc heading in Album Details or in the Manage tracks window. This forces a re-read even when an editor preserves the CUE file’s size and modification time. Existing entries from other albums are reused. An audio file’s original entry is restored if its CUE match is lost. If that album is playing, its title, artist, track time range, and folder cover are reloaded.

### Shuffle and playback scope

In Songs, shuffle gives each regular song and each visible CUE track one slot. A full-length file with visible tracks gets no extra slot. Next skips the current song when another candidate is available. Previous can return to a song in the shuffle history. Removed CUE tracks are excluded.

For example, an album with 20 standalone FLAC files and another with 10 visible CUE tracks give shuffle 30 candidates. Playback can move between the albums in either direction. Salt Player’s native queue still shows audio files.

Starting playback from Songs uses the sort order and search results at that point for list loop, sequential playback and shuffle. To play across the whole library, clear the search before starting playback. Selecting a full-length entry plays the entire file.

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

<a id="where-to-put-cue-sheets-and-artwork"></a>
<a id="external-lyrics-for-cue-tracks"></a>

## Where to put CUE and LRC files

Add the **full audio files** to the Salt Player library. Track lyrics work with external CUE sheets for WAV, FLAC and APE, and with embedded text or binary CUE data in FLAC. An external `.cue` lists the start of each track. Keep each timestamped `.lrc` **next to its audio file**, even when two discs share a CUE sheet in the parent folder. Lyrics are optional.

### Example 1 · One WAV file with a local CUE sheet

Put these four files in the Sample Album folder. Each track in this example lasts eight seconds.

| File | Purpose |
| --- | --- |
| `Sample Album.wav` | One recording containing both tracks |
| `Sample Album.cue` | Audio filename, track titles and start times |
| `Sample Album.01.lrc` | Lyrics for track 01, Sample Song One |
| `Sample Album.02.lrc` | Lyrics for track 02, Sample Song Two |

**Sample Album.cue**

```cue
PERFORMER "Sample Artist"
TITLE "Sample Album"
FILE "Sample Album.wav" WAVE
  TRACK 01 AUDIO
    TITLE "Sample Song One"
    INDEX 01 00:00:00
  TRACK 02 AUDIO
    TITLE "Sample Song Two"
    INDEX 01 00:08:00
```

Choose one of these names for the lyrics of track 02. You only need one file per track.

| Naming rule | Filename |
| --- | --- |
| Audio filename without its extension, plus track number (first choice) | `Sample Album.02.lrc` |
| Track number and CUE title | `02. Sample Song Two.lrc` |
| Artist, track number and CUE title | `Sample Artist - 02. Sample Song Two.lrc` |

**Sample Album.02.lrc**

```lrc
[00:01.00]Sample Song Two, first line
[00:05.00]Sample Song Two, second line
```

Start timestamps at each track's own `00:00`. Track 02 starts eight seconds into the WAV, so the first line appears at one second in the track and nine seconds in the WAV. The plugin converts the times and sends the lyrics to the native lyrics view through Workshop.

### Example 2 · Two discs sharing one CUE sheet

Create folders named `CD1` and `CD2` inside Sample Double Album. Add both audio files to the library. All paths below are relative to Sample Double Album.

| Location | Files |
| --- | --- |
| Album folder | `Sample Double Album.cue` |
| CD1 | `CD1/Disc1.wav`, `CD1/Disc1.01.lrc`, `CD1/Disc1.02.lrc` |
| CD2 | `CD2/Disc2.wav`, `CD2/Disc2.03.lrc`, `CD2/Disc2.04.lrc` |

**Sample Double Album.cue**

```cue
PERFORMER "Sample Artist"
TITLE "Sample Double Album"
FILE "CD1/Disc1.wav" WAVE
  TRACK 01 AUDIO
    TITLE "Sample Song One"
    INDEX 01 00:00:00
  TRACK 02 AUDIO
    TITLE "Sample Song Two"
    INDEX 01 00:08:00
FILE "CD2/Disc2.wav" WAVE
  TRACK 03 AUDIO
    TITLE "Sample Song Three"
    INDEX 01 00:00:00
  TRACK 04 AUDIO
    TITLE "Sample Song Four"
    INDEX 01 00:08:00
```

Track numbers must increase throughout a single CUE sheet. Each audio file has its own timeline. The first song on CD2 is `TRACK 03` here, so its lyrics go in `CD2/Disc2.03.lrc`. To start numbering at `01` on each disc, put a separate CUE sheet in each disc folder. Salt Player groups discs using the album information in the library.

### If tracks or lyrics are missing

- **No tracks.** Check the relative path, filename and extension in each `FILE` line. The plugin tries a matching sheet with the same base name first, then a unique matching sheet beside the audio, then a shared sheet above a disc folder. CUE sheets support UTF-8, GBK and UTF-16 with a byte order mark. After editing, choose **Refresh CUE** in Album Details.
- **FLAC with embedded CUE data.** If an editor preserves both file size and modification time, use **Refresh CUE** in Album Details after editing tags. Add the FLAC file and keep the lyrics next to it. When no external sheet matches, the plugin reads embedded text first, then a binary CUESHEET block. If only track numbers and times are available, titles look like `TRACK 01`. Use the audio filename and track number for lyrics.
- **Tracks appear without lyrics.** Check the timestamps, the audio folder and the `TRACK` number. Use the audio filename and track number to distinguish songs with the same title.
- **Full-length lyrics still appear.** By default, the plugin supplies lyrics only when Salt Player finds none. Turn on **Prefer CUE track lyrics** and reload the audio. When matching track lyrics are available in this mode, tracks without their own lyrics stay blank.

## Where to put artwork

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

## Settings

| Setting | Default | Behavior |
| --- | --- | --- |
| 在歌曲页显示 CUE 分轨 (Show CUE tracks on Songs) | On | Lists CUE tracks in Songs and Artist Details; includes them in Songs search |
| 识别 CUE 后隐藏整轨 (Hide the original track when a CUE sheet is found) | Off | In Album Details, hides original rows with visible CUE tracks. On discs with a single full-length entry, the CUE list then follows the disc heading directly. In Songs, hides the original entries that match a CUE sheet |
| 优先使用 CUE 分轨歌词 (Prefer CUE track lyrics) | Off | Uses matching track `.lrc` files first the next time the audio's lyrics are loaded |

## Compatibility

CUE v1.3.0 requires Salt Player 1.20.0.

Windows Microsoft Store and Linux Steam installations also require Salt Player 1.20.0 from their respective channels.

| Platform | Distribution channel | Salt Player version | v1.3.0 verification |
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

The build writes `build/libs/CUE_for_Salt_Player_v1.3.0.spmod`.

Licensed under the [MIT License](../LICENSE).

Development and release checks: [开发与发布检查](DEVELOPMENT.md).
