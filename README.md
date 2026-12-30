# MusicBrainz + ListenBrainz, for SpottyFly

SpottyFly's copy of [MrNuggles/spotube6-plugin-listenbrainz](https://github.com/MrNuggles/spotube6-plugin-listenbrainz)
(AGPL-3.0-or-later), which did the work of writing it. It comes with SpottyFly; it also installs in Spotube 6.

What differs: the name, where updates are looked for, how the app names itself to the services, and searches are
taken literally ("AC/DC" no longer fails).

[MusicBrainz](https://musicbrainz.org) provides the search and track details with no account.
[ListenBrainz](https://listenbrainz.org) takes your listens, loved songs, playlists and recommendations, after you
paste your user token.

## Build

Needs JDK 21.

```bash
rm -f brainz/build/generated/plugin.json && ./gradlew :brainz:packageProductionPlugin
```

## Licence

[AGPL-3.0-or-later](LICENSE)
