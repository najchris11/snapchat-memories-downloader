# Splitting DashboardViewModel

Status: proposed, not started.

## The problem

MVVM is not what makes this code hard to work in. The state is observable, and tests can drive it
without a window. The problem is that the only view model also contains the import engine. `DashboardViewModel` is about 1,780 lines, and roughly 1,200 of them run an import:
extracting, tagging, combining, deduplicating and deleting files. That is not view logic.

Keep MVVM, and move the work out of the view model.

`LibraryScreen.kt` (about 1,490 lines) and `DashboardScreen.kt` (about 1,130) are also large, and
the Library scans, filters and sorts for itself with no view model. That is a separate, smaller
problem and is not covered here.

`DashboardViewModel` does five separate jobs today:

| Job | State it owns | Needs from the others |
|---|---|---|
| Run an import | the low-space offer; it also writes the run status directly | options, chosen source, folder |
| Report run status | progress, speed, ETA, step, logs, failure and warning counts | nothing |
| Choose an export | six fields, see below, plus file-access grants | whether a run is active |
| Save favorites | overrides, pending writes, a queue | the folder, the log |
| Close safely | close state | pending favorites, the active run |

What this costs:

- **Phases cannot be tested alone.** Testing one phase means building the whole view model and
  running every phase before it. Fourteen test files construct it directly.
- **Phases communicate through shared fields.** Any phase can write `progress`, `currentStep` or
  `pipelineFailureCount`, so whether the final state is right depends on the order of the code.
- **The chosen export can contradict itself.** `importMode`, `zipSourceMode`, `zipFolder`,
  `selectedZipFiles`, `htmlFile` and `detectedSource` all describe one choice. Nothing prevents
  `importMode = Legacy` with ZIPs selected. Today only setters that tests call can cause that.
- **A run reads live state.** `startSync` receives its options as arguments, but the pipeline reads
  the folder, the mode and the selected files from the view model after it has started. Guards on
  the production pickers keep this safe today, so it is fragile rather than broken.
- **Steps are bare numbers.** A finished run sets `currentStep = 4`, but the sidebar checks for
  `3`, so it never shows "Complete".

## The target

```
DashboardViewModel      starts, stops and closes; exposes state to the screens
 ├─ ExportSelection     the chosen export, as one value
 ├─ FavoritesStore      overrides, the ordered writer, reconciling with a scan
 ├─ RunStatus           progress, speed, step, logs, counts
 └─ ImportPipeline      run(request, status)
     ├─ ZipImport / HistoryImport    get the media files into the library folder
     ├─ MetadataPhase                write dates and GPS
     ├─ CombinePhase                 burn in overlays
     └─ DedupePhase                  find and remove duplicates
```

- `ImportPipeline` never sees the view model. It receives an immutable `ImportRequest` (source,
  output folder, options, low-space consent) and a `RunStatus`. It still uses Compose resources for
  its wording. `RunStatus` loads and owns `ProgressText`, because Stop needs it too.
- `ImportPipeline` returns an outcome: finished, or refused for space. A refusal carries the offer
  and the refused request, narrowed to the ZIP paths the offer lists. The view model shows the offer,
  and accepting it reruns that list with consent added. It must not list a source folder again.
- Each phase returns its counts. `ImportPipeline` adds them up, and it alone sets the step.
- `RunStatus` is the only writer of the status panel's state, and it takes the log lock.

Not proposed, because none of it solves a problem listed above: a dependency-injection framework,
use-case or repository layers, a move from snapshot state to `StateFlow`, or one view model per
screen.

## Rules every step must keep

These protect user files. Moving code is where they are easiest to lose.

1. The folder lock is taken before any work and released in `finally`, including on cancellation
   (D07). See "Gaps in today's code": one cancellation path misses this.
2. Only the current job may clear `isRunning`. A cancelled job can unwind after a new one starts (BUG-06).
3. In low-space mode, verify the extraction, then record it, then delete the ZIP. If either of the
   first two fails, the ZIP stays (D20).
4. Low-space consent covers one run, and only the archives the user was shown. It is never stored.
5. The index is saved with `writeMerging`, and dedupe reads favorites from disk, not from the run's
   copy (D04, D11).
6. Results are handled by one consumer at a time. Counters and the index map have no lock.
7. `CancellationException` is rethrown, and `Throwable` is still caught at the top of a run.
8. Closing waits for favorites before it stops the run, and tears nothing down if that wait times out.
9. A history import opens, flattens or deletes only the archives its own download results name. That
   includes ones already on disk from an interrupted run, but never another ZIP it finds in the
   output folder (D01). Later phases handle each file once, by path, because two export rows
   can resolve to one file (D08).
