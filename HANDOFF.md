# HushGram handoff

Last updated: 2026-11-29  
Repository: `https://github.com/meraz9000/HushGram` (fork)  
Upstream: `https://github.com/SysAdminDoc/HushGram`  
Main branch state before this file: `09e49ecb` `feat(instants): trim gallery videos and remove capture seeds`

This document is written for the next AI agent working in this repository. Read it before changing patch anchors or the custom Instants code.

## 1. Current state

- `main` has been fast-forwarded to `feature/instagram-453` at `09e49ecb`, which contains all 126 HushGram patches and the custom Instants work.
- The feature branch `feature/instagram-453` is pushed to `origin`.
- Working tree is clean before the handoff commit.
- Target Instagram: **453.0.0.57.79**, arm64 version code **385914557**, universal APK.
- `patches-list.json` contains **126 patches**; 119 are on by default and 7 are opt-in.
- The normal patched build has **122 patches applied, 0 failed** (the 119 defaults plus Keep Instants, Save, and Gallery).
- The all-opt-in build has **126 patches applied, 0 failed**. It is a clone build: package `com.instagram.android.hush`, versionCode `2147483647`, versionName `153.0.0.57.79`. Do not use it for normal installs.
- Latest tested APK: `HushGram-tools/out/instagram-453-trim7.apk` plus the signed density split. Package `com.instagram.android`, versionCode `385914557`, versionName `453.0.0.57.79`. It was installed on the Galaxy S26 Ultra (`R3GL1005EXK`) and launches without crashes.

### Important user constraint

**Do not use adb taps or swipes to navigate Instagram.** The user tests the app manually. Use adb only to install builds and read logcat. This was explicitly requested in the conversation because automated taps opened the wrong surfaces.

## 2. What is shipped

### Core compatibility

- HushGram is merged with upstream `SysAdminDoc/HushGram` v0.0.17 (`upstream/main` at `2c080b04`).
- All upstream patches now declare Instagram 453.0.0.57.79; the old 452-only compatibility declaration is gone.
- Only the arm64-v8a ABI is declared, because the supplied APK is a universal arm64-only build.
- The merge commit is `6326ccb0`.

### Custom Instants features

1. **Keep Instants unseen**
   - Viewed instants stay in the tray until the eye marks the current one seen.
   - Tapping the instant still advances to the next instant.
   - The eye writes the current instant's seen state locally and on Instagram.
   - There is no stale seen-set bleed; ordinary viewer close does not remove viewed instants.
   - Long-press on an instant saves it, marks it seen, and advances.
   - Key code:
     - `patches/src/main/kotlin/app/morphe/patches/instagram/direct/instants/KeepInstantsUnseenPatch.kt`
     - `extensions/instagram/src/main/java/app/hushgram/extension/instagram/download/InstantsSeen.java`

2. **Save Instants**
   - Stories keep the reply-bar Save button.
   - On an instant, press-and-hold saves and marks seen; the old dedicated instant save button was removed.
   - Key code:
     - `patches/src/main/kotlin/app/morphe/patches/instagram/direct/instants/SaveInstantsPatch.kt`
     - `extensions/instagram/src/main/java/app/hushgram/extension/instagram/download/InstantsSave.java`

3. **Add photos/videos from the gallery to Instants**
   - Two floating glyphs open the system picker.
   - **Photos:** the picked image opens the square `CropView` framing screen, then is handed to Instagram's real photo capture callback.
   - **Videos:** the picked video opens a trim screen with a thumbnail timeline and draggable start/end handles, then is handed to Instagram's real video capture callback.
   - No normal Instants photo or video needs to be recorded first. Photo and video callbacks are captured when the Instants camera opens.
   - Key code:
     - `patches/src/main/kotlin/app/morphe/patches/instagram/direct/instants/GalleryInstantsPatch.kt`
     - `extensions/instagram/src/main/java/app/hushgram/extension/instagram/download/InstantsGallery.java`
     - `extensions/instagram/src/main/java/app/hushgram/extension/instagram/download/GalleryPickActivity.java`
     - `extensions/instagram/src/main/java/app/hushgram/extension/instagram/download/CropView.java`
     - `extensions/instagram/src/main/java/app/hushgram/extension/instagram/download/VideoTrimmer.java`
     - `extensions/instagram/src/main/java/app/hushgram/extension/instagram/download/VideoTrimView.java`

