# CloudStream Desktop audit, 27 December 2026

The audit used the Windows desktop development build with JDK 21 and a separate data directory. The work covered browsing, settings, input, playback, provider startup, metadata, connectivity and update recovery. Tests used local fixtures wherever a live account, installer or third-party extension would make the result hard to reproduce.

## Findings and fixes

| Area | What could go wrong | Change and verification |
| --- | --- | --- |
| Narrow windows | Only six of the sixteen button colors were visible. Translated labels and actions could be clipped. | Color choices and action groups wrap. Settings captions and informational text have room to expand. Checked the Colors page after scrolling and inspected localized screens. |
| General settings | Opening the page for the first time could launch a Windows registry query on the UI thread to display the default folder. | Resolve the label on an I/O thread when no custom path is set. Confirmed the resolved label appeared and registry lookup no longer appeared in UI thread samples. |
| Input and scrolling | Slider drags could save more than once. Horizontal swipes and hero artwork could point the wrong way in Arabic. | Slider steps use the range origin and commit once per gesture. Horizontal drag, fling, progress and scrims follow layout direction. Covered keyboard, pointer, fixed ranges and RTL. |
| Browsing | A refreshed hero list could leave the old index selected. Duplicate provider keys could collide with generated suffixes. Scrolling near the end of results could launch overlapping requests. | Reset and clamp hero state, reserve provider keys before assigning suffixes and serialize pagination within a query. Tested hero state, compact controls and duplicate keys. |
| Player | A rejected source after release could stay on “Starting playback”. A three-digit volume level clipped during expansion. | Deliver validation errors to the current load and give the number its full width. Reproduced a rejected URL, then played a silent local file, sought and changed volume. |
| Source selection | An unknown quality could be labeled SD. Server names could influence language ranking. Failed links could repeat or stale callbacks could affect a later episode. | Read quality from descriptive metadata, separate URL search from language matching, skip failed automatic choices and discard obsolete work. Regression tests cover incremental probes, retries, duplicate episodes, remakes and numbered titles. |
| Extension startup | A fast provider could mask slower cached entries. Looking up missing icons could read installed plugins during rendering. | Merge catalog entries by plugin path, keep live data and refresh icons off the UI thread. Tested startup ordering and removal of uninstalled plugins. |
| Metadata and network | Blocking metadata reads, cancelled requests and repeated connectivity checks could waste work or return stale results. | Move reads off the UI thread, bound caches, cancel redundant requests and share connectivity checks per client. Verify that changing the configured client invalidates the result. |
| Episode dates | A provider timestamp without an offset was interpreted as UTC. This shifted the displayed time by 5½ hours on the test system. | Use the system time zone when the offset is absent. Preserve explicit offsets including zero. The only library implementation change is inside `Episode.addDate`. Keep this tagged change or its upstream equivalent during future syncs. |
| Updates | An incompatible patch could be offered repeatedly. A failed rollback could lose the recovery copy. | Validate before applying, track interrupted attempts, keep backups after incomplete restoration and fall back to the full installer for unusable patches. Local tests cover interrupted transfers, checksums, duplicate entries, failed moves and rollback. |

## Runtime checks

Requested an 820 × 630 window at 150% display scaling. Checked 19 destinations in each of five languages. English, German and Russian used Dark. Arabic used Light with right-to-left layout, and Spanish used Light.

- The eight main destinations were Home, Search with a query, Explore, Library, Schedule, History, Stats and Extensions.
- The eleven Settings destinations were Overview, General, Appearance, Colors, Player, Sources, Account, Security, Updates, Backup and About.
- The text overflow detector reported no cuts during the 95 final route checks. Screenshots were spot-checked. Poster titles and two-line synopses can still ellipsize by design. The detector cannot validate every alignment or off-screen control.
- A separate player check confirmed that a disallowed source produced a visible failure. A silent 60-second local clip played, sought to 13 seconds and continued past 14 seconds. The expanded volume control showed 200 and accepted a change to 104 without overflow.

## Performance observations

With frame instrumentation and screenshots enabled, median frame time was 16.6–16.7 ms. The first navigation pass had a 26.3 ms 95th percentile and one 666.5 ms frame. Subsequent passes had 17.8–18.0 ms 95th percentiles and occasional frames as long as 289.1 ms.

Repeating Settings navigation without screenshots confirmed a first-visit stall. UI thread sampling identified the Windows folder query. After moving that work off the UI thread, a separate instrumented first visit still had a 671 ms frame, with class loading and layout in the samples. This remains a visible risk on cold launch. These measurements describe development sessions only. No packaged A/B speed, memory or battery comparison was performed.

## Verification scope

Ran `gradlew.bat :library:jvmTest :android:test :app:test :app:offlineParityTest --continue` on JDK 21. Gradle reused unchanged results where applicable.

| Suite | Passed | Failed | Skipped |
| --- | ---: | ---: | ---: |
| Desktop app | 1,355 | 0 | 0 |
| Android compatibility | 203 | 0 | 0 |
| Library JVM | 551 | 0 | 0 |
| Separate offline compatibility run | 5 | 0 | 0 |

The main suites total 2,109 tests. The offline checks are reported separately to avoid double counting. All 21 episode-date tests also passed in separate JVMs using Los Angeles, UTC and Adelaide time zones.

The offline compatibility check uses synthetic `.cs3` plugins. It exercises loading and playback in isolation. The Android compatibility module and extension method signatures are unchanged in this audit. Real providers, account sync, media downloads, a live installer upgrade and every display or graphics configuration were outside the runtime checks.
