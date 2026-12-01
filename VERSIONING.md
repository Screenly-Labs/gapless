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

Up to `0.2.0` the library used semantic versions under `io.github.514sid:gapless`, with the Kotlin package `io.github._514sid.gapless`. `2026.11.0` kept that Kotlin package under the new `io.screenly.labs:gapless` coordinates; from `2026.12.0` the package is `io.screenly.labs.gapless`. Calendar versions sort after those semantic versions, so dependency tools see `2026.11.0` as newer.

A calendar version says when, not what: read the release notes before upgrading, as the API can change in any release.

## Releasing

Releases are cut from git tags. Pushing a `v<VERSION>` tag runs the **Publish** workflow, which does the rest.

1. Open a PR that sets `VERSION` in `gradle.properties`: the current year and month, and `SEQ` one higher than the last release this month, or `0`. Merge it into `master`.
2. Tag the merge commit on `master` and push the tag:

   ```sh
   git checkout master && git pull
   git tag -s v2026.11.0 -m "v2026.11.0"
   git push origin v2026.11.0
   ```

3. The **Publish** workflow then:
   - checks that the tag, without its `v`, equals `VERSION` and that the tagged commit is on `master`, and stops if either is wrong;
   - publishes the library to Maven Central and GitHub Packages;
   - creates the GitHub Release for the tag, with generated release notes and the published AAR attached.

Don't create the GitHub Release by hand: the workflow creates it, and fails if one already exists for the tag.

If the tag check fails, delete the tag (`git push --delete origin v<VERSION>`, then `git tag -d v<VERSION>`), fix `VERSION` or the tag, and push again. Once Maven Central has accepted a version it can't be replaced, so a broken release is fixed with the next `SEQ`.