### Video trim behavior

- Pick a video: preview opens paused on the first frame.
- Drag either timeline handle: the kept range changes.
- Release a handle: preview seeks to the start handle and starts playing.
- Tap the video: toggle play/pause.
- The playhead is clamped to the selected range and pauses at the end.
- `VideoTrimmer` cuts without re-encoding. Start is the preceding video keyframe; end is the last sample before the requested end, so the cut is keyframe-aligned rather than frame-exact.

## 3. 453 anchor map

These are the important 453 class/method names. They are obfuscated and will change on the next Instagram update.

- Seen manager: `X.C1651506eY`
  - `A03(String)` single seen write.
  - `A04(List)` bulk seen write.
  - `A01()` persist.
  - `A02()` persist from soft state.
  - field `A05` pending seen set.
  - field `A07` seen flow.
- Viewer close: `com.instagram.quicksnap.viewer.viewmodel.QuickSnapConsumptionViewModel.A13()`
  - repository field `A0V`.
  - seen manager field `A0Z`.
  - `A16(Integer)` is the advance action.
- Repository: `QuickSnapRepository`
  - `A06(QuickSnapRepository, String)` removes one tray item.
  - the tray flow is `A0Y`.
- API:
  - `QuickSnapApi.A0D(List, Continuation)` is the bulk seen request (`IGQuickSnapUpdateSeenStateMutation`).
  - `QuickSnapApi.A07(String, Continuation)` is `media/%s/soft_delete/`; **do not block it** — it is archive delete.
- Fetcher: `QuickSnapFetcher`
  - `A02` fetch (5 params).
  - `A03(List, Continuation)` bulk seen.
  - `A06` state `AtomicReference`.
  - `A01` fetch-in-progress flag.
- Photo callback: `X.C1376380pYq`, constructor `(Context, QuickSnapCameraViewModel, QuickSnapHqStillPipeline)`.
  - callback is stored by `hookPhotoFactory`.
  - replay uses `Class.forName("X.0Uur")` and `sun.misc.Unsafe.allocateInstance` because the runtime options class has no constructor.
- Video callback: `X.0BVF`, constructor `(int, Object, Object, Object, Object)`.
  - The lambda whose constructor creates `QuickSnapCameraViewModel$onVideoRecorded$3` is the video callback.
  - `onVideoRecorded$3` calls `QuickSnapCameraViewModel.A07`, the 14-param video/file handoff.
- Gallery capture callback: 8-arg `invoke` in `X.0pYq` (`C1376380pYq`), which constructs `QuickSnapCameraViewModel$onCaptured$3`.

`KeepInstantsUnseenPatch.kt` and `GalleryInstantsPatch.kt` contain the exact matchers. Prefer adding to those over hardcoding a new class identity.

## 4. Build and test

### Environment

- macOS.
- Android SDK at `/Users/eduardomera/Library/Android/sdk`.
- `HushGram/local.properties` must contain `sdk.dir=/Users/eduardomera/Library/Android/sdk`.
- Use `--dependency-verification=off` on this Mac; the macOS aapt2 artifact fails Gradle verification.

### Build the patch bundle

```bash
cd "/Users/eduardomera/Documents/Default Project/HushGram"
./gradlew --console=plain --dependency-verification=off \
  :extensions:instagram:syncExtension \
  :patches:generatePatchesList \
  :patches:buildAndroid
```

Output: `patches/build/release/patches-0.0.17.mpp`.

### Tests

The 57.79 fixture is local and gitignored:

```text
fixtures/instagram-453.0.0.57.79-385914557.apks
```

Run with:

```bash
HUSHGRAM_FIXTURE_DIR="$PWD/fixtures" HUSHGRAM_FIXTURE_BUILDS=1 \
./gradlew --console=plain --dependency-verification=off :patches:test
```

The full `:patches:test` run takes longer than 15 minutes. The last run passed every group through `testShare`, then hit the tool timeout during `testStories`. `:patches:testStories` was rerun separately:

