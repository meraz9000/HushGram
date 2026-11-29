# HushGram Vector Module (`com.pixelroot.hushgram`)

A native **Vector Framework (`libxposed` API 101/102)** port of HushGram's Morphe patches that hooks directly into **stock Meta-signed Instagram (`com.instagram.android`)** in memory — keeping Instagram's original Play Store signature untouched (no APK repackaging or re-signing).

## Architecture

- **`:extractor`** (`extractor/`): Runs HushGram's Morphe bytecode patches offline against stock Instagram's `base.apk`, records every bytecode edit, classifies hooks into:
  - **Fast `PREFIX` hooks** (run prefix in VM, then native ART `chain.proceed()`)
  - **Fast `SUFFIX` hooks** (run native ART `chain.proceed()`, including `<init>` constructors, then execute suffix)
  - **`FULL` VM hooks** (mid-method bytecode edits executed by the embedded `DalvikVm`)
  - **Native Framework hooks** (`FrameworkRuntimeHooks.kt`: replaces 387 framework call-site rewrites + resource/manifest patches natively in ART)
  - Exports the compiled binary plan to `app/src/main/assets/hushgram_plan.bin` and generates the bridged extension sources into `app/src/generated/java`.
- **`:app`** (`app/`): The Vector module APK + companion configuration app (`com.pixelroot.hushgram`):
  - `HushGramVectorModule.kt`: `XposedModule` entry point that loads `hushgram_plan.bin`, initializes `StubBridge` + `DalvikVm`, and installs all hooks once per process.
  - `FrameworkRuntimeHooks.kt`: Native ART hooks for `InstagramAppShell.onCreate`, `InstagramMainActivity.onNewIntent`, Home logo long-press (`ActionBarTitleViewSwitcher` & `MergedFeedsActionBar`), launcher shortcut pinning, `Window` screenshot/HDR flags, `NotificationManager` grouping + `MessagesLock`, `ClipboardManager`/`Intent` link sanitization, `Location` spoofing, Ad ID blocking, External Browser redirect, `Resources`/`TypedArray` Pure Black & Accent Color, and Compose `BasePrismColors`/`BasePrismColorsV2` palette patching.
  - `GalleryPickFragment.java`: Manifest-free in-process `DialogFragment` providing square Instants photo framing (`CropView`) and lossless MP4 video trimming (`VideoTrimView` + `VideoTrimmer`) without modifying Instagram's `AndroidManifest.xml`.

## Target & Active Patches (Instagram `458.0.0.0.67` / `versionCode 386405710`)

Verified live on Pixel (Android 17 / API 37, Vector 2.2 API 102): **76 active patches**, **220 hooks installed (`fw=48, prefix=67, suffix=8, full=97, skipped=0`)**, **82/82 extension stubs bridged**.

Highlights include:
- **Instants (including `feature/keep-instants-unseen`, `feature/save-instants-button`, and `09e49ecb` gallery video upload & trim)**:
  - `Save button on stories and instants` (hold instant to save, mark seen & advance; story reply-bar Save button)
  - `Keep instants unseen` (eye button overlay, seen-write/API/fetcher/close-sync guards)
  - `Add photos from the gallery to instants` (gallery photo framing + video picker + lossless MP4 trim, no seed capture required)
  - `Hide Instants`
  - `Message box buttons`
- **Downloads & Media**: `Download any story`, `Download any reel`, `Full resolution photos`, `Data saver`, `Default playback quality`, `Upload stories at full quality`, `Long press to zoom`, `Resume long videos`, `Turn off HDR brightness boosts`, `Clear the media cache`
- **Reels & Feed**: `Hide ads`, `Hide suggested posts`, `Hide Reels in the feed`, `Hide the home feed`, `Hide paid partnership Reels`, `Hide AI-labeled reels`, `Hide the Repost button`, `Hide the Explore grid`, `Hide comments`, `Hide Follow on feed posts`, `Hide Follow on stories`, `Stop Reels scrolling`, `Blur the bars around Reels`, `Start feed videos with sound`, `Stop Story auto-advance`, `Loop a story`, `Rounded post corners`, `Story ring size`
- **Privacy & Messages**: `View stories anonymously`, `Read messages without the seen receipt`, `Hide that you're typing`, `View DM photos and videos anonymously`, `View live anonymously`, `Don't report screenshots`, `Allow screenshots`, `Don't send reel watch history`, `Don't save recent searches`, `Hide your active status`, `Sanitize sharing links`, `Spoof location`, `Remove the advertising ID`, `Group Instagram's notifications`, `Stop background wake-ups`
- **UI & Misc**: `HushGram settings` (long-press the Instagram logo in the Home bar or use the app launcher shortcut), `Pure black dark mode`, `Accent color`, `Font`, `Emoji style`, `Glass tab bar`, `Open links in external browser`, `Back leaves Home`, `Stop swipe to create`, `Stop swiping between tabs`, `Ask before a call / like / refresh`, `Saved on your profile`, `Profile posts as a list`, `Hide highlights`, `Hide profile tabs`, `Hide the notes row`, `Hide the search bar in Messages`, `Hide the comment emoji row`, `Hide suggested accounts in DMs`, `Hide suggested people on profiles`, `Open comments without the keyboard`, `Remove build expired popup`, `Remove the empty space at the bottom`, `Show all recent searches`, `HushGram launch screen`

## Build & Install

### 1. Build the Vector Module APK (ready out-of-the-box for Instagram `458.0.0.0.67`)

```bash
cd vector-module
./gradlew :app:assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

Enable **HushGram Vector** in Vector Manager, scope it to `com.instagram.android`, and force-stop/relaunch Instagram. Open **HushGram Settings** by long-pressing the **Instagram logo** at the top-left of the Home screen (or via the **HushGram settings** launcher shortcut).

### 2. Re-extract hooks for another Instagram build

```bash
cd vector-module
INSTAGRAM_APK=/path/to/instagram/base.apk \
HUSHGRAM_EXT_DEX=/path/to/compiled/extension/classes.dex \
./gradlew :extractor:run
./gradlew :app:assembleRelease
```
