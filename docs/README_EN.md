# CUE for Salt Player

[中文](README.md) | [English](README_EN.md)

A desktop Salt Player plugin for external CUE sheets and CUE data embedded in FLAC files. Browse, search, and play individual tracks in Album Details and Songs.

**Current version v1.5.0 · 2026-12-30**

- **Salt Player compatibility.** Removes the Microsoft Store 1.21.0 startup restriction. The same package targets Windows Microsoft Store, Windows Steam and Linux Steam. Updates lists, selection, context menus, playback, queue insertion and automatic transitions between discs. Retains 1.20.0 support.
- **Album and artist views.** Restores album counts, grid artwork, detail covers and missing artist portraits. On Salt Player 1.21.0, enable CUE tracks in Songs to show performers from CUE sheets when both artist tags are empty on a library file and the tracks share a performer. This leaves files and library tags unchanged.
- **Playback and lock screen.** When skipping between discs of the same album on Salt Player 1.21.0, CUE keeps matching fallback artwork visible while updating the source. On Windows, it requests a lock screen refresh after supplying missing artwork.
- **Local files.** Limits parsing of external CUE files and embedded FLAC metadata. Protects damaged or oversized hide and removal records from being overwritten.
- **Lyrics.** Each CUE track uses its own lyrics. Switching tracks reloads the matching LRC file. When the folder supports change notifications, adding, editing or deleting that file also refreshes the current track. [#45](https://github.com/tigerJX95/CUE-for-Salt-Player/issues/45) [#46](https://github.com/tigerJX95/CUE-for-Salt-Player/issues/46)
- **Albums.** Ordinary albums hide both CUE actions. Albums with tracks to show or recover retain the controls. [#43](https://github.com/tigerJX95/CUE-for-Salt-Player/issues/43)
- **Queues.** Playback reuses unchanged queue entries and limits duration lookups to CUE sources. The diagnostics report queue preparation times. [#48](https://github.com/tigerJX95/CUE-for-Salt-Player/issues/48)
- **Artwork.** Under OpenGL, playback draws current CUE fallback artwork in an isolated layer. Direct3D 12 retains native drawing. Fixes intermittent artwork loss when opening and closing the player. Delay on first expansion remains under observation. [#44](https://github.com/tigerJX95/CUE-for-Salt-Player/issues/44) [#47](https://github.com/tigerJX95/CUE-for-Salt-Player/issues/47)
- **Diagnostics.** Press **Ctrl+Alt+U**. See [How to view, copy and submit diagnostic reports](#how-to-view-copy-and-submit-diagnostic-reports).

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

When upgrading, exit Salt Player completely and move the old package out of the plugin folder. Keep only one CUE package. Restart and check the version with **Ctrl+Alt+U**.

1. Download the `.spmod` file from the [releases page](https://github.com/tigerJX95/CUE-for-Salt-Player/releases), import it in Salt Player's mod manager, and enable the plugin.
2. Grant the requested shortcut, library read, and method and UI hook permissions.
3. Follow the examples in [Where to put CUE and LRC files](#where-to-put-cue-and-lrc-files) and add the full audio files to the library.
4. Open the album and select a CUE track in Album Details. You can also search by track title and play it from Songs.

### Playback highlighting and refreshing

The accent color follows CUE track changes and disc transitions in Album Details and Songs. Pausing keeps the current track highlighted. When the current CUE track is visible, its full-length audio entry uses the normal text color.

Ordinary albums keep the original disc heading. **Refresh CUE** and **Manage tracks** appear together when a CUE matches, including when all its tracks were removed. The controls also appear for unreadable or conflicting sheets and same-name sheets with a mismatched `FILE` reference. If the controls are hidden, press **Ctrl+Alt+U** and choose “打开 CUE 文件…” to inspect an external sheet.

After editing a title, artist, track count, timestamp, or album cover, choose **Refresh CUE** beside the first disc heading in Album Details or in the Manage tracks window. This forces a re-read even when an editor preserves the CUE file’s size and modification time. Existing entries from other albums are reused. An audio file’s original entry is restored if its CUE match is lost. If that album is playing, its title, artist, track time range, and folder cover are reloaded.

### Shuffle and playback scope

In Songs, shuffle gives each regular song and each visible CUE track one slot. A full-length file with visible tracks gets no extra slot. Next skips the current song when another candidate is available. Previous first retraces actual playback history. Reimporting removed CUE tracks starts a new history at the current song without seeking. Once history runs out, Previous draws from the current playable list without pushing the song you just left back into history. Removed CUE tracks are excluded.

For example, an album with 20 standalone FLAC files and another with 10 visible CUE tracks give shuffle 30 candidates. Playback can move between the albums in either direction. Salt Player’s native queue still shows audio files.

Starting playback from Songs uses the sort order and search results at that point for list loop, sequential playback and shuffle. To play across the whole library, clear the search before starting playback. Selecting a full-length entry plays the entire file.

Starting from Album Details builds a queue for that album. Sequential playback follows disc and track order and stops at the last track. List loop returns to the album’s first track, and shuffle draws only from the album.

### Filter and restore tracks in the CUE window

Press **Ctrl+Alt+U**. When a disc image from a multi-disc album is playing, the window looks up the other discs from the same album in the library and combines their CUE tracks and recovery records. Opening a CUE manually shows the tracks referenced by that file. Search title or artist with case-insensitive, space-separated keywords and combine the search with All or Hidden. Reimport the corresponding audio file to bring removed tracks back to the list.

Check individual boxes or choose Select results, then Restore checked tracks (N). Only checked, displayed entries with a hidden record count toward N. With no boxes checked, N is zero and the action is disabled; highlighting a row is only for playback navigation. Changing the search or status filter clears checked entries.

Restore current results (N) restores hidden tracks in this window’s current filtered results, leaving other CUE sources and filtered-out tracks unchanged. Restore album unhides available tracks in the current album. Restore all applies to available tracks across all albums. Reimport the corresponding audio to display removed tracks again.

Playback accent and checkboxes are independent. Locate playback clears filters and scrolls to the playing segment. Multi-audio results are grouped in source order, which may differ from disc-number tags. Double-click a library-matched track to play it. The button shows Jump to track start for a track in the current file and Play track for another matched file. Playback is disabled when the selected row is filtered out.

### How to recover an album with disc headings and zero songs

Open Album Details. If older removal records exclude every CUE track, the plugin checks each disc against the library and re-reads the CUE sheets. When every source is still available and every track has a valid playback range, the plugin restores the tracks and shows the count. Previously restored albums need no further action.

Only opening that album triggers automatic recovery. Partial removals, separate hiding preferences and new removals remain in effect. Steam and Microsoft Store handle recovery independently. Older records do not identify intent. A deliberately removed album whose audio stayed in the library may also reappear once. Remove it again in Songs to retain that choice.

If “管理分轨 · 可恢复” is still visible, open it, check the counts and choose “恢复本专辑分轨”, then “确认恢复”. Manual recovery works per audio file, including when only some discs in the album have lost all their tracks.

“重新识别 CUE” rescans the files. “检查残留整轨” removes leftover entries from the library. If the audio has left the library, import it again. If the audio is present but no recovery prompt appears, check Recognition Diagnostics (“识别诊断”) and copy the summary as described below.

### Remove, hide, and restore CUE tracks

In Songs, right-click an unchecked CUE track to act on that track alone without changing existing checks. Right-click a checked row to act on the selection. A CUE-only selection uses Salt Player’s **Remove from music library** action and the plugin’s **Hide selected CUE tracks from Songs**. Mixed selections retain other native song actions and have one removal command. The confirmation lists separate counts for library entries and CUE tracks. Cancel leaves both unchanged. Explicitly selecting a full-length entry removes it too. The fallback menu handles CUE tracks only.

- **Last track.** Removing some tracks keeps their source in the library. Removing the last one adds the full-length entry to the confirmation. Each file is evaluated separately, even on shared sheets. Hiding and searching do not count as removals. Salt Player’s playlist protection still applies. Audio and CUE files stay on disk.
- **Shuffle.** Starting shuffle again from Songs immediately after confirmation skips removed tracks. A source with no remaining tracks cannot re-enter shuffle as a regular song.
- **Full-length rows.** As long as the sheet still matches, toggling original-track visibility after removing all segments keeps that file out of Songs and Album Details. Starting a CUE track on another disc also excludes the removed file from the album queue. Hiding tracks in Songs alone never removes the source.
- **Older entries.** Open Songs, wait for CUE tracks to appear, press **Ctrl+Alt+U**, then open Diagnostics (诊断 or 识别诊断) and choose 检查残留整轨. Review the library-wide path list before confirming. The plugin reads the relevant sheets again and stops if the selection changed. Cancel leaves the library untouched.
- **Reimport.** Drag the full-length audio back into Salt Player. A successful explicit import restores matching tracks for that file and preserves separate hidden settings. Background scans preserve removals. When moving an album, move the external sheet too and keep its FILE references valid.

**Hide or remove?** Hiding a track removes it from Songs and its search results. It remains available in Album Details. Removing a track from the library also removes it from Album Details.

**Range selection.** Click a song, then hold Shift and click another. The selection includes both endpoints and all songs between them in the displayed order, including CUE tracks across groups. Shift-clicking a CUE track does not start playback.

**Select all and mixed selection.** Press Ctrl+A to select all visible songs and CUE tracks. In the native menu, **Remove from music library** applies to the entire selection. **Hide selected CUE tracks from Songs** affects only the CUE tracks.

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
- **Adding or replacing lyrics during playback.** In CUE playback, the plugin supplies only the current track’s LRC. If the track has no match and Salt Player has no other lyrics, the native page shows “No lyrics”. Adding, editing or deleting the current LRC refreshes it on volumes that report changes. Otherwise, switch tracks and return, or use **Refresh CUE** in Album Details. Check the **分轨歌词** line in the Ctrl+Alt+U diagnostics.
- **Full-length lyrics still appear.** Salt Player’s existing lyrics take priority by default. Turn on **Prefer CUE track lyrics** and reload to prefer a matching file. Explicit whole-file playback and hosts without track refresh support retain the disc timeline.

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

CUE now allows startup on Microsoft Store 1.21.0. Startup does not depend on a version or distribution allowlist. Native features depend on the host interfaces and granted permissions. The table records verification coverage. Other builds may differ. Removal records remain separate by channel. Storage of hidden tracks is unchanged.

**Checking UI compatibility.** Press Ctrl+Alt+U and find “兼容检测” under “原生专辑页”. A verified fingerprint of the Songs and shared list classes selects the tested layout. With an unknown fingerprint, CUE checks method signatures, parameter and return types, and the call from Songs to the list. Only a unique, compatible match enables drawing hooks. If you see “保留原生绘制”, native rendering remains in place. Include this line and the version and channel from the report header when reporting the issue.

| Platform | Distribution channel | Salt Player version | v1.5.0 verification |
| --- | --- | --- | --- |
| Windows | Steam | 1.21.0 | In-app tests and host archive checks passed |
| Windows | Microsoft Store (MS) | 1.21.0 | In-app tests passed |
| Linux | Steam | 1.21.0 | In-app tests passed |
| Windows | Steam | 1.20.0 | Host archive checks passed |

## Diagnostics and limitations

- Album Details follows the album grouping in Salt Player. Discs assigned to the same album can be stored in separate folders.
- Press **Ctrl+Alt+U** to find the current CUE sheet or select an external sheet with **Open CUE file…** (“打开 CUE 文件…”). The CUE window can display sheets that reference several files. Double-click a library-matched track to play it from the start.
- If tracks are missing in Album Details, open Manage Tracks → Recognition Diagnostics (“管理分轨 → 识别诊断”) to see which files matched and which tracks can be displayed. The `FILE` line in an external CUE sheet should point to the full-length audio file in the library. The CUE window also offers a native interface report.
- The native UI integrates through Workshop. Some integration points may need to be updated after a Salt Player upgrade.

## How to view, copy and submit diagnostic reports

Keep the player open after reproducing the problem. Press **Ctrl+Alt+U** to open the CUE window, then choose Diagnostics (诊断) at the top right. In Manage Tracks (管理分轨) the same button is called Recognition Diagnostics (识别诊断). Pick the report that fits the problem.

| Problem | Where to view and copy the report |
| --- | --- |
| Lost selections, shuffle or track changes | Click “复制多选与随机记录” immediately and paste the events into a text editor to read them. The report shows the last 60 events and the latest event of each key type if it fell outside that window. Restarting the player or reloading the plugin clears them. |
| Missing tracks, wrong track count or start times | Choose 管理分轨 → 识别诊断 on the affected album. If the controls are hidden, open the sheet with Ctrl+Alt+U. Review the results for each file. Once the summary appears, click “复制诊断摘要”. |
| Disappearing artwork | While the cover is missing, keep the track playing. Open “原生接口报告”, select “刷新报告” and “复制原生接口报告”. Share “播放封面”, “封面现场” and “封面绘制”. Include the affected view, whether this only happens on first expansion and any other active plugins. Mention if the artwork returned when opening diagnostics. |
| Songs, playback bar or plugin integration | Open “原生接口报告”. For Songs issues, click “开始歌曲页诊断”, reproduce the problem in Songs, return to the report, then choose “刷新报告” → “复制原生接口报告”. |

For artwork issues, include the renderer and whether you changed discs. Keep the 跨碟保留, 跨碟回退 and 延续时标识变更 counters. For lock screen issues, include Windows 锁屏. A ready file alone does not confirm that Windows displayed it.

**Check queue preparation time.** If a queue is slow to start, choose 复制多选与随机记录 and look for 队列准备. The line shows the time spent finding CUE tracks, reading the library, matching durations and building candidates. When no CUE matches the current queue, the last three steps show 跳过 and playback stays with Salt Player. These measurements exclude decoding and audio output.

**Read the shuffle report.** “历史回退” goes back through playback history. “随机抽取” draws from the current candidates. For automatic transitions, include the lines marked “普通文件结束” (ordinary file end), “分轨文件结束” (end of the CUE audio file) or “分轨边界” (segment boundary). If control returned to Salt Player (“交还宿主”), mention which track actually played next.

**Save a log file.** When “已复制” appears, press **Ctrl+V** in Notepad or another text editor and save the text as `CUE-diagnostics.txt` in UTF-8. Paste each report before copying another. If an older version lacks the button, select the relevant text and press **Ctrl+C**, or take a screenshot of the affected area.

**Check privacy before sharing.** Remove usernames, local paths, private file names and personal details from text and screenshots. Keep the plugin and player versions, OS, distribution channel and event order. Audio files are unnecessary.

**Submit on GitHub.** Open the [bug report form](https://github.com/tigerJX95/CUE-for-Salt-Player/issues/new?template=问题反馈-bug-report.yml). Describe the steps, actual behavior and expected result. Paste the reviewed text or drag the `.txt` file into “Screenshots, Logs, or Additional Context”. If an issue already exists, add a comment there. For shuffle problems, specify Previous, Next or natural end and how often the problem occurs.

## Build from source

Use **JDK 25**. The Gradle Wrapper uses **Gradle 9.8.0**. Run the appropriate command from the project root.

| Platform | Command |
| --- | --- |
| Windows | `build.cmd` |
| Linux | `bash gradlew clean test plugin` |

The build produces `build/libs/CUE_for_Salt_Player_v1.5.0.spmod`.

Licensed under the [MIT License](../LICENSE).

Development and release checks: [开发与发布检查](DEVELOPMENT.md).