```bash
HUSHGRAM_FIXTURE_DIR="$PWD/fixtures" HUSHGRAM_FIXTURE_BUILDS=1 \
./gradlew --console=plain --dependency-verification=off :patches:testStories
```

It passed in 1m23s. Targeted tests also pass:

- `GalleryInstantsHookTest`
- `KeepInstantsUnseenHookTest`
- `ObfuscatedIdentityTest`
- `ProvenanceTest`
- `DefaultCatalogTest`
- `ReadmePatchNamesTest`
- `AppCompatibilitiesMatchFixturesTest`

### Patch the APK

Normal test build (three custom opt-ins):

```bash
cd "/Users/eduardomera/Documents/Default Project/HushGram-tools"
java -jar morphe-desktop-1.19.0-all.jar patch \
  -f --continue-on-error \
  -p "../HushGram/patches/build/release/patches-0.0.17.mpp" \
  -e "Add photos from the gallery to instants" \
  -e "Keep instants unseen" \
  -e "Save button on stories and instants" \
  -o "out/instagram-453-next.apk" \
  -r "out/instagram-453-next-result.json" \
  "/Users/eduardomera/Downloads/Instagram_453.0.0.57.79_APKPure_extracted/com.instagram.android.apk"
```

All seven opt-ins:

```text
Add photos from the gallery to instants
Change version code
Install next to Instagram
Keep instants unseen
Pure black dark mode
Save button on stories and instants
View DM photos and videos anonymously
```

Without `-f` the patcher should also accept 57.79 now. `-f` is only for safety on a new build.

## 5. Install

The 57.79 base declares `requiredSplitTypes="base__density"`. A plain `adb install` fails with `INSTALL_FAILED_MISSING_SPLIT`. Use the base plus the density split:

```bash
adb install-multiple -r \
  out/instagram-453-next.apk \
  out/config-xxxhdpi-hush.apk
```

The split must be signed with the same key as the patched base. The local signed split is `HushGram-tools/out/config-xxxhdpi-hush.apk`. If it is missing, sign the APKPure `config.xxxhdpi.apk` with the Morphe keystore at `HushGram-tools/morphe-data/morphe.keystore` (alias `Morphe`; use the normal local Morphe credentials). Do not commit the keystore or the split.

- Normal package: `com.instagram.android`.
- All-opt-in clone package: `com.instagram.android.hush`.
- Existing Play Store Instagram must be uninstalled (or use the coexist build) because the signatures differ.

## 6. Known issues / caveats

- `WindowLeaked` warnings from `InstantsGallery.showGlyph` when the transparent Instants activity is destroyed while the glyph popup is still attached. It is a warning, not a crash. A cleanup would dismiss the popup in the activity's `onDestroy`.
- The photo replay uses `X.0Uur` and `sun.misc.Unsafe.allocateInstance`. If an Instagram update changes that class, `ClassNotFoundException`/`NoSuchMethodException` returns and the photo handoff falls back to the original seed behavior.
- Video trimming is lossless and keyframe-aligned; the visible cut can start slightly before the requested start.
- The all-opt-in clone build has not had the same device runtime testing as the normal build.
- Play Store updates cannot be applied over a re-signed APK. Re-patch the new APK from APKMirror/APKPure.
- The private `fixtures/` directory and `HushGram-tools/out/` are gitignored; do not commit the 145 MB fixture or generated APKs.

## 7. Suggested next steps

There is no open feature request in the current task. For a new Instagram base:

1. Add the new version/code to `AppCompatibilities.instagram()`.
2. Create a local fixture and update the build-specific tests (`CloneCodeTest`, `AppCompatibilitiesMatchFixturesTest`, fixture lookups).
3. Run the hook tests first, then the full suite with the fixture.
4. Re-check the 453 anchors above; start with `findSeenManager()`, `findCaptureCallback()`, `findVideoCallback()`, and `hookPhotoFactory`.
5. Patch and install the normal build; keep the signed density split beside it.

For changes to the custom Instants features, preserve the rule that ordinary viewer close must not mark/remove viewed instants; only the eye or long-press action may mark one seen.
