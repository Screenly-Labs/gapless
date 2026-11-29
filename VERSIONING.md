# Versioning

Gapless uses [Calendar Versioning](https://calver.org), like the other Screenly Labs projects:

```
YYYY.0M.SEQ
```

| Segment | Meaning | Example |
|---|---|---|
| `YYYY` | Full year | `2026` |
| `0M` | Zero-padded month | `11` |
| `SEQ` | Release number within the month, from 0 | `0` |

Examples: `2026.11.0`, `2026.11.1`, `2026.12.0`.

Up to `0.2.0` the library used semantic versions under `io.github.514sid:gapless`. Calendar versions sort after them, so dependency tools see `2026.11.0` as newer.

A calendar version says when, not what: read the release notes before upgrading, as the API can change in any release.

## Releasing

1. Set `VERSION` in `gradle.properties`: the current year and month, and `SEQ` one higher than the last release this month, or `0`.
2. Merge, then publish a GitHub release tagged `v<VERSION>` (e.g. `v2026.11.0`). The **Publish** workflow pushes it to Maven Central and GitHub Packages.
