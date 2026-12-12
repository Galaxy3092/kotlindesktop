# AniLife for desktop

Discover, watch and keep track of anime in one Windows desktop app.

[![Build status](https://github.com/anilifecommunity/kotlindesktop/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/anilifecommunity/kotlindesktop/actions/workflows/build.yml?query=branch%3Amain)
[![Last commit](https://img.shields.io/github/last-commit/anilifecommunity/kotlindesktop/main?label=last%20commit)](https://github.com/anilifecommunity/kotlindesktop/commits/main)
[![Windows x86-64](https://img.shields.io/badge/platform-Windows%20x86--64-0078D4?logo=windows&logoColor=white)](#install)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.2.21-7F52FF?logo=kotlin&logoColor=white)](#build-from-source)

[![Latest release](https://img.shields.io/github/v/release/anilifecommunity/kotlindesktop?label=latest%20release)](https://github.com/anilifecommunity/kotlindesktop/releases/latest)
[![Latest HOTFIX](https://img.shields.io/github/v/release/anilifecommunity/kotlindesktop?filter=*-HOTFIX&include_prereleases&sort=semver&label=HOTFIX)](https://github.com/anilifecommunity/kotlindesktop/releases)
[![Latest PRE](https://img.shields.io/github/v/release/anilifecommunity/kotlindesktop?filter=*-PRE&include_prereleases&sort=semver&label=PRE)](https://github.com/anilifecommunity/kotlindesktop/releases)
[![Latest TESTING](https://img.shields.io/github/v/release/anilifecommunity/kotlindesktop?filter=*-TESTING&include_prereleases&sort=semver&label=TESTING)](https://github.com/anilifecommunity/kotlindesktop/releases)
[![Latest beta](https://img.shields.io/badge/latest%20beta-Actions%20build-f0883e)](https://github.com/anilifecommunity/kotlindesktop/actions/workflows/build.yml?query=branch%3Amain+is%3Asuccess)

[Get started](#install) · [Features](#highlights) · [How playback works](#how-playback-works) · [Build from source](#build-from-source)

AniLife uses AniList for show information and libmpv for playback. Streams come from third-party providers; availability varies.

## Highlights

- **Discover anime:** Search AniList, browse trending and seasonal titles, and follow the airing schedule.
- **Make Home yours:** Reorder or hide rows, browse categories, or try experimental infinite scrolling.
- **Watch your way:** Stream or play local episodes with libmpv, picture-in-picture, subtitles, speed controls and shortcuts.
- **Pick Sub or Dub:** Set your preferred playback variant and choose or prioritise available servers.
- **Skip and resume:** Use AniSkip timestamps when available and continue from saved progress.
- **Download and upscale:** Queue episodes, detect existing downloads and upscale to 4K.
- **Keep track:** Manage AniList and MyAnimeList lists and show Discord Rich Presence.
- **Stay notified:** See episode notices and opt in to download notices or desktop pop-ups.
- **Explore recaps:** Read a synopsis, search for videos or create a local episode mashup.
- **Personalise:** Choose themes, fonts, effects and optional menu ambience.
- **Try recommended settings:** Review suggestions and apply them individually or together.
- **Choose your language:** Try the incomplete Simplified Chinese interface preview, separately from title preferences.
- **Bring your data:** Import or export backups and MAL XML; use the command palette to navigate.

Provider availability varies. **Only import providers you trust.** Experimental features can enable diagnostic logging, and Smart downloads may delete older episodes according to your settings. See the [user guide](docs/user-guide.md) for details, recovery and privacy guidance.

## Install

Download a build from [Releases](https://github.com/anilifecommunity/kotlindesktop/releases):

- **Base MSI or EXE:** Per-user install, normally at `%LOCALAPPDATA%\AniLifeApp`. Choose a dedicated, writable folder.
- **Portable MSI:** Separate per-user install, normally at `%LOCALAPPDATA%\AniLifePortableApp`, without shortcuts.
- **Portable EXE:** Unpacks to a temporary folder and launches the app.
- **Beta builds:** Available as Actions artifacts; these are untested and require a GitHub sign-in.

**Upgrading an older version?** Back up `%LOCALAPPDATA%\AniLife` before uninstalling or upgrading: older uninstallers can delete it. Restore the backup before the first launch so the one-time migration can use it. Current uninstallers leave unrelated files, user data and downloads in place.

The in-app updater waits for installation and tries to restart AniLife. The first update to the restart fix may still need a manual reopen because it uses the older updater. Update checks use the app's configured release source, which may differ from this repository's releases.

## Data and first launch

- **Settings, history and providers:** `%APPDATA%\AniLife`.
- **Credentials, runtimes, caches and logs:** `%LOCALAPPDATA%\AniLife`.
- **Downloads:** `Videos\AniLife` by default; update installers are staged in `%LOCALAPPDATA%\AniLifeUpdater`.
- **Migration:** Eligible Local and Roaming data is copied once without replacing existing files. Restore old backups **before** the first launch; saved paths may differ between computers.
- **MyAnimeList:** A default client ID is provided. Override `MAL_CLIENT_ID` using an environment variable or `.env` file; keep credentials private.

## Build from source

Install JDK 21, then run these commands from the project folder on Windows:

```powershell
.\gradlew.bat :app:run
.\gradlew.bat test --no-configuration-cache
.\gradlew.bat :app:packageMsi --no-configuration-cache
.\gradlew.bat :app:packageExe --no-configuration-cache
```

- Build installers on Windows. Tests requiring libmpv skip when it is not installed.
- CI in `.github/workflows/build.yml` builds Windows installers on `main` and version tags; tags also create a GitHub release.
- Use `v<major>.<minor>.<patch>-<suffix>`, for example `v1.2.0-RELEASE`. Suffixes must be uppercase: `HOTFIX` and `RELEASE` are stable; `PRE` and `TESTING` are prereleases.
- The app version includes the suffix; the MSI/EXE package version uses the numeric part.

## Keyboard shortcuts in the player

| Key | Action |
| --- | --- |
| Space, K | Play or pause |
| Left, Right | Seek 5 seconds |
| J, L | Seek 10 seconds |
| Up, Down | Volume |
| M | Mute |
| F | Fullscreen |
| Z, X | Subtitle delay, earlier or later |
| [ and ] | Playback speed |
| I | Picture in picture |
| A, D | Previous or next frame |
| S | Save screenshot |

Change bindings under **Settings > Player**. Bindings use single keys; Escape cancels editing, and Tab, modifier keys or Ctrl, Alt and Meta combinations cannot be assigned. When a player control has keyboard focus, Space, Enter, Tab and arrow keys operate or navigate controls; click the video to return focus to playback shortcuts. Picture-in-picture shortcuts work while its window is focused.

## Layout

| Module | Contents |
| --- | --- |
| `core` | Data models and the AniList and AniSkip clients |
| `mpv` | A JNA binding to the libmpv client and render API |
| `app` | The Compose UI, providers, downloads, MAL sync and Discord presence |

AniLife ships without bundled provider modules. Imported providers implement one WIT interface and run as WASI Preview 2 components; see **Settings > Providers**.

## How playback works

AniList supplies show metadata. Episodes and streams come from the providers, keyed by the AniList ID, and AniSkip supplies the intro, outro and recap ranges.

```mermaid
sequenceDiagram
    actor You
    participant UI as Compose UI
    participant AL as AniList
    participant P as Providers
    participant AS as AniSkip
    participant M as libmpv

    You->>UI: Open a show
    UI->>AL: Fetch show details
    AL-->>UI: Metadata
    UI->>P: List episodes by AniList ID
    P-->>UI: Episodes
    You->>UI: Pick an episode
    UI->>P: Look up streams
    P-->>UI: Sources and subtitles
    UI->>AS: Look up skip times
    AS-->>UI: Intro, outro, recap ranges
    UI->>M: Load the chosen stream
    M-->>You: Video and audio
```

Providers supply the streams; AniLife does not host video. Sources and skip times may be unavailable.

## Automatic Home events

- Seasonal Home rows use a remote event index and local dates; they disappear when unavailable or expired without changing your settings.
- Optional Chinese titles are temporary display labels; normal titles are used if the lookup fails.
- See [Home event format](docs/home-events.md) for the index format and limits.

## Limitations

- Windows x86-64 is the supported desktop target; macOS is untested.
- The app does not host video. Streams come from third-party sites, and availability can change.
