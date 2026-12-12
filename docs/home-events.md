# Home event index

Normal Home checks the configured remote event index on entry and every 15 minutes. The first enabled event whose inclusive dates contain the current local date appears above the other Home content; dates are checked every minute. Events do not appear in Cave or change Home or theme settings. Unavailable, expired, disabled or empty events are removed; network and validation errors are logged without breaking Home. The configured index location is in `app/src/main/kotlin/me/enivzoy/anilife/app/data/HomeEvents.kt`.

## Format

The index is a JSON object with an `events` array of up to 50 entries. Set the optional top-level `enabled` to `false` to disable the index.

Each event has a unique lowercase kebab-case `id` (1–64 characters), a nonblank `title` (1–120 UTF-16 code units, with no leading or trailing whitespace or control characters), exact `YYYY-MM-DD` dates with `start <= end`, and a `mode`. Optional `enabled` and `chineseTitles` booleans both default to `true` and `false` respectively.

- **Country mode:** Specify an uppercase two-letter `country` and integer `limit` from 1 through 50. AniList returns non-adult anime sorted by popularity.
- **IDs mode:** Specify `ids`, an array of 0–50 distinct positive AniList IDs, each no greater than 2147483647. Results retain the specified order; an empty array shows no row.

Both modes remove adult titles and respect Strict Filter. Invalid required or recognised fields reject the index; unrecognised fields are ignored. Results are limited to one AniList page, so filtering may leave fewer cards than requested.

```json
{
  "events": [
	{"id":"chinese-new-year","title":"Chinese New Year","start":"2027-01-30","end":"2027-02-13","mode":"country","country":"CN","limit":21,"chineseTitles":true},
	{"id":"chinese-new-year-2028","title":"Chinese New Year","start":"2028-01-19","end":"2028-02-02","mode":"ids","ids":[126403,114121],"chineseTitles":true}
  ]
}
```

Index downloads are capped at 64 KiB, translations at 4 MiB, and requests time out. Chinese titles are fetched on demand from data maintained by soruly (MIT). They are transient display labels only: they are not persisted or distributed with the app and do not overwrite provider-matching titles. If lookup fails, the normal title is used.
