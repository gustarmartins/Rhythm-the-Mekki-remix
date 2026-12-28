# Automatic library playback

Albums and playlists keep their context order. Selecting a song from Search
queues only that track so automatic continuation supplies the follow-up queue
instead of sibling title matches. Play Next requests retain FIFO order and their
individual occurrences, including deliberate duplicates. Repeat One and Repeat
All take priority over library continuation.

With **Continue with device library** enabled, reaching the end appends a pass
through the available local library, even when shuffle is off. This does not
shuffle the chosen album/list or change the shuffle toggle. Automatic additions
exclude the current song and songs already visited in the current library cycle.
Only playback records a visit; generating a queue does not. The cycle history is
persisted separately from the queue, so replacing a search, restarting the service
or trimming old queue entries does not make visited songs eligible again. Once
the available library is exhausted, a new cycle starts, avoiding an immediate
repeat when more than one song exists.

Queue, shuffle/repeat persistence, continuation, and online suggestion controls
live together under **Settings → Queue & Recommendations**. **Auto add** builds
an initial tail from that same unvisited library pool. Explicitly saved
**Automatic mix** choices are retained across updates; **Smart mix** blends
online similarity signals (when active), evolving recent-vibe context, genre and
theme cues, personal favorites/play history, and artist spacing without locking
the library to one artist or genre forever. Explicit album and list choices can
still replay tracks intentionally. Existing queues are preserved through an
update: select a new song/list to replace a previously generated mix.

Music Assistant retains its server-owned queue and continuation. Device-library
continuation does not alter that queue. Paused playback is never started by
autofill. Turning continuation off keeps tracks already queued.

## Free online suggestions (ListenBrainz & Deezer)

Enable **Settings → Queue & Recommendations → Free suggestions (ListenBrainz &
Deezer)** and open **ListenBrainz & Deezer setup**. No API key, login, or
scrobbling is required:

- **Deezer** (enabled by default inside Free suggestions) queries keyless public
  endpoints (`/search/artist`, `/search/track`, `/artist/{id}/related`,
  `/artist/{id}/radio`, `/artist/{id}/top`, and `/album/{id}` English genres) to
  discover similar artists, radio tracks, and genre/theme tags.
- **ListenBrainz** (optional public username, with a direct link to import
  history from Last.fm) queries keyless public user top artists, top recordings,
  and loved tracks (`api.listenbrainz.org`) plus co-listening similar artists
  (`labs.api.listenbrainz.org`).
- Returned artists, tracks, and tags are matched strictly against local device
  files and also feed Home **Made for you** sections; external streams are never
  added to the local queue.

## Legacy optional Last.fm suggestions

Existing Last.fm API keys stored in Rhythm are preserved and omitted from
settings exports. When enabled alongside Free suggestions, Last.fm similarity
signals (`track.getSimilar`, `artist.getSimilar`, tags, and optional public
username stats) are merged with ListenBrainz and Deezer signals on a best-effort
basis.

Lookups happen asynchronously off the main thread when library continuation or
Home recommendations need them, with bounded timeouts, in-memory TTL caching,
and graceful local fallback when offline or when a provider returns no matches.
Changing the queue cancels obsolete work; repeat, current occurrence and pending
requests are checked again before appending.

Regression coverage includes 2,000-song cycles across queue replacements,
unplayed discarded tails, skipped search prefixes, history compaction, new and
removed files, duplicate IDs, random cycle order, recommendation diversity, and
ListenBrainz/Deezer/Last.fm transport, merge, cache, and failure tests using
mock servers and deterministic clocks. They do not establish live on-device
recommendations or physical-car playback acceptance.
