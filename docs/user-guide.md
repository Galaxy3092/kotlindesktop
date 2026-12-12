# User guide

## Playback and providers

- Automatic playback tries the Sub or Dub preference in **Settings > Player > Playback**. Availability depends on provider metadata and actual tracks. Older downloads without a recorded variant can still be played directly.
- **Settings > Servers** lets you prioritise or disable discovered servers. Discovery is not exhaustive and does not guarantee playback. Disabled servers are excluded from playback and downloads.
- Subtitle and audio tracks depend on the source; burned-in text cannot be disabled or restyled.
- Import supported WebAssembly providers under **Settings > Providers**. **Only import providers you trust.** A Ready status does not guarantee a working stream. Modules are limited to 4 MiB; network and execution restrictions apply. See [provider development](../creating-extension.md) for details.

## Notifications and recaps

- Episode notices run while AniLife is open; an airing notice does not guarantee a stream is available. Download notices and desktop pop-ups are optional; pop-ups depend on system support and permissions.
- Recap search sends the series title to YouTube; results may be unrelated or unavailable.
- Create a local episode mashup only using media you have permission to download and combine. It needs a known episode count, available episodes, FFmpeg, and substantial time, bandwidth and disk space.
- Finished videos are saved in the series' `Recaps` folder under your configured download location. Manage them under **Settings > Downloads**.
- Temporary files are cleaned up on completion or cancellation; after an unexpected shutdown, an unused `.anilife-recap-download-*` folder may need manual removal.

## Settings and appearance

- **Settings > Recommended** explains optional suggestions. Smart downloads is experimental: it uses bandwidth and storage, may delete older smart-downloaded episodes according to your deletion setting, and enables diagnostic logging. Review its settings before enabling it.
- Holiday and community presets require an available preset index and confirmation; **Apply all** does not change your theme. Save custom colours first: most presets replace the current stylesheet.
- The Chinese New Year preset can temporarily enable the Simplified Chinese preview and diagnostic logging. Previous theme and language settings are restored after the event unless changed manually.
- Effects and reduced-motion controls can disable overlays; effects are not drawn over playback. Optional offline menu ambience is under **Settings > App > Experimental**. Music credits are in `app/src/main/resources/ambience/CREDITS.txt`.

## Interface language

The optional Simplified Chinese interface preview is incomplete and enables diagnostic logging. Interface language and anime title display are separate settings; content, audio and subtitle preferences are unchanged. See the [localisation index](../LOCALISATION.md) for coverage.

If you cannot navigate the interface, close AniLife and launch it from PowerShell with `$env:ANILIFE_UI_FORCE_ENGLISH='1'; & "$env:LOCALAPPDATA\AniLifeApp\AniLife.exe"` (adjust for a custom install). Select English in settings, close AniLife, then run `Remove-Item Env:ANILIFE_UI_FORCE_ENGLISH`. The override does not change the saved preference itself. Developers can use `-Danilife.ui.forceEnglish=true` instead.

## Diagnostic logging

- Logging is **off by default**. Enable **Settings > Diagnostics** and reproduce the issue to collect diagnostics. While an opt-in experimental feature under **Settings > App > Experimental** is enabled, diagnostics are forced on and the switch is locked; the saved preference is restored when the last experimental feature is turned off.
- App, updater, provider and server logs: `%LOCALAPPDATA%\AniLife\logs`. Discord log: `%LOCALAPPDATA%\AniLife\discord-presence.log`. Older logs remain in `%APPDATA%\AniLife\logs`.
- Review logs for private information before sharing; redaction is best-effort. Turning logging off retains existing logs; update status markers and JVM crash dumps may still be created.
