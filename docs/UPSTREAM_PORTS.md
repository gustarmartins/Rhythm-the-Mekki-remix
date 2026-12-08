# Upstream ports after the 6.1 Stable baseline

The 6.2 development line selectively ports upstream changes from main at
`85fea209c4d44046192d830faa9181db3ece82ad`. These are reconciled ports, so whole-patch
ancestry or patch equivalence alone is not a complete feature inventory.

| Upstream source | Integrated portions | Retained fork behavior / deliberate exclusions |
|---|---|---|
| `008deb1d` | Stable date-added resolver shared by scanner and repository | Strong recording/path checks, duplicate/relocation guards, scoped fingerprinting, null-provider retention; no weak filename-only identity cache |
| `31ef699d` | Hashed artist image names, conservative legacy ownership, host-folder portrait rules, case-insensitive refresh | Bounded/atomic network cache writes and protected audio artwork saves |
| `669e5851` | Create-with-selected-song path and single click ownership in song pickers | Existing ordered PlaylistWriteQueue and deletion/lifecycle handoff; no parallel targeted writer or larger-list-wins reload heuristic |
| `e1688fc4` | SAF tree resolution, persisted read grants, safe folder suggestions and feedback | Existing central scan scope; no broad fallback for opaque IDs, startup path rewriting or automatic full disk traversal |
| `2a1097e8` | Shared Media3 repeat icon mapping, near-transition end-pause guard | Service-owned occurrence/queue snapshot protocol; no first-matching-song-ID fallback |
| `9fe18999` | Codec classification, badges, filters and regression cases | No optional telemetry dependency or physical bit-perfect/object-rendering claims; no lossless inference for lossy Atmos from bitrate alone |
| `fc7c72a3` | Active Library pager scroll/refresh state, adaptive notification interval editor, onboarding labels | Existing dialog sizing and accurate lyric fallback descriptions |
| `96c2dcca` | Custom/pinned AutoEQ preset UI corrections only | DSP controls and lifecycle, selected-route model and atomic playback rate; no decoder policy, float-output migration or broad inspector |

`4cad8c03` speed/pitch synchronization is already covered by the fork's atomic
PlaybackRateStore/applyPlaybackRate path and is not reapplied. The two large queue
reorder commits (`e4333aa5`, `5b525fbb`) and release/version bumps are not copied.
The experimental metadata branch already overlaps the fork's bounded ID-map
pipeline; incomplete-metadata shortcuts and obsolete Room/tag history are omitted.

The Home/Last.fm/wavy changes from Nightly 8701 are retained. Compilation, JVM
regressions and both signed release builds run in the normal cloud workflow.
Installation, real output-route behavior and physical Bluetooth/car acceptance
remain separate from those automated checks.

## December 8 queue review

Fork Nightly 10601 (`e8d5eff6`) and upstream Nightly 1419 (`bdabe0c7`) share
merge base `ef16e7bd`. The default branches have 191 upstream-only and 186
fork-only commits. A trial merge against the 10601 release tree produced 70
conflicting paths. [Compared revisions](https://github.com/gustarmartins/Rhythm-the-Mekki-remix/compare/e8d5eff63ca1f26b4868016c864c7ef5213831ab...bdabe0c7d89fac5735a4926ad31a0414d5d39f19)

| Change | Decision | Queue behavior |
|---|---|---|
| Filtered search and genre playback | Port | Search rows, the expanded results list and overflow Play pass the ordered local matches. A stale result falls back to the tapped song. The fork's queue-action preference still handles the request. [Upstream change](https://github.com/cromaguy/Rhythm/commit/fc21482c217b48d25ec620c1e345838bf21b2032) |
| Infinite shuffle | Skip | The fork already fills the tail from its service-owned library cycle, after pending requests. A second writer in the ViewModel would compete with that order. [Upstream change](https://github.com/cromaguy/Rhythm/commit/fc36727ef17315fc9f84e19cba0612a430e6340a) |
| Crossfade scheduling | Consider a selective timing port | The full patch depends on upstream timeline, scheduling and AutoMix helpers. The fork identifies duplicate occurrences by token and maintains a virtual Bluetooth queue. Any timing port needs tests across both shuffle engines and duplicate transitions. [Upstream change](https://github.com/cromaguy/Rhythm/commit/3bd83508ae703f78fed7c0f4489ee40483e0cf63) |
| Duplicate finder | Optional library feature | Title, artist and duration can suggest copies for inspection. Album, playlist and FIFO playback retain explicitly selected occurrences. [Upstream change](https://github.com/cromaguy/Rhythm/commit/0b309d84284b657ddd5d50079a67019ceaf4dff7) |

The Library Shuffle opener was a fork regression in the list-replacement path.
The repair keeps the explicit Shuffle action distinct from an individual song
selection that inherits shuffle. [Introducing fork change](https://github.com/gustarmartins/Rhythm-the-Mekki-remix/commit/262338df1af)
