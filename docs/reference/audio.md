# Background audio

`GaplessAudio` plays sound with no picture, such as background music or announcements, apart from any
player. Tracks follow each other with no gap, and the app chooses each next one, as it does for a player.

```kotlin
val music = GaplessAudio(applicationContext)
val tracks = listOf(
    GaplessAudioTrack("song-1", "https://example.com/music/1.mp3"),
    GaplessAudioTrack("song-2", "https://example.com/music/2.mp3"),
)
var next = 0

scope.launch {
    music.events.collect { event ->
        // Stage the next track as each one starts, so it follows with no gap.
        if (event is GaplessAudioEvent.Started) music.prepareNext(tracks[++next % tracks.size])
    }
}
music.play(tracks[0])

// Later, when the screen goes away:
music.close()
```

- `prepareNext` stages the track that follows the one playing. Media3 plays the two as one playlist, so the
  join has no gap, and an encoder's padding is trimmed where the file records it (MP3 with a LAME or iTunes
  header, AAC in MP4). `play` cuts to a track at once and forgets the staged one. Staging again replaces
  the staged track.
- `events` reports `Started`, `Completed`, `Ended` and `Error` for each track, each with its `playbackId`.
  The latest one is replayed to a new collector, so an app that collects with `repeatOnLifecycle` and
  stages the next track on `Started` doesn't lose the music when the screen was off as a track started.
  A network error or an audio output that goes away for a moment, as when HDMI renegotiates, is retried
  where the track was, up to three times with a growing delay, before it counts as failed. A track that
  fails is reported, and the staged track, if any, plays instead; with none, the channel falls silent until
  the next `play`. A live stream that falls behind its window rejoins at the live edge.
- `current` is the track playing with what its file says about itself: title, artist, album and cover art
  from its tags, and its length. With `positionMs`, that is enough for a now-playing card, for example a
  `GaplessAsset.Content` in a player of its own. A file without tags gives nulls.
- It takes no audio focus. It plays alongside the sound of videos, pages and TV inputs, and nothing pauses
  it but the app. `volume` sets the channel's volume, multiplying each track's own. To duck the music under
  an announcement, play the announcement on a second `GaplessAudio` and lower the first one's `volume`
  while it plays.
- It plays whatever Media3 plays as audio: MP3, AAC, FLAC, Opus, WAV and audio streams over HLS. A video
  file plays its sound only; no video decoder is opened. A live stream has no length.
- It lives as long as the app keeps it, independent of any `GaplessPlayer`. Create it on the main thread
  with an application context, and close it when done. Its other calls work from any thread, a timer's
  included; off the main thread they run there a moment later. To keep music playing across an activity being
  recreated, hold it somewhere that outlives the activity, such as a `ViewModel`.