10. File-access grants (iOS security scopes, Android URI permissions) last as long as the selection
    or the run that uses them, whichever ends later.

## Gaps in today's code

These were found while reading and have not been reproduced. Fix each as its own change, with a
failing test first, before the step that moves the code.

| Gap | Fix before |
|---|---|
| `acceptLowSpaceOffer` reruns with the *current* selection. A picker that answers after the offer appears can change that selection, and a folder source is listed again, so a ZIP added meanwhile is picked up too. Either way, consent could cover ZIPs the dialog never listed. | Step 3 |
| The folder lock is returned through `withContext`. If Stop lands at that moment, the lock can be lost without being released, and the library stays locked until the app restarts. | Step 4 |
| `ProgressText.load()` runs before the `try`. If Stop lands first, `isRunning` is never cleared and Start stays disabled. Moving the call is not enough: a job cancelled before it starts never runs its `finally`, so clear the flag when the job completes. | Step 2 |
| A cancelled run that is still unwinding can write to a newer run's log and progress. Only `isRunning` is protected. Give each run its own handle to `RunStatus`, and ignore writes from an old one. | Step 2 |
| The sidebar checks for step `3`, but a finished run is step `4`, so it never shows "Complete". | Step 2 |

## Steps

Each step is its own PR to `develop` and leaves the app shippable. In steps 1 to 4 the view model
keeps its public properties and forwards to the new class, so the existing tests must pass
unedited. If one needs editing, the step changed behaviour. That includes the internal
`isRiffMislabeledAsPng`, which `DashboardViewModelTest` calls directly.

| # | Step | Risk | Notes |
|---|---|---|---|
| 1 | Extract `FavoritesStore` | Low | About 130 lines, already self-contained. Takes a folder getter and a log function. Pass in the view model's scope, so the writer's lifetime does not change. |
| 2 | Extract `RunStatus` | Low | Moves the status fields, the log lock, `PhaseProgress` and the counters. Keep `currentStep` as a number here. Replacing it with an enum is a separate follow-up, because six test calls pass the number to the sidebar or the compact stepper. |
| 3 | Introduce `ImportRequest` | Medium | Copy the inputs in `startSync`, before launching, but validate them inside the coroutine: the "nothing selected" errors need suspending string lookups and must still reach the log. Remove the pipeline's reads of live view-model state. Tests first: changing the source after Start must not affect the run. |
| 4 | Extract `ImportPipeline` | High | One phase per commit: dedupe, metadata, combine, ZIP import, history import. Move code without rewriting it. `estimateImportSpace` goes with ZIP import. Low-space deletion moves last, in its own commit. |
| 5 | Replace the six source fields with `ExportSelection` | Medium | A sealed value: nothing, a history file, a ZIP folder, or a list of ZIPs. It also owns the request counter and the file-access grants. Removes the view model's `pickHtmlFile`, `pickZipFolder`, `pickMultipleZips`, `changeImportMode` and `changeZipSourceMode`, which only tests still call. Keep `PlatformPickers.pickZipFolder`: `pickExportFolder` uses it. At least 40 test lines change. |
| 6 | Replace string statuses with types | Medium | `CombineResult.status`, `DownloadResult.status`, `extractEntry`'s result and `LibraryItem.type`. The combine type needs a reason and an explicit `metadataCarried`, because desktop reports causes the shared enum cannot. Only then can desktop share `overlayCombineResult` with the mobile runners. |

Steps 1 and 2 are worth doing even if the rest never happens. Step 4 depends on 2 and 3. Steps 5
and 6 are independent of each other.

## Tests to add

- **Step 1:** the store alone, against a `FakeFileSystem`: press order, a failed write, reconciling.
- **Step 2:** a stopped run cannot change the status of the run after it. Start works again after a
  Stop that lands before the run starts, or while its wording loads. The sidebar shows "Complete"
  after a successful run.
- **Step 3:** the source, folder and options are fixed when Start is pressed. Accepting an offer
  imports exactly the archives it listed, even if the folder has gained a ZIP since.
- **Step 4:** each phase alone, before it moves on to the next. For low-space import: a failed
  verification, a failed record and a failed delete each leave the right files behind.
- **Step 5:** every transition between selections, including a picker that answers after a run
  starts, and that access is not released while a run still needs it.

Every step also needs detekt, the full desktop suite, and the Android and iOS compiles. Step 4 also
needs a real import on each platform, because the runners use native code the desktop tests do not reach.

## Done when

- `DashboardViewModel` holds no import, metadata or network code, and is under about 500 lines.
  Restoring the last folder and clearing badges can stay; both are a few lines.
- A test can run any phase without constructing the view model.
- An `ImportRequest` that contradicts itself cannot be built.

Stop after any step that makes the code longer without making a phase easier to test.
