# Echo Music - Project Development & Architectural Memory

> **Purpose**: This document contains a comprehensive architectural and operational summary of the enhancements, protocols, synchronization engines, and deployment workflows implemented in this repository. It serves as permanent context for future engineering sessions.

---

## 1. Repository & Fork Details

- **Upstream Repository**: [`https://github.com/EchoMusicApp/Echo-Music`](https://github.com/EchoMusicApp/Echo-Music)
- **Fork Repository (Origin)**: [`https://github.com/DeepBlue9789/Echo-Music`](https://github.com/DeepBlue9789/Echo-Music)
- **Active Working Branch**: `main`
- **Application Package ID**: `echo.music.iad1tya` (Debug suffix: `.debug`)
- **Gradle Build Tasks**:
  - Debug APK: `./gradlew assembleUniversalGmsDebug`
  - Release APK: `./gradlew assembleUniversalGmsRelease`
- **Release Output Path**: `app/build/outputs/apk/universalGms/release/app-universal-gms-release.apk`
- **In-App Updater API Endpoint**: `https://api.github.com/repos/DeepBlue9789/Echo-Music/releases/latest`
- **In-App Changelog API Endpoint**: `https://api.github.com/repos/DeepBlue9789/Echo-Music/releases`
- **In-App Commit History API Endpoint**: `https://api.github.com/repos/DeepBlue9789/Echo-Music/commits?branch=main`

---

## 2. Connected Test Devices & Deployment Environment

| Device | Model | IP / ADB Identifier | Role in Testing |
| :--- | :--- | :--- | :--- |
| **Device A (Host/Peer)** | Samsung Galaxy S23 (`SM-S911B`) | `100.99.1.23:5555` | Primary Host / P2P Peer |
| **Device B (Guest/Peer)** | Samsung Galaxy Tab S9+ (`SM-X810`) | `100.99.1.9:5555` | Secondary Guest / P2P Peer |

- **Network Environment**: Direct Tailscale mesh network / Local Wi-Fi subnet.
- **Direct Stream Install Command**:
  ```powershell
  adb connect 100.99.1.23:5555; adb connect 100.99.1.9:5555; Start-Sleep -Milliseconds 500
  adb -s 100.99.1.23:5555 install -r "app/build/outputs/apk/universalGms/debug/app-universal-gms-debug.apk"
  adb -s 100.99.1.9:5555 install -r "app/build/outputs/apk/universalGms/debug/app-universal-gms-debug.apk"
  ```

---

## 3. Listen Together Real-Time Synchronization Engine

### A. Mathematical Model & Server-Authoritative Virtual Timeline
All playback timing across connected devices strictly follows the continuous virtual timeline function:

$$\text{Position}(t) = p_{\text{ref}} + r \cdot (t - t_{\text{ref}})$$

Where:
- $t$: Synchronized network timestamp in milliseconds ($t = \text{localMonotonicTime} + \theta$).
- $\theta$: Calculated network clock offset relative to the host/server.
- $t_{\text{ref}}$: Synchronized network timestamp when the last state transition occurred.
- $p_{\text{ref}}$: Audio track position in seconds at timestamp $t_{\text{ref}}$.
- $r$: Playback rate ($0.0$ when paused or buffering, $1.0$ during active playback).

### B. Two-Phase Scheduled Play (`PLAY_SCHEDULED`)
- **Phase 1 (Preparation)**: The server calculates an execution target $t_{\text{exec}} = \text{now} + 300\text{ms}$ and dispatches `PLAY_SCHEDULED(executeAt, startPosition)`.
- **Phase 2 (Execution)**: Connected peers schedule execution at local monotonic timestamp:
  $$t_{\text{local}} = t_{\text{exec}} - \theta$$
- **Decoder Flush Prevention on Resume**:
  - In `handlePlayScheduled`, if the player's current position is already within $2500\text{ms}$ of `startPosition`, `player.seekTo()` is skipped.
  - Calling `seekTo` on ExoPlayer flushes the audio sink and network buffers, causing an audible 1-second stutter. Skipping redundant seeks ensures instant, stutter-free playback resumption.
- **Authoritative Command Handlers**:
  - In `handlePlaybackSync`, raw `PLAY` and `PAUSE` actions are ignored and delegated exclusively to authoritative `PLAY_SCHEDULED` and `PAUSE_COMMAND` events to prevent dual seek storms.

### C. Cooperative Multi-Device Buffer Barrier (`P2PWebSocketServer.kt`)
- **Track Transition Barrier**:
  - When a track changes, all devices load media into ExoPlayer without playing and dispatch `BUFFER_READY(trackId)`.
  - The server holds playback in `BUFFER_WAIT` until all connected peers report ready.
  - Once the barrier is met, the server broadcasts `BUFFER_COMPLETE` followed by `PLAY_SCHEDULED`, guaranteeing millisecond-synchronized simultaneous start.
- **Mid-Song Buffer Protection**:
  - If a device hits network congestion and enters `Player.STATE_BUFFERING`, it dispatches `BUFFER_WAIT(trackId)`. Connected peers automatically pause until buffering resolves (with a 7-second fallback safety timer).

### D. Dynamic Soft Slew with Pitch Preservation (`SyncController`)
Instead of hard seeking which causes audible audio cutouts, follower devices use Sonic audio processor pitch-preserved rate slewing:
- **Deadband ($|\Delta_{\text{drift}}| \le 35\text{ms}$)**: Speed resets to $1.0\times$.
- **Tier 1 ($35\text{ms} < |\Delta| \le 500\text{ms}$)**: Gentle slew ($0.96\times$ if ahead, $1.04\times$ if behind).
- **Tier 2 ($500\text{ms} < |\Delta| \le 3000\text{ms}$)**: Dynamic slew ($0.90\times$ if ahead, $1.10\times$ if behind).
- **Tier 3 ($|\Delta| > 3000\text{ms}$)**: Sustained hard seek triggered only after 6 consecutive ticks (1.5s) with a 5-second cooldown and 2.5-second post-seek stabilization period.
- **Resume Grace Period (3000ms)**: Drift correction is paused for 3 seconds immediately after resume to let ExoPlayer pipelines reach steady state without premature hard seeks.
- **Host Role Assignment**: Loopback connections on the host are designated as `RoomRole.HOST` (the master timeline source) so the host is never slewed or sought.

---

## 4. Floating Circular Chat Bubble & Overlay Service

### A. Unified Edge Coordinate Anchoring (`Gravity.START`, Constant Containers & Zero-Movement Previews)
- **Problem**: Previously, incoming message previews and play/pause audio halo toggles caused the floating bubble icon to jump or jitter because:
  1. `CircularFloatingBubble` altered its layout dimensions from 72dp to 92dp when playback started/paused.
  2. WindowManager was flipping between `Gravity.START` and `Gravity.END`, causing coordinate jumps and out-of-bounds positioning.
  3. Overlay window was resizing continuously on every frame of Compose's speech callout animation, leading to SurfaceFlinger/IPC frame lag.
- **Solution**:
  - **Strict Constant Container Size**: `CircularFloatingBubble` uses a fixed `bubbleContainerSize = bubbleDiameter + 16.dp` with centered alignment. The audio halo breathes purely via `graphicsLayer` without altering layout dimensions, guaranteeing 0.0px movement on play/pause.
  - **Permanent Consistent Gravity (`Gravity.TOP or Gravity.START`)**: Eliminated gravity flipping entirely. `params.x` and `params.y` represent absolute screen coordinates, preventing gesture delta jumps.
  - **Stable Callout Bounds**: On incoming message previews, the window bounds are updated once: expanding to `savedBubbleX - calloutSpacePx` on the right side while pinning the bubble at `Alignment.CenterEnd`. The bubble remains 100% stationary (`x = savedBubbleX`).
  - **Bounded Repositioning Drag**: Replaced `OvershootInterpolator` with `DecelerateInterpolator(1.6f)` and enforced strict clamping (`leftDockX` to `rightDockX`, `minY` to `maxY`) on every tick. Drag gestures dismiss callouts instantly, ensuring only the compact circular bubble is moved.
- **In-App Compose Coordinate Locking**:
  - In `FloatingChatBubble.kt`, using `Modifier.layout`:
    ```kotlin
    val x = if (isOnRightSide) {
        (clampedX - (placeable.width - bubbleContainerSize.toPx())).roundToInt()
    } else {
        clampedX.roundToInt()
    }
    placeable.place(x, clampedY.roundToInt())
    ```
  - Mathematically guarantees that `CircularFloatingBubble` remains pinned at `clampedX` on every animation frame regardless of callout balloon size.

### B. Hardware-Accelerated Cross-Window Background Blur & Frosted Glass Backdrop
- Uses `FLAG_HARDWARE_ACCELERATED`, Android 12+ `FLAG_BLUR_BEHIND` (`blurBehindRadius`), and `FLAG_DIM_BEHIND` (`dimAmount = 0.32f`) in `ListenTogetherOverlayService.kt`.
- OEM Compatibility: Removed fragile `isCrossWindowBlurEnabled` check (which returned false on some Samsung One UI devices despite hardware blur support) and clamped blur radius up to 150px.
- Internal In-App Frosted Glass: Layered `AsyncImage` album backdrop with `.blur(chatBlurIntensity.dp).alpha(0.38f)` to provide genuine frosted glass optics in both overlay and in-app modes.
- Custom appearance controls in `ListenTogetherSettings.kt`:
  - **Glass Blur Intensity** (`0 dp` to `30 dp`)
  - **Tint Opacity** (`10%` to `85%`)
  - **Font Size** (Small 88%, Medium 100%, Large 115%)
  - **Font Weight** (Normal, Medium, Bold)
  - **Bubble Audio Glow & Shimmer** (Toggle: Breathing radial halo and rotating conic specular border)
  - **Swipe Down to Dismiss Chat** (Toggle: Interactive drag-to-dismiss gesture on the chat window)

### C. Fluid Bubble Physics & Dynamic Micro-Animations
- **Velocity-Aware Drag Tilt**: Floating bubble tilts up to $\pm 18^\circ$ based on horizontal velocity and springs back to $0^\circ$ on release.
- **Edge Collision Squash & Stretch**: An edge collision triggers a spring deformation ($0.84\times$ horizontal, $1.15\times$ vertical) before settling.
- **Continuous Sweeping Conic Border Shimmer**: Infinite transition rotates a multi-color specular border gradient around the circular bubble perimeter.
- **Breathing Audio Halo**: When audio is playing, a radial gradient halo expands and contracts ($1.0\times$ to $1.25\times$) with sinusoidal alpha pulses.
- **Magnetic Snapping to Dismiss Target**: As the bubble nears the bottom-center dismiss zone (< 130dp), magnetic pull pulls it toward the center with scaling feedback ($1.0\times \to 1.35\times$) and haptic vibration.
- **Speech Bubble Callout Timer & Gestures**: Specular glass border, hairline countdown progress timer (3s auto-dismiss), and sideways swipe-to-dismiss gesture.

### D. Compact Chat Window & In-Chat Interactions
- **Ultra-Compact Glass Header**: Height reduced from ~80dp to ~42dp. Features an iOS-style centered pill drag handle, live session status badge, and circular mini action buttons (Settings, Disconnect, Close).
- **Interactive Drag-to-Dismiss**: Dragging down on the header (> 95dp) collapses/dismisses the modal with scale/alpha interpolation.
- **Tapback Floating Emoji Bursts**: Tapping emojis in the reaction bar spawns upward-floating, fading emoji particles over the chat history.
- **Hold-to-Search Radial Progress Arc**: Pressing the send button when the input is empty triggers a 450ms radial progress ring around the button before activating the in-chat YouTube song search sheet.
- **Embedded Mini-Player Enhancements**: Glowing hairline playback progress bar across the top edge and horizontal swipe gestures to skip next/previous tracks.
- **Adaptive Message Corner Radii**: Grouped message bubbles automatically adapt their corner radii depending on adjacent messages from the same sender.
- **Tactile Swipe-to-Quote Detent**: Swiping left on messages provides a context click haptic vibration at the trigger threshold.

---

## 5. Automated Upstream Sync & Release CI/CD Pipeline

To ensure the fork remains perpetually up to date with official Echo Music releases while preserving Listen Together enhancements:

### A. Automatic Upstream Sync (`.github/workflows/sync-upstream.yml`)
- Runs every 6 hours via cron and supports manual trigger (`workflow_dispatch`).
- Fetches `https://github.com/EchoMusicApp/Echo-Music.git` (`upstream/main`) with `--no-tags` to prevent git tag clobbering collisions (e.g. conflicting tag SHAs between upstream and fork).
- Compares commit counts and latest release tags via authenticated GitHub API (`gh api` / GitHub Token).
- If upstream has changes:
  1. Merges `upstream/main` into `origin/main` automatically.
  2. In case of merge conflicts, favors fork Listen Together features (`git checkout --ours .`).
  3. **Workflow Rejection Prevention (`git rm -rf --cached .github/workflows/`)**:
     - *Issue*: When upstream added a new workflow (`.github/workflows/contributors.yml`), standard `git checkout HEAD -- .github/workflows/` failed to remove newly introduced, staged files not present in HEAD. Pushing this commit caused GitHub to reject the push (`refusing to allow a GitHub App to create or update workflow without workflows permission`).
     - *Fix*: Added `git rm -rf --cached .github/workflows/`, followed by `git checkout HEAD -- .github/workflows/` and `git clean -fd .github/workflows/`. This guarantees `.github/workflows/` remains 100% byte-for-byte identical to fork `HEAD`, so `GITHUB_TOKEN` never modifies workflows and pushes succeed without permission errors.
  4. Pushes updated `main` to `origin`.
  5. Generates a new release tag `v<version>` (matching or exceeding upstream) and pushes the tag to trigger the release builder.

### B. Automated Release Publisher (`.github/workflows/build-release.yml`)
- Triggered automatically on tag push (`v*`) or manual dispatch or via `workflow_call` from `sync-upstream.yml`.
- Dynamically provisions a release signing keystore if repository secrets are omitted, ensuring CI release builds never fail due to missing certificates.
- Environment-agnostic Gradle toolchain: removed hardcoded Windows JVM paths from `gradle.properties` to ensure smooth Linux GitHub Actions builds while honoring `$JAVA_HOME`.
- Compiles the production Universal GMS APK using `./gradlew assembleUniversalGmsRelease`.
- Generates `changelog.json` containing structured changelog entries.
- Publishes a new GitHub Release on `DeepBlue9789/Echo-Music` with assets:
  - `app-universal-gms-release.apk`
  - `EchoMusic-<TAG>-universal.apk`
  - `changelog.json`

### C. In-App Update Compatibility (`echomusicupdater.kt`)
- `echomusicupdater.kt` points directly to:
  `https://api.github.com/repos/DeepBlue9789/Echo-Music/releases/latest`
- Reads `versionName` vs `tag_name`, downloads `changelog.json`, and matches non-debug `.apk` assets.
- When GitHub Actions publishes a new release, installed apps immediately prompt users with the new update dialog and one-tap download.

### D. Permanent Release Keystore & Certificate Lineage
- **Problem**: Previously, CI builds without repository secrets dynamically executed `keytool -genkey`, producing an ephemeral RSA key pair on every runner. Because Android strictly enforces cryptographic signature matching for package updates, users updating via in-app updater encountered `INSTALL_FAILED_UPDATE_INCOMPATIBLE` (signature mismatch).
- **Permanent Keystore Resolution**:
  - Generated a dedicated 10,000-day RSA 2048 signing certificate:
    - **Alias**: `echorelease`
    - **Password**: `echopassword`
    - **Owner / Issuer**: `CN=Echo Music, OU=Mobile, O=Echo Music, L=Unknown, ST=Unknown, C=US`
    - **SHA-256 Digest**: `19:F0:02:FC:F2:4F:CA:D2:08:0B:80:46:33:EE:91:B3:69:66:9D:6E:05:97:E7:C5:87:80:5B:0A:11:89:4D:8A`
    - **Validity**: Until January 20, 2054.
  - Uploaded base64-encoded keystore to GitHub Repository Secrets as `KEYSTORE_BASE64` with `KEY_ALIAS`, `KEY_PASSWORD`, and `STORE_PASSWORD` in `DeepBlue9789/Echo-Music`.
  - Local path: `app/keystore/release.keystore` (kept in local workspace and ignored by git).
  - Both CI (`.github/workflows/build-release.yml`) and local Gradle builds (`app/build.gradle.kts`) now deterministically bind to this identical key pair, ensuring zero signature mismatches across all future in-app updates.

---

## 6. Quick Reference for Key Files

| Component / Feature | File Path |
| :--- | :--- |
| **Playback Sync & Virtual Timeline** | `app/src/main/kotlin/com/music/echo/listentogether/ListenTogetherManager.kt` |
| **P2P WebSocket Server & Barrier Protocol** | `app/src/main/kotlin/com/music/echo/p2p/P2PWebSocketServer.kt` |
| **P2P Client & Time Mapping** | `app/src/main/kotlin/com/music/echo/listentogether/ListenTogetherClient.kt` |
| **P2P Partner Discovery & Lifecycle** | `app/src/main/kotlin/com/music/echo/p2p/P2PPartnerManager.kt` |
| **Floating Chat Bubble UI & Layout** | `app/src/main/kotlin/com/music/echo/ui/component/FloatingChatBubble.kt` |
| **System Overlay Window Service** | `app/src/main/kotlin/com/music/echo/listentogether/ListenTogetherOverlayService.kt` |
| **In-App Update Checker** | `app/src/main/kotlin/com/music/echo/echomusic/updater/echomusicupdater.kt` |
| **Appearance & Integrations Settings** | `app/src/main/kotlin/com/music/echo/ui/screens/settings/integrations/ListenTogetherSettings.kt` |
| **Upstream Sync Workflow** | `.github/workflows/sync-upstream.yml` |
| **Release Build Workflow** | `.github/workflows/build-release.yml` |
| **Gradle Properties & Toolchain Paths** | `gradle.properties` |
| **Lint Rules & ExtraTranslation Ignored** | `app/lint.xml` |
| **JioSaavn Module & Stream Resolver** | `jiosaavn/src/main/kotlin/com/music/jiosaavn/JioSaavnAudioResolver.kt` |
| **JioSaavn DES Decryptor & 320k Upgrader** | `jiosaavn/src/main/kotlin/com/music/jiosaavn/crypto/JioSaavnDecryptor.kt` |

---

## 7. Seek & Track Transition Synchronization Hardening

### A. Seek Command Authority & Ping-Pong Elimination
- **Exclusive Authority**: Raw `PlaybackActions.SEEK` in `handlePlaybackSync` is ignored. Seeks are processed exclusively and authoritatively through `SEEK_COMMAND`.
- **Symmetric Host/Guest Execution**: Removed `if (isHost) return` in `handleSeekCommand`. Both Host and Guest honor incoming seek commands.
- **Local-Echo Suppression**: If `abs(player.currentPosition - targetMs) < 800L`, the device that initiated the seek locally skips redundant `player.seekTo(targetMs)` calls, eliminating ExoPlayer audio decoder flushes.
- **Seek Grace Period**: `resumeGracePeriodUntil = SystemClock.elapsedRealtime() + 3500L` is set on every seek to prevent the 250ms drift evaluator from misinterpreting decoder buffering as drift.

### B. Track Transition Loop & Buffer Barrier Fix
- **Track ID Normalization**: Added `normalizeTrackId(id)` (`id.substringAfterLast("/")`) across all event handlers, preventing false mismatches between prefix-formatted ExoPlayer media IDs and clean track IDs.
- **Position Preservation in Barrier Release**: `releaseBufferBarrier` in `P2PWebSocketServer.kt` preserves `virtualTimelineRefPos` (`resumePosSec = virtualTimelineRefPos.coerceAtLeast(0.0)`) instead of hardcoding `0.0`.
- **Single-Shot Barrier Guard**: `if (currentBufferingTrackId == null) return` prevents repeated barrier firing loops on track changes.
- **Immediate Playback on Pending BufferComplete**: If a device finishes preparing a track and finds `bufferCompleteReceivedForTrack` already set, it plays immediately without pausing.
- **Transient Buffering Suppression**: `onPlaybackStateChanged` suppresses `BUFFER_WAIT` if `now < resumeGracePeriodUntil`, preventing normal seek or track preparation buffering from triggering unnecessary room stalls.

### C. Track Transition Position Reset & Double Skip Prevention
- **Virtual Timeline Zeroing on CHANGE_TRACK**: When a track transitions (`PlaybackActions.CHANGE_TRACK`), both `P2PWebSocketServer.kt` and `ListenTogetherManager.kt` explicitly reset `virtualTimelineRefPos = 0.0`, `virtualTimelineRate = 0.0`, and `timelineRefPosSec = 0.0`.
- **Elimination of Song Cascading Skips**: Previously, `virtualTimelineRefPos` retained the old track's ending position (e.g. `271.019s`). When the next track loaded, `releaseBufferBarrier` scheduled playback at `271.019s`. If the new track's duration was under 271s, ExoPlayer immediately reached `STATE_ENDED` and auto-skipped to the next track (causing 2 songs to skip instantly and guests to freeze in paused state). Zeroing the timeline on every track change ensures new songs start cleanly from 0.000s.
- **Volatile Thread Visibility**: Marked `resumeGracePeriodUntil` as `@Volatile` and set `isApplyingRemoteState = true` / `isSyncing = true` immediately before coroutine dispatch so `onPlaybackStateChanged` on the Main Looper never sends false `BUFFER_WAIT` messages during seeks.

### D. Elimination of Mid-Song Buffer Locks & Periodic Restart Loops
- **Elimination of Mid-Song BUFFER_WAIT**: During active playback, transient ExoPlayer audio buffering (100–200ms) is now handled natively by ExoPlayer and smoothed by the Virtual Timeline's dynamic pitch-preserving soft slew engine. Mid-song `BUFFER_WAIT` emissions have been eliminated, ensuring transient buffers never pause the room or trigger room-wide re-syncs.
- **State Cleanup on STATE_READY**: In `onPlaybackStateChanged`, `bufferingTrackId = null` and `isWaitingForPeersBuffer = false` are now explicitly reset upon reaching `Player.STATE_READY`, preventing repeated emissions of `buffer_ready`.
- **Playback Interrupt Guard on BUFFER_READY_EVENT**: In `P2PWebSocketServer.kt`, `BUFFER_READY_EVENT` is ignored if `virtualTimelineRate > 0.0` (room is already actively playing), eliminating the periodic 7-second jump-to-0 restart loop.

### E. Seamless Gapless Auto-Transitions Between Songs
- **Non-Pausing Host Auto-Transition**: In `onMediaItemTransition`, checked `reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO`. When the current song naturally finishes, both devices already have the next track pre-buffered in ExoPlayer's playlist queue. The host **never calls `player.pause()`** on natural auto-transitions. Both devices continue playing seamlessly and gaplessly.
- **Guest In-Queue Detection & Skip Prevention**: When `PlaybackActions.CHANGE_TRACK` arrives at the guest, the guest checks if its local ExoPlayer has already naturally transitioned to that track (`normalizeTrackId(player.currentMediaItem?.mediaId) == normalizeTrackId(track.id)` and `player.isPlaying`). If so, the guest **skips `applyPlaybackState` and skips `seekTo(0)`**, preventing the 2–3 second delayed reversion to 0:00. The timeline smoothly tracks playback with `rate = 1.0`.
- **Manual Jumps Preserved**: If a user clicks a new track manually (`MEDIA_ITEM_TRANSITION_REASON_SEEK` or playlist click), the cooperative buffer barrier engages normally to ensure both peers prepare the new track before playing. Natural auto-transitions run 100% gapless without stopping.

### F. Elimination of Late Buffer_Ready & Spurious BUFFER_WAIT Freezes
- **Server Guard Against Late buffer_ready**: In `P2PWebSocketServer.kt`, `handleBufferReady` immediately returns if `currentBufferingTrackId == null || virtualTimelineRate > 0.0`. Once playback has been scheduled/started, late `buffer_ready` packets cannot initiate a false buffer barrier or broadcast `BUFFER_WAIT`.
- **Active Playback Spurious BufferWait Rejection**: In `ListenTogetherManager.kt`, `ListenTogetherEvent.BufferWait` checks if `connection.player.isPlaying && timelineRate > 0.0`. If music is actively playing, spurious `BUFFER_WAIT` events are ignored and **never call `connection.pause()`**, preventing the 7-second room freeze.
- **Robust Auto-Transition Track ID Normalization**: In `onMediaItemTransition`, both `mediaItem.mediaId` and `currentMetadata?.id` are normalized via `normalizeTrackId`, ensuring prefix-formatted IDs (e.g. `album_xxx/CTQvEx3ajJA`) never block transition handling.
- **Guest Auto-Transition Identity Check**: In `PlaybackActions.CHANGE_TRACK`, guest checks `normalizeTrackId(player.currentMediaItem?.mediaId) == normalizeTrackId(track.id)`. If matched, the guest skips `applyPlaybackState`, never seeks to 0:00, never pauses, and continues playing gaplessly.

### G. Reconnect State Recovery & Position Preservation on Disconnect
- **Accurate Position on Peer Disconnect**: In `P2PWebSocketServer.kt` `onClose`, when pausing playback on peer leave, the server calculates real elapsed position from `virtualTimelineRefPos + (now - refTime) / 1000.0` instead of using the stale un-updated `_roomState.value.position` (which was 0L). The exact millisecond position is preserved for when the peer reconnects.
- **Fresh SeqId Reset on JoinApproved**: In `ListenTogetherManager.kt` `JoinApproved`, `lastAppliedSeqId` is reset to `-1`. In `handleSessionSnapshot`, `lastAppliedSeqId >= 0 && payload.seqId < lastAppliedSeqId` ensures that newly joined/reconnected peers never discard the initial `SESSION_SNAPSHOT` due to stale sequence numbers from prior sessions.
- **Normalized Track Comparison on Reconnect Snapshot**: In `handleSessionSnapshot`, `normalizeTrackId` is applied to both `player.currentMediaItem?.mediaId` and `payload.trackId ?: payload.trackInfo?.id` so track differences are accurately detected and loaded on reconnect.

### H. Instant Initial Track Synchronization & P2P Reconnection
- **Server Pre-Seeding on Host Launch**: In `P2PWebSocketServer.kt`, `seedInitialState(track, isPlaying, positionMs, queue)` populates `_roomState` and the virtual timeline immediately upon hosting. When a partner connects, the server delivers an accurate `SESSION_SNAPSHOT` on message 1, syncing the song, queue, and live playback timestamp instantly.
- **Protection Against Track Resets on Peer Join**: In `ListenTogetherManager.kt` `UserJoined`, host checks `roomState.value?.currentTrack == null` before sending `sendTrackChangeInternal`. If the host is already playing, it never triggers a room-wide `CHANGE_TRACK` reset to 0:00.
- **P2P Auto-Reconnection Unlocked**: In `ListenTogetherClient.kt`, removed early return blocks that previously aborted reconnect loops for P2P sessions. Reconnections now correctly re-invoke `connectDirect(directTargetUrl, username)`. In `P2PPartnerManager.kt`, `startAutoReconnectGuardian` checks for both `ERROR` and `DISCONNECTED` states.
- **Cloud Fallback Isolation & Protobuf Guard**: Guarded `sendClockSyncRequest` against protobuf mode and ensured `storedRoomCode == "P2P-MESH"` never sends cloud `RECONNECT` requests to the public server.

### I. Room State Reset, Reconnect Unblocking & Background Auto-Discovery
- **Elimination of Self-Room Connection**: In `P2PPeerDiscovery.kt`, tracked local `currentDeviceName` and filtered out all local device IP addresses (loopback, LAN, Tailscale) and matching device name during mDNS resolution and peer caching. In `P2PPartnerManager.kt` and `P2PPartnerSection.kt`, prevented blank default to `127.0.0.1` and added self IP checking on connect.
- **Fresh Standby Room Instance on Disconnect**: In `P2PWebSocketServer.kt`, added `resetRoomState()` which clears `peerSessions`, `bufferedUserIds`, resets timeline ($t_{\text{ref}} = \text{now}, p_{\text{ref}} = 0.0, r = 0.0$), sequence numbers, and restores `_roomState` to an empty standby state when all peers exit or a new session is hosted. Removed synthetic `"host-local"` user injection that caused `hostId` desynchronization. Added explicit handling for `MessageTypes.LEAVE_ROOM`.
- **Host Client Reconnection Unblocked**: In `P2PPartnerManager.kt`, cleared `isIntentionalDisconnect` when peers join so the host's client can always reconnect to its local server after previous manual disconnects.
- **Guest Exit from Trapped In-Room UI**: In `ListenTogetherClient.kt`, skipped persisting ephemeral `P2P-MESH` sessions to DataStore. On P2P reconnection timeout/failure, cleared `_roomState.value = null` and reset role to `NONE`, allowing the guest to cleanly return to the connection UI.
- **Client & Player Cleanup**: In `ListenTogetherManager.kt`, `cleanup()` resets virtual timeline reference parameters and restores playback slew speed to 1.0x. `leaveRoom()` sends `LEAVE_ROOM` prior to WebSocket closure.
- **Background Auto-Discovery Without Entering Menu**: In `P2PPartnerManager.kt`, added `observeAutoDiscoverable()` which listens directly to `ListenTogetherAutoDiscoverableKey` in DataStore. As long as the toggle is enabled, local P2P server and mDNS broadcasting/discovery are active whenever the app is running, without needing to navigate into the Listen Together screen.

### J. Comprehensive Subsystem Hardening & Lifecycle Resiliency (v1.2.5)
- **GZIP vs Protobuf Format Detection**: In `MessageCodec.kt`, fixed `detectMessageFormat` to inspect for GZIP magic header bytes (`0x1F`, `0x8B`) before checking for `{`. Prevented false conversion to `PROTOBUF` on compressed JSON. Added automatic try/catch JSON fallback in `encode()` and `decodePayload()` for all virtual timeline commands.
- **Public Relay Seeking & Position-Aligned Play/Pause**: Restored seek handling in `handlePlaybackSync` for standard WebSocket relays (`PlaybackActions.SEEK`). Updated `PLAY` and `PAUSE` to align playback position if diverged past tolerance and refresh timeline reference parameters ($t_{\text{ref}}, p_{\text{ref}}, r$) so continuous drift evaluation stays active on non-P2P servers.
- **Seamless Non-Pausing Auto-Transitions**: In `ListenTogetherManager.kt`, prevented host and peers from pausing into an artificial 4.5s buffer barrier on natural track transitions (`reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO`), preserving gapless queue playback.
- **Universal Auto-Reconnect on Network Restored**: In `ListenTogetherClient.kt`, enabled network restoration reconnect for both public cloud rooms (`connect()`) and P2P sessions (`connectDirect()`), resolving the mobile/Wi-Fi handover disconnect bug.
- **P2P Force Reconnect Routing**: Updated `forceReconnect()` to correctly call `connectDirect()` when `directTargetUrl != null`.
- **Active Session Expiration Prevention**: Touched `ListenTogetherSessionTimestampKey` periodically during ping heartbeats so sessions $>10\text{ minutes}$ are not purged from DataStore on app recreate.
- **Eliminated Dual-Broadcasting Conflict in P2P**: In `P2PWebSocketServer.kt`, suppressed redundant immediate `SYNC_PLAYBACK` messages when `PLAY_SCHEDULED`, `PAUSE_COMMAND`, or `SEEK_COMMAND` are broadcast, preserving the 250ms NTP execution barrier.
- **Non-Destructive SYNC_QUEUE Updates**: Used `C.TIME_UNSET` when updating queue items without altering current playing track index to eliminate ExoPlayer audio pipeline flushes.
 
---

## 8. JioSaavn 320kbps High Fidelity Audio Architecture
 
### A. Module Isolation & Upstream Merge Safety
- **Standalone Module (`:jiosaavn`)**: Implemented as an independent Gradle library module under `jiosaavn/` with zero file overlap with upstream `EchoMusicApp/Echo-Music`. Automated upstream merges via `.github/workflows/sync-upstream.yml` will never encounter conflicts inside this module.
- **Ktor OkHttp Engine with Content-Type Resilience**: Uses Ktor client with OkHttp engine and Kotlinx Serialization. JioSaavn's `api.php` returns `Content-Type: text/html; charset=UTF-8` instead of `application/json`; the client uses `.bodyAsText()` followed by manual `jsonConfig.decodeFromString(...)` to prevent `NoTransformationFoundException`.
- **Nested `more_info` Serialization**: JioSaavn response payloads place `encrypted_media_url`, `duration`, and `artistMap` inside a nested `more_info` object for certain query types. The data model (`JioSaavnSongRaw`) transparently resolves `effectiveEncryptedMediaUrl`, `effectiveTitle`, `effectiveArtists`, and fallback duration calculations.
 
### B. DES Decryption & 320kbps URL Elevation
- **Cipher**: Uses DES in ECB mode with PKCS5Padding and cipher key `38346591`. Decrypts Base64-encoded `encrypted_media_url` returned by JioSaavn search API.
- **Quality Elevation**: Upgrades the returned `_96.mp4` / `_160.mp4` bitrate token to `_320.mp4` (or `.m4a`), resolving direct Akamai/Azure CDN URLs delivering 320 kbps AAC streams.
 
### C. Resilient Edge DNS Resolution (`JioSaavnDns.kt`)
- **Root Cause of Fallback to Opus**: On devices with active VPNs (e.g. Tailscale) or private DNS, Android's system resolver (`Dns.SYSTEM`) often throws `UnknownHostException` (`EAI_NODATA`) when resolving `www.jiosaavn.com` or `aac.saavncdn.com`.
- **Three-Tier Fallback Mechanism**:
  1. **System DNS**: First attempts standard `Dns.SYSTEM.lookup(hostname)`.
  2. **Instant Akamai Edge IPs (< 1ms)**: If system DNS fails, immediately maps `www.jiosaavn.com` and `aac.saavncdn.com` to verified Anycast edge IPs (`184.84.167.8`, `184.84.167.25`, `23.199.67.104`, `23.57.75.35`, etc.), bypassing broken local DNS with zero latency.
  3. **DNS-over-HTTPS (DoH)**: Secondary fallback querying Cloudflare (`1.1.1.1`) and Google (`8.8.8.8`) via direct IP literals without recursive DNS dependencies.
- **Player & Downloader Integration**: Integrated into `MusicService.kt` and `DownloadUtil.kt` upstream `OkHttpDataSource` so streaming and downloading audio from `https://aac.saavncdn.com/` never encounter DNS connection blocks.

### D. Multi-Tiered Duration & International Unicode Matching (`JioSaavnAudioResolver.kt`)
- **Unicode Script Preservation**: Title normalization uses regex `[^\p{L}\p{N}\s]` instead of `[^a-z0-9]`, preserving all international alphabets (Tamil, Telugu, Hindi, Malayalam, Punjabi, Japanese, Cyrillic, accented Latin, etc.).
- **Multi-Tier Duration Matching**: Checks strict duration compatibility ($\le 4\text{s}$) first, then relaxes up to $10\text{s}$ tolerance to accommodate YouTube Music silence paddings and intro/outro cuts without picking incorrect remixes.
- **Queue Stream Preloading**: `MusicService.kt`'s `preloadUpcomingItems()` resolves upcoming queue items via JioSaavn ahead of time, ensuring gapless transitions into 320 kbps AAC streams.
- **Transparent YouTube Opus Fallback**: If a song is absent from JioSaavn or network requests fail, playback falls back instantly to YouTube Opus (~160 kbps) with zero user-facing errors or interruptions.
- **UI Quality Display**: When JioSaavn plays, the player codec badge displays `AAC • 320 kbps`; on YouTube fallback, it displays `OPUS • 160 kbps`.

---

## 9. Production Release Signing & Device Deployment Verification

### A. Permanent Release Signing Keystore
- **Keystore Location**: `app/keystore/release.keystore` (and GitHub Repository Secret `KEYSTORE_BASE64`).
- **Certificate Alias**: `echorelease` | **Password**: `echopassword`
- **Certificate Fingerprint (SHA-256)**:
  `19:F0:02:FC:F2:4F:CA:D2:08:0B:80:46:33:EE:91:B3:69:66:9D:6E:05:97:E7:C5:87:80:5B:0A:11:89:4D:8A`
- **Validity**: 10,000 days (until January 20, 2054).
- Both local `./gradlew assembleUniversalGmsRelease` and CI release builds automatically bind to this identical key, ensuring permanent certificate continuity and preventing `INSTALL_FAILED_UPDATE_INCOMPATIBLE` during in-app updates.

### B. Device Deployment Status
- **Installed Package**: `echo.music.iad1tya` (Production Release Build with official signature).
- **Uninstalled Package**: `echo.music.iad1tya.debug` (Developer builds completely removed from both devices).
- **Device A (Phone `100.99.1.23:5555`)**: Release build installed, verified playing JioSaavn 320 kbps AAC (`c2.android.aac.decoder` allocated, 0ms fallback DNS).
- **Device B (Tablet `100.99.1.9:5555`)**: Release build installed with identical cryptographic signature.

### C. CI/CD Release Automation
- **GitHub Actions (`build-release.yml`)**: Configured with `make_latest: "true"` on `softprops/action-gh-release@v2` so every new release tag published to `DeepBlue9789/Echo-Music` automatically receives the "Latest" badge on GitHub.
- **In-App Updater Endpoint**: Verified pointing to `https://api.github.com/repos/DeepBlue9789/Echo-Music/releases/latest`, ensuring all installed devices detect new releases automatically.

---

## 10. Upstream PR #305 Lyrics Rendering Regression & Fix

### A. Root Cause Analysis
- **Regression Commit**: `b56d2b31fb5aac4d2e4f18d51185a2129c6b884d` (*"feat(player): add inline synced lyrics view to player screen (#305)"*).
- **Bug Mechanism**: The author introduced `PlayerSyncedLyricsView.kt` for displaying single active lyric lines on the player screen and intended to omit translations/romanizations from only the inline player widget. However, in `Lyrics.kt` (the full-screen lyrics screen), the author mistakenly hardcoded:
  - `showRomanized = false` in `echomusicLyricsLine` and `MetroLyricsLine`
  - `if (false)` around translated text in word/syllable sync mode (`APPLE_V2`)
  - `showTranslated = false` in `LyricsLineV2`
  - `if (false)` around romanized subtext in standard text rendering
  - `if (false && ...)` around translated text in classic/standard animation styles
- **Result**: AI translation requests succeeded in `LyricsTranslationHelper.kt` and were persisted in Room DB, but were never rendered on the screen due to the hardcoded `false` conditions.

### B. Resolution
- Restored `showRomanizedLyrics` (checking `currentSong?.romanizeLyrics` across all language preferences: Japanese, Korean, Russian, Ukrainian, Serbian, Bulgarian, Belarusian, Kyrgyz, Macedonian, Chinese, Hindi, Punjabi).
- Restored `hasActiveTranslations` rendering across all lyrics animation styles (`ECHOMUSIC`, `METRO_LYRICS`, `LYRICS_V2`, `APPLE_V2`, classic/fallback).

---

## 11. Listen Together UI Polishing, Dynamic Theme Sync & Release v1.2.4 Update

### A. Chat Window Layout Alignment & Mini-Player Placement
- **Layout Bug**: The horizontal input `Row` in `FloatingChatBubble.kt` previously failed to close prior to inserting `MiniPlayer`, crowding the send button and embedded mini-player onto the same row and squashing the message text field.
- **Resolution**: Closed the horizontal `Row` directly after the send button container. Placed the embedded `MiniPlayer` vertically beneath the input bar inside the modal's parent `Column`. The message list retains `.weight(1f)`, the input bar spans full width, and the mini-player sits cleanly at the bottom.

### B. Album Art Dynamic Color Synchronization
- **Color Desynchronization**: In overlay mode and inside the floating chat window, using `bitmap.extractThemeColor()` previously led to desaturated Material 3 tonal seeds or fallback defaults, causing the chat window and floating bubble to not follow the vibrant theme colors of the album art.
- **Resolution**:
  - In `FloatingChatBubble.kt`, extracted vibrant song colors directly from the active album art thumbnail (`currentMetadataThumbnail`) using `PlayerColorExtractor.extractGradientColors(palette, fallbackPrimary.toArgb())`.
  - Targeted `dynamicPrimary` to `songColors.firstOrNull() ?: fallbackPrimary` and `dynamicAccent` to `songColors.getOrNull(1) ?: fallbackSecondary`.
  - Wrapped the entire modal card in `echomusicTheme(darkTheme = true, pureBlack = pureBlack, themeColor = dynamicPrimary)`.
  - The circular floating bubble border, speech callout previews, chat window accents, and all embedded `MiniPlayer` controls (cookie play/pause button, circular progress ring, and seek bar) now faithfully and dynamically inherit the active song's vibrant album art color scheme, matching the in-app player.

### C. Bubble Aesthetics & Glow Elimination
- **Solid Preview Callout Border**: Replaced linear gradient border in `SpeechBubbleCallout` with a clean `BorderStroke(1.2.dp, themeColor)`.
- **Elimination of Spinning Glow**: Removed the infinite 360-degree rotating sweep border gradient (`borderAngle`) from `CircularFloatingBubble`. Replaced with a clean, static, solid `dynamicPrimary` circle border (`Stroke(2.dp)`).

### D. Overlay Settings Navigation Intent
- In `MainActivity.kt`, implemented `handleListenTogetherSettingsIntent` which captures `EXTRA_OPEN_LISTEN_TOGETHER_SETTINGS` and routes `navController.navigate("settings/integrations/listen_together")` across `onNewIntent`, `LaunchedEffect`, and `DisposableEffect`, restoring the gear button's navigation capability from overlay mode.

### E. Production Release Verification & Upstream Merge Preservation
- **Preserved Version Number**: Maintained `versionName = "1.2.4"` and `versionCode = 154` in `app/build.gradle.kts` so future upstream merges and the `.github/workflows/sync-upstream.yml` cron workflow continue without merge or tag collisions.
- **Device Deployment**:
  - Completely uninstalled `echo.music.iad1tya.debug` from both Device A (`100.99.1.23:5555`) and Device B (`100.99.1.9:5555`).
  - Compiled and installed official production release build `app-universal-gms-release.apk` (`echo.music.iad1tya`) on both devices.
- **GitHub Release Update**: Updated latest release `v1.2.4` assets on `DeepBlue9789/Echo-Music` with the newly compiled release APKs (`app-universal-gms-release.apk` and `EchoMusic-v1.2.4-universal.apk`).

---

## 12. CodeQL CI Pipeline Debug Keystore Resolution

### A. Problem & Root Cause
- **Failure**: GitHub Actions workflow `CodeQL` (`.github/workflows/codeql.yml`) repeatedly failed on step `Build project` during `./gradlew assembleDebug`.
- **Root Cause**: AGP task `validateSigningArm64FossDebug` failed with `Keystore file '/home/runner/.android/debug.keystore' not found for signing config 'debug'`. In `app/build.gradle.kts`, `signingConfigs.getByName("debug")` explicitly set `storeFile = file("${System.getProperty("user.home")}/.android/debug.keystore")`. Clean CI runners (ubuntu-latest) do not have this file pre-created, causing AGP's validation task to abort the build before compilation completed.

### B. Resolution
1. **CI Workflow Provisioning**:
   - In `.github/workflows/codeql.yml`, added a `Generate Debug Keystore` step before `Build project` to run `keytool -genkey` creating `~/.android/debug.keystore`.
2. **Buildscript Self-Healing**:
   - In `app/build.gradle.kts`, updated `signingConfigs.getByName("debug")` to proactively detect if `debug.keystore` is absent and auto-generate it via the running JVM's `keytool` binary before assigning `storeFile`.
3. **Upstream Sync Protection**:
   - Verified `.github/workflows/sync-upstream.yml` retains fork workflows (`git checkout HEAD -- .github/workflows/`) during automated upstream sync merges, ensuring CI workflow stability without merge conflicts.

---

## 13. Upstream Release v1.2.5 Synchronization & CI Auto-Recovery

### A. CI Workflow Failure #32 Root Cause
- **Trigger**: Upstream released **v1.2.5** (`versionCode = 155`, `versionName = "1.2.5"`). The scheduled GitHub Actions sync workflow (`sync-upstream.yml`) detected new commits and executed `git merge upstream/main --no-commit --no-ff`.
- **Merge Conflicts**:
  1. `MainActivity.kt`: Upstream added `WhatsNewDialog` and moved update dialogs; our fork contains in-app `UpdateAvailableDialog` with `navController` routing.
  2. `DownloadUtil.kt`: Upstream wrapped downloads in `CacheDataSource` (to stream from `playerCache`); our fork has custom `JioSaavnDns` Akamai edge resolution.
- **Unresolved Staging Bug in CI**: The workflow's conflict resolution block ran `git checkout --ours .`, but lacked `git add -A` to mark the conflicts as resolved in git's index. As a result, `git commit` aborted with exit code 128:
  ```
  error: Committing is not possible because you have unmerged files.
  fatal: Exiting because of an unresolved conflict.
  ```

### B. Merge Harmonization & Enhancements
1. **MainActivity Dialog Layout**:
   - Integrated both `UpdateAvailableDialog` (with `navController.navigate("update")`) and `WhatsNewDialog` inside `BoxWithConstraints` within `echomusicTheme`.
2. **Download Stream Cache + JioSaavn DNS**:
   - Combined upstream's `CacheDataSource.Factory().setCache(playerCache)` with our fork's resilient `JioSaavnDns` Akamai edge IP lookup and DoH fallback, maintaining both player cache reuse and resilient 320 kbps downloads.
3. **WhatsNew In-App Changelog Compatibility**:
   - Updated `fetchChangelogForVersion` in `echomusicupdater.kt` to inspect `DeepBlue9789/Echo-Music/releases` before falling back to `EchoMusicApp/Echo-Music`, ensuring release changelogs and notes load seamlessly on fork builds.
4. **CI Workflow Hardening (`sync-upstream.yml`)**:
   - Added `git add -A` after `git checkout --ours .` in the fallback conflict handler.
   - Added `git diff-index --quiet HEAD --` safety check before `git commit` to prevent empty-commit failures.

---

## 14. CodeQL CI Pipeline OOM Resolution & Build Variant Optimization

### A. Problem & Root Cause
- **Failure**: Workflow run `CodeQL` (`.github/workflows/codeql.yml`) failed on step `Perform CodeQL Analysis` after running for ~35 minutes (`35m 10s`).
- **Root Cause**:
  1. `assembleDebug` was compiling **12 full APK variants** (4 ABIs: `arm64`, `armv7`, `x86_64`, `universal` $\times$ 3 flavors: `foss`, `gms`, `direct`), taking 34 minutes under CodeQL instrumentation and building an enormous, redundant multi-gigabyte AST database.
  2. The Gradle build ran with a background daemon enabled, leaving a lingering `java` process consuming ~3 GB of runner RAM.
  3. When `github/codeql-action/analyze` executed the 80 query suites, total memory exceeded the GitHub-hosted runner limit (7 GB RAM), causing the Linux kernel OOM killer to terminate the orphan processes (`Terminate orphan process: pid (3135) (java)`).

### B. Resolution
1. **Single Comprehensive Variant**:
   - Switched compilation task from `./gradlew assembleDebug` to `./gradlew assembleUniversalGmsDebug --no-daemon`.
   - `assembleUniversalGmsDebug` compiles all application code across `:app` and all library modules (`:core`, `:innertube`, `:jiosaavn`, `:playback`, `:canvas`, etc.) once, cutting build time from ~34 minutes down to ~4 minutes.
2. **Daemon Termination**:
   - Added `./gradlew --stop` immediately after compilation to completely release all heap memory held by Gradle workers before CodeQL analysis starts.
3. **Resource Constraints**:
   - Added `ram: 5120` to both `init` and `analyze` steps, and set `threads: 2` in `github/codeql-action/analyze@v3` to prevent memory spikes and disk-thrashing OOMs.

---

## 15. JioSaavn Wi-Fi Only Streaming & Fork Sub-Versioning Architecture

### A. JioSaavn Mobile Data Conservation (Wi-Fi Only Toggle)
- **Problem**: 320 kbps AAC streams consume ~2.4 MB per minute (~10 MB for a 4-minute track). When listening on limited mobile data plans, users requested an option to use standard YouTube Opus (~160 kbps) over mobile data and automatically elevate to JioSaavn 320 kbps on Wi-Fi.
- **Preference Key**: Added `JioSaavnOnWifiOnlyKey = booleanPreferencesKey("jio_saavn_on_wifi_only")` in `core/src/main/kotlin/echo/music/iad1tya/constants/PreferenceKeys.kt` (defaults to `false`).
- **Network Validation**: Added `isWifiConnected(context)` in `app/src/main/kotlin/com/music/echo/utils/NetworkUtils.kt`, checking for `NetworkCapabilities.TRANSPORT_WIFI` or `TRANSPORT_ETHERNET`.
- **Playback & Preload Logic (`MusicService.kt`)**:
  - In `playerResponseForPlayback`: when `audioQuality == AudioQuality.JIO_SAAVN_OPUS`, if `jioSaavnOnWifiOnly` is enabled and `!isWifiConnected(context)`, JioSaavn track resolution is skipped and playback falls back directly to YouTube Opus.
  - In `preloadUpcomingItems`: identical Wi-Fi connectivity guard prevents pre-resolving and caching 320 kbps streams over cellular data.
- **UI Integration**:
  - `AudioDeviceBottomSheet.kt`: When `AudioQuality.JIO_SAAVN_OPUS` is selected in `AudioQualitySelector`, an animated sub-card smoothly reveals a toggle row: *"Use JioSaavn only on Wi-Fi"* with explanation subtitle *"Save mobile data by using Opus on cellular networks"*.
  - `PlayerSettings.kt`: Mirrored in Player Settings as a Material 3 switch item beneath the Audio Quality selection.

### B. Fork Sub-Versioning & Upstream Sync Architecture (`-d<N>`)
- **Problem Resolved**: Previously, `sync-upstream.yml` merged routine upstream commits every 6 hours and treated them as fork edits, causing unintended releases (`v1.2.7-d2`, `v1.2.7-d3`). Additionally, pushes to `main` triggered automatic builds before testing was complete.
- **Strict Separation of Release Triggers**:
  1. **Official Upstream Releases (`vX.Y.Z`)**:
     - Workflow: `.github/workflows/sync-upstream.yml` runs every 6 hours (`0 */6 * * *`) and on `workflow_dispatch`.
     - It checks GitHub API `https://api.github.com/repos/EchoMusicApp/Echo-Music/releases/latest`.
     - **Interim Commits Ignored**: If no new official release has been published, it logs "No new official release found" and exits immediately without modifying code or creating tags.
     - **Official Release Sync**: When a new release tag (e.g. `v1.2.8`) is detected:
       - Fetches the upstream tag.
       - Attempts git merge into `main`.
       - If merge conflicts occur: aborts cleanly (`git merge --abort`) and fails safely without releasing a broken build.
       - If merge succeeds: preserves workflow files, pushes `main`, tags with official tag `v1.2.8`, and triggers `build-release.yml`.
       - The release published to `DeepBlue9789/Echo-Music` inherits the exact official upstream version and changelog.
  2. **Fork Sub-Version Releases (`vX.Y.Z-d1`, `vX.Y.Z-d2`, ...)**:
     - Normal pushes to `main` do **NOT** trigger release builds.
     - Sub-version releases are triggered **on-demand** by the user via Antigravity after manual feature testing.
     - **How Antigravity / User Triggers a Sub-Version Release**:
       - Local CLI: `python .github/scripts/release_subversion.py --push [--notes "Optional custom notes"]`
       - GitHub Web UI / Actions: `Actions -> Fork Sub-Version Release -> Run workflow` (passes `custom_notes`)
       - Or `gh workflow run fork-release.yml -f custom_notes="..."`
     - The script/workflow automatically finds the highest existing `-d` suffix for the current base version and creates the next tag (e.g., `v1.2.7-d4`).
     - `generate_release_notes.py` extracts commit messages since the previous tag, prepends any custom notes, and creates both `release_body.md` and `release-apks/changelog.json`.
- **Android `versionCode` Monotonic Guarantee**:
  - Android Package Manager blocks updates with `INSTALL_FAILED_VERSION_DOWNGRADE` if `versionCode` decreases or fails to increment.
  - In `app/build.gradle.kts` and `build-release.yml`, version codes are computed using decimal encoding:
    $$\text{versionCode} = \text{MAJOR} \times 1,000,000 + \text{MINOR} \times 10,000 + \text{PATCH} \times 100 + D$$
  - Examples:
    - Base `1.2.7`: $1,020,700$.
    - Fork `1.2.7-d1`: $1,020,701$.
    - Fork `1.2.7-d2`: $1,020,702$.
    - Upstream `1.2.8`: $1,020,800$.
    - Fork `1.2.8-d1`: $1,020,801$.
  - This strictly guarantees $1,020,801 > 1,020,800 > 1,020,702 > 1,020,701$, preventing update install rejections.
- **In-App Update Engine (`echomusicupdater.kt`)**:
  - `isNewerVersion()` parses `-d(\d+)` suffixes when base semver matches, correctly evaluating `1.2.7-d1 > 1.2.7`, `1.2.7-d2 > 1.2.7-d1`, and `1.2.8 > 1.2.7-d2`.
  - `fetchChangelogForVersion()` supports `-d<N>` tags for post-update "What's New" dialog rendering.
- **Upstream Merge Safety**:
  - `sync-upstream.yml` continues to protect against workflow permissions rejections (`git rm -rf --cached .github/workflows/`, `git checkout HEAD -- .github/workflows/`, `git clean -fd .github/workflows/`).
  - `app/build.gradle.kts` uses dynamic environment variables (`APP_VERSION_NAME`, `APP_VERSION_CODE`) with safe fallbacks, preventing merge conflicts when upstream bumps version strings.

---

## 16. Upstream Release v1.3.0 Synchronization & CI Detection Pipeline Fix

### A. CI Workflow False-Positive 404 Bug (`sync-upstream.yml`)
- **Problem**: When official Echo Music released `v1.3.0`, scheduled CI runs of `.github/workflows/sync-upstream.yml` exited immediately without merging or releasing.
- **Root Cause**:
  - Line 64 checked release presence via `FORK_HAS_RELEASE=$(gh api "repos/DeepBlue9789/Echo-Music/releases/tags/${UPSTREAM_LATEST_TAG}" --jq .tag_name 2>/dev/null || echo "")`.
  - When a release does not exist on GitHub, `gh api` dumps the HTTP 404 error JSON payload (`{"message":"Not Found", ...}`) to **STDOUT**, sending only the error status line to STDERR.
  - Redirecting `2>/dev/null` silenced STDERR, but left the 404 response body on STDOUT.
  - As a result, `$FORK_HAS_RELEASE` was assigned the non-empty 404 JSON body string, causing `[ -n "$FORK_HAS_RELEASE" ]` to evaluate to `true`.
  - The workflow logged `"Official release v1.3.0 is already published on this fork. No new release needed."` and exited cleanly.
- **Resolution**:
  - Replaced the string-capture evaluation with `gh release view "$UPSTREAM_LATEST_TAG" --repo DeepBlue9789/Echo-Music >/dev/null 2>&1`, which returns exit code 0 when found and non-zero when not found without capturing stdout.
  - Added explicit upstream tag fetch (`git fetch upstream tag "$UPSTREAM_TAG" --no-tags`) prior to `git merge "$UPSTREAM_TAG"`.

### B. Upstream v1.3.0 Merge & Architecture Harmonization
- **Major Features Synced from v1.3.0**:
  1. **Liquid Glass UI & Shader Backdrop**: Liquid Glass blur, vibrancy, lens amount/height, chromatic aberration, and dynamic layer backdrops across Player, MiniPlayer, and NavHost.
  2. **Cronet HTTP/3 QUIC Streaming Engine**: Initialized `CronetEngine` with QUIC, HTTP/2, and Brotli support, with seamless fallback to `OkHttpDataSource`.
  3. **Aggressive Buffer & Zero-Latency Tuning**: Set 6-minute forward buffer (`360,000ms`), 150ms instant playback start threshold, and AOT byte preloading using `CacheWriter`.
  4. **Force Opus by Default**: Enforced default migration to YouTube Opus / HTTP/3.
  5. **New App Icons**: Billie Eilish, Echo Cat, Eko, Legacy Pixel, New Pixel, Tamil Naidu, and Weird Cat themes.
- **Fork Feature Preservation**:
  1. **Listen Together P2P Engine**: Preserved real-time sync, P2P WebSocket server, client drift compensation, `handleListenTogetherSettingsIntent`, and safe nullable `LocalPlayerConnection`.
  2. **JioSaavn 320kbps Audio Architecture**: Maintained JioSaavn 320k stream resolution and preloading with fallback to YouTube Opus.
  3. **Wi-Fi Only Conservation**: Maintained `jio_saavn_on_wifi_only` preference and `isWifiConnected` guards.
  4. **Resilient Akamai Edge DNS**: Preserved `JioSaavnDns` Anycast edge IP lookups and DoH fallback inside `createOkHttpFactory()`.
- **Dependency Cleanups**:
  - Removed obsolete `jsoup`, `play-services-auth`, `google-api-client-android`, `google-api-services-drive`, and `androidx-browser` from `app/build.gradle.kts` and `gradle/libs.versions.toml`.
  - Retained `java-websocket` for Listen Together P2P networking.
- **Compilation Verification**:
  - Verified `./gradlew compileUniversalGmsDebugKotlin` succeeds cleanly across all 190 tasks.

---

## 17. Upstream Release v1.4 Synchronization & Resilient Merge Architecture

### A. Root Cause of Upstream Merge Conflicts
- **Whitespace / Indentation Drift**: Upstream uses 2-space indentation (their ktlint/editorconfig standard). In previous fork iterations, key files (`MusicService.kt`, `AppModule.kt`, `Lyrics.kt`, `app/build.gradle.kts`) were reformatted to 4 spaces. Whenever upstream modified a line, Git's standard 3-way merge could not match adjacent lines due to whitespace divergence, flagging hundreds or thousands of lines in conflict.
- **Shared File Modifications**: Upstream hardcodes `versionCode = 161` and `versionName = "1.4"`, disabled Cronet (`val useCronet = false`), added an 8-second grace period before prefetching (`delay(8000L)`), and updated the Listen Together server domain.
- **Workflow Rigidity**: In `.github/workflows/sync-upstream.yml`, the merge step executed a rigid `git merge "$UPSTREAM_TAG"` with zero conflict recovery, immediately aborting on any conflict.

### B. Resilient Merge Architecture
1. **Whitespace Tolerance (`-Xignore-space-change`)**:
   - In `.github/workflows/sync-upstream.yml`, switched to `git merge -Xignore-space-change "$UPSTREAM_TAG" --no-ff`.
   - Automatically eliminated whitespace conflicts; `AppModule.kt` merged completely automatically, and `MusicService.kt` shrank from thousands of lines to two small 5-line chunks.
2. **Automated Conflict Resolution Helper (`.github/scripts/resolve_upstream_merge.py`)**:
   - Automatically invoked by CI if conflicts occur during upstream release syncs.
   - Dynamically parses upstream's new `versionCode` and `versionName` and updates `app/build.gradle.kts` fallbacks while preserving the fork's dynamic environment-variable / sub-versioning logic.
   - Retains fork features in `MusicService.kt` (dataStore Cronet toggle, JioSaavn 320k resolution) and `Lyrics.kt` (`showRomanizedLyrics`).
   - Verifies resolution and marks resolved files with `git add`.
3. **Workflow Retention Safety**:
   - Retains fork workflows (`git rm -rf --cached .github/workflows/`, `git checkout HEAD -- .github/workflows/`, `git clean -fd .github/workflows/`) to prevent GitHub Actions permission rejections.

### C. Major Features Synced from Upstream v1.4
- **Chunked HTTP Data Source & Dynamic LRU Eviction**: Introduced `ChunkedDataSource` (1MB chunked caching) and `DynamicLruCacheEvictor` for smoother streaming and smarter cache eviction.
- **Detailed Listening History & Summary**: Added `DetailedListeningHistoryScreen`, `ListeningSummaryScreen`, and `ExpressiveBarChart` for in-depth listening analytics.
- **New Fonts & Custom Icons**: Sabrina & Sabrina 2 icon themes, Outfit and Plus Jakarta Sans bundled fonts with dedicated `FontSelectionScreen`.
- **InnerTubeX Integration & YouTube Client Updates**: Updated cipher/n-sig scrapers, `InnerTubeXResolver`, and enhanced stream fallback routing.

### D. Compilation Verification
- Ran `./gradlew compileUniversalGmsDebugKotlin` — passed cleanly across all 190 tasks with 0 errors (`BUILD SUCCESSFUL in 4m 13s`).

---

## 18. Upstream Release v1.4.1 Synchronization, AutoEq Integration & Universal Conflict Engine

### A. Deep Diagnosis: Why Merge Conflicts Recur on Every Upstream Release
1. **The Shared Monolith Problem**:
   - Upstream Echo Music (`EchoMusicApp/Echo-Music`) is actively developed with rapid, weekly feature releases.
   - The core fork enhancements (Listen Together P2P sync, JioSaavn 320k stream resolution, dynamic `-d<N>` sub-versioning, and romanization) are implemented directly inside upstream's most volatile monolith files:
     - `MusicService.kt` (6,000+ lines: audio focus, streaming, playback queue, JioSaavn resolver)
     - `PlayerSettings.kt` (1,400+ lines: preferences, download options, UI switches)
     - `Queue.kt` (1,600+ lines: now playing, drag-and-drop, selection)
     - `PlayerConnection.kt` (service bindings, media state)
     - `app/build.gradle.kts` & `gradle.properties` (build dependencies, JVM memory, version codes)
   - Git 3-way merge matches lines textually. When upstream developers refactor `MusicService.kt` or add settings to `PlayerSettings.kt`, those changes inevitably collide with our modifications on adjacent lines.
2. **Whitespace Drift (2-space vs. 4-space indentation)**:
   - Upstream enforces ktlint 2-space indentation. Certain fork files were accidentally reformatted with 4-space indentation, making identical code blocks appear completely rewritten to Git.
3. **Limitation of Fixed-Regex Resolvers**:
   - The initial `resolve_upstream_merge.py` had hardcoded regexes targeting specific lines from `v1.4`. When `v1.4.1` arrived with new refactorings in `Queue.kt` and `PlayerSettings.kt`, the regexes failed to match and the workflow aborted.

### B. Universal Conflict Resolution Engine (`resolve_upstream_merge.py` & `sync-upstream.yml`)
1. **Universal Imports Deduplication & Union**:
   - Detects conflicts where both sides are Kotlin `import` declarations. Automatically extracts all imports from both HEAD and UPSTREAM, deduplicates, and sorts them alphabetically.
2. **Whitespace-Normalized Conflict Eliminator**:
   - Compares conflict blocks ignoring all whitespace (`re.sub(r'\s+', '', head) == re.sub(r'\s+', '', upstream)`). If semantically identical, automatically adopts upstream's 2-space formatting.
3. **Dynamic Versioning & Property Preservation**:
   - `build.gradle.kts`: Dynamically extracts upstream's new `versionCode` (e.g. `162`) and `versionName` (`1.4.1`) and injects them into the fork's sub-versioning parser.
   - `gradle.properties`: Always preserves fork JVM memory settings (`-Xmx6g`, `-Xmx8g`).
4. **Automated Fallback Pull Request Workflow**:
   - If upstream introduces an unresolvable structural change (e.g. method signature rewrite), `sync-upstream.yml` no longer silently fails.
   - It pushes the merge state to branch `sync/upstream-${TAG}` and automatically creates a GitHub Pull Request with conflict markers preserved for easy review.

### C. Major Features Synced from Upstream v1.4.1
- **AutoEq Integration (8850+ Profiles)**: Built-in parametric equalizer with 8,850+ headphone and IEM compensation curves (`autoeq_index.json`).
- **Smooth Carousel Auto-Scroll & Wavy Play/Pause**: Animated wavy play/pause button with toggle in player settings.
- **Download with Metadata & MP3 Export**: Downloading synchronized lyrics and ID3 metadata with songs and exporting local files.
- **Refactored Queue Persistence**: Atomic disk queue restoration avoiding coroutine race conditions.
- **Blocked Artists Screen**: Dedicated UI for managing blacklisted musicians.

### D. Compilation Verification
- Ran `./gradlew compileUniversalGmsDebugKotlin` — passed cleanly across all 190 tasks with 0 errors (`BUILD SUCCESSFUL in 1m 54s`).

---

## 19. Upstream Release v1.4.3 Synchronization & Modular Patch Architecture

### A. Deep Diagnosis: Why Every Release Triggers Merge Errors and Automerge Fails
1. **Upstream Architectural Refactoring**:
   - In `v1.4.3`, upstream undertook a major refactoring:
     - Separated the playback and equalizer pipeline into new modules: `:domain`, `:dsp-core`, `:audio-dsp`, `:metadata`, and `:usbaudio`.
     - Completely deleted `EqualizerService` and replaced it with `DspController`.
     - Deleted CI workflows (`codeql.yml`, `contributors.yml`), creating Git **modify/delete conflicts** (where the fork modified a file that upstream deleted).
     - Modified Gradle project files (`settings.gradle.kts` and `libs.versions.toml`) to introduce 5 new subprojects, which collided directly with the fork's `:jiosaavn` module declaration.
2. **Why Native Git Automerge Always Fails**:
   - Standard Git 3-way merge operates purely on text lines and context markers.
   - When upstream refactors large files (`MusicService.kt`, `PlayerSettings.kt`, `AppModule.kt`), Git cannot distinguish whether to keep the fork's custom features (Listen Together P2P, JioSaavn stream resolution) or accept upstream's changes.
   - Files deleted upstream produce unresolvable modify/delete conflicts that standard Git refuses to merge automatically without human intervention.
   - Leftover conflict markers or naive unioning break Kotlin syntax (such as missing commas in `settings.gradle.kts` or duplicate import statements).

### B. Comprehensive Solution Implemented

#### 1. Universal Automated Conflict Resolver (`.github/scripts/resolve_upstream_merge.py`)
- **Phase 0 (Modify/Delete Conflict Resolution)**:
  - Automatically identifies modify/delete conflicts (`UD` / `DU`).
  - Fork-protected files (e.g., custom workflows, `:jiosaavn`) are retained (`--ours`).
  - Deprecated upstream files (e.g. `codeql.yml`) are cleanly purged from the Git index (`git rm -f`) and disk to prevent untracked file clutter.
- **Phase 1 (Module & Dependency Catalog Union)**:
  - `settings.gradle.kts`: Robustly parses and unions all module declarations, preserving `:jiosaavn` alongside upstream's new modules (`:usbaudio`, `:dsp-core`, `:audio-dsp`, `:metadata`, `:domain`) with correct indentation and Kotlin trailing commas.
  - `libs.versions.toml`: Merges dependency catalogs, keeping fork keys and appending upstream additions.
- **Phase 2 (Dynamic Version Extraction)**:
  - `app/build.gradle.kts`: Dynamically extracts upstream's new `versionCode` and `versionName` and injects them into the fork's sub-versioning parser block (`-d<N>`).
- **Phase 3 (Universal Kotlin Import Deduplication & Clean Resolution)**:
  - Scans and deduplicates all `import` declarations across entire Kotlin files, preventing `Conflicting import: imported name '...' is ambiguous` errors.
  - Automatically adapts to upstream API transitions (e.g., wiring `DspController` and `EqualPowerCurve` in `MusicService.kt`).

#### 2. Resilient CI/CD Merge Pipeline (`.github/workflows/sync-upstream.yml`)
- Implements a 5-phase merge pipeline:
  1. Clean 3-way merge attempt with whitespace tolerance (`git merge -Xignore-space-change`).
  2. Automated resolution with `.github/scripts/resolve_upstream_merge.py`.
  3. Pre-push compilation verification (`./gradlew compileUniversalFossReleaseKotlin`).
  4. Workflow protection (retains fork workflows to comply with GitHub token permissions).
  5. Fallback Pull Request creation: If conflicts cannot be resolved cleanly, CI automatically creates an informative PR with conflict diagnostics instead of silently aborting.

#### 3. Long-Term Sustainable Architecture: Discrete Patch System (`.github/scripts/generate_patches.py`)
- For future releases where upstream undergoes radical rewriting, the fork's custom enhancements are encapsulated into 9 discrete, independent patch files:
  1. `01-fork-workflows.patch`: CI/CD workflows and automated release pipelines.
  2. `02-fork-build-config.patch`: Sub-versioning `-d<N>`, JVM memory arguments, and compiler flags.
  3. `03-jiosaavn-module.patch`: Complete isolated `:jiosaavn` 320kbps audio engine.
  4. `04-jiosaavn-integration.patch`: JioSaavn audio stream resolver and Wi-Fi toggle hooks in `MusicService`.
  5. `05-listen-together-module.patch`: Listen Together P2P Tailscale networking and chat bubble.
  6. `06-listen-together-integration.patch`: Listen Together integration points in UI and playback.
  7. `07-lyrics-romanization.patch`: Lyrics color picker and translation/romanization rendering.
  8. `08-updater-fork.patch`: In-app updater endpoints targeting fork releases.
  9. `09-fork-preferences.patch`: Fork-specific preference keys and constants.
- These patches can be re-applied onto any future upstream tag using `git apply --3way`, completely bypassing historical merge conflict accumulation.

### C. Major Features Synced from Upstream v1.4.3
- **Bit-Perfect External USB-DAC Audio Engine (`:usbaudio`)**: Hardware UAC1/UAC2 descriptor probing, direct isochronous streaming, SPSC ring buffer, and volume control modes.
- **Audiophile DSP & Equalizer Modernization (`:dsp-core`, `:audio-dsp`)**: Media3 biquad filtering, AutoEQ parser decoupling, `AdaptivePreArmManager`, and `EqualPowerCurve` crossfader.
- **Deterministic 5-Stage Metadata Cleaner (`:metadata`)**: Rules engine for cleaning song titles, artist names, and version info.
- **Clean Architecture Domain Layer (`:domain`)**: Pure Kotlin repository contracts and use-cases (`GetQuickPicksUseCase`, `ResolveLocalMixUseCase`).
- **Local Taste Engine**: Genre-aware taste signals and play statistics tracking.

### D. Verification & Status
- Merged upstream tag `v1.4.3` into the fork.
- Verified `./gradlew :jiosaavn:compileReleaseKotlin` — `BUILD SUCCESSFUL`.
- Verified `./gradlew :app:compileUniversalFossReleaseKotlin` — `BUILD SUCCESSFUL in 2m 46s`.

---

## 11. Upstream v1.4.4 Sync, Built-in JioSaavn Extension & Cache-First Playback

### A. Background & Problem Statement
- **Auto-Sync Failure on v1.4.4**: Upstream released `v1.4.4` featuring extension audio stream resolution (`ExtensionManager`), network-aware quality limits (separate Wi-Fi and Cellular ceilings), Music Flow overhaul, and FLAC support. Previous fork releases hardcoded JioSaavn into `MusicService.kt`, `PlayerSettings.kt`, and `PreferenceKeys.kt` under `FORK_PROTECTED_FILES`. When upstream modified these exact areas, the resolver script retained stale fork code that broke new upstream types and caused compilation failures.
- **Goals**:
  1. Synchronize upstream `v1.4.4` cleanly.
  2. Decouple JioSaavn from `MusicService.kt` and refactor it into an **in-built extension** leveraging upstream's `ExtensionManager`.
  3. Implement **network-aware quality and cache-first playback**:
     - High quality (≥ 320kbps JioSaavn/FLAC) in cache → Always play from storage regardless of network type.
     - Lower quality (Opus) in cache + Mobile Data → Play from storage (save cellular data).
     - Lower quality in cache + Wi-Fi → Bypass cache and stream JioSaavn 320kbps to upgrade cache quality.
     - No cache + Wi-Fi → Stream JioSaavn 320kbps and cache when fully streamed.
     - No cache + Mobile Data → Stream YouTube Opus and cache when fully streamed.

### B. Implementation Details

#### 1. In-Built JioSaavn Extension (`JioSaavnExtension.kt`)
- Implemented [`app/src/main/kotlin/com/music/echo/extensions/JioSaavnExtension.kt`](file:///d:/Antigravity%20projects/Echo%20Player/app/src/main/kotlin/com/music/echo/extensions/JioSaavnExtension.kt):
  - Wraps `:jiosaavn` (`JioSaavnAudioResolver`, `JioSaavnClient`, `JioSaavnDecryptor`).
  - Endpoint metadata: `ID = "builtin_jiosaavn"`, `NAME = "JioSaavn (Built-in)"`, `URL = "builtin://jiosaavn"`.
  - Exposes `search(query)` returning `SongItem` with prefix `addon_builtin_jiosaavn_{songId}`.
  - Exposes `resolveStream(title, artist, durationSec)` resolving to 320kbps AAC `AddonStreamResponse`.
  - Exposes `resolveDirectTrack(trackId)` for direct addon playback.

#### 2. Native Extension Integration (`ExtensionManager.kt` & `ExtensionSettings.kt`)
- [`app/src/main/kotlin/com/music/echo/extensions/ExtensionManager.kt`](file:///d:/Antigravity%20projects/Echo%20Player/app/src/main/kotlin/com/music/echo/extensions/ExtensionManager.kt):
  - `getAddons()`: Always injects `JioSaavnExtension` as the first built-in endpoint (enabled by default).
  - `removeAddon()`: Guards built-in endpoint so it cannot be removed.
  - `search()`: Queries JioSaavn directly when enabled.
  - `resolveStream()`: Resolves through JioSaavn first before querying remote third-party addon endpoints.
  - `getStreamUrl()`: Resolves direct `addon_builtin_jiosaavn_*` track IDs.
- [`app/src/main/kotlin/com/music/echo/ui/screens/settings/ExtensionSettings.kt`](file:///d:/Antigravity%20projects/Echo%20Player/app/src/main/kotlin/com/music/echo/ui/screens/settings/ExtensionSettings.kt):
  - Displays `320 kbps High Quality Audio (Indian & International Catalog)` description.
  - Delete button hidden for built-in extension while preserving enable/disable toggle.

#### 3. Network-Aware Cache-First Playback Engine (`MusicService.kt`)
- In `createDataSourceFactory()`:
  - Detects network metered state: `isMetered = connectivityManager.isActiveNetworkMetered`.
  - Evaluates `canUseAddon`: on mobile data, respects cellular quality ceiling; on Wi-Fi, respects `Prefer Extension Audio`.
  - Checks cache presence: `playerCache.isCached()` and `downloadCache.isCached()`.
  - Detects high quality cache: `dbFormat?.bitrate != null && dbFormat.bitrate >= 320000`.
  - Decision Logic:
    - High quality cached → `shouldBypassCache = false` (always play cache).
    - Low quality cached + mobile data → `shouldBypassCache = false` (play cache to save cellular data).
    - Low quality cached + Wi-Fi → `shouldBypassCache = true` (upgrade to 320kbps JioSaavn stream).
  - Same network awareness applied to `preloadUpcomingItems()`.

#### 4. Auto-Merge Resilience (`resolve_upstream_merge.py`)
- Removed `MusicService.kt` and `PlayerSettings.kt` from `FORK_PROTECTED_FILES`.
- Added `app/src/main/kotlin/com/music/echo/extensions/JioSaavnExtension.kt` to `FORK_ONLY_PATHS`.
- Standardized `core/.../PreferenceKeys.kt` to upstream's `AudioQuality` enum (`AUTO`, `LOW`, `MEDIUM`, `HIGH`, `LOSSLESS`, `OPUS`), eliminating future merge conflicts.

### C. Verification & Validation
- Merged upstream tag `v1.4.4` cleanly into `main` (`c5ac7c73`).
- Verified `:jiosaavn:test` unit tests pass — `BUILD SUCCESSFUL in 17s`.
- Verified `:app:compileUniversalFossDebugKotlin` passes — `BUILD SUCCESSFUL in 3m 9s`.
- Verified `:app:assembleUniversalFossDebug` full APK build passes — `BUILD SUCCESSFUL in 4m 22s`.

---

## 12. Upstream `v1.4.10` Manual Sync & GitHub Actions Outage Diagnosis (2026-12-05)

### A. Why Auto-Update Stopped Posting
- Upstream `EchoMusicApp/Echo-Music` published `v1.4.7`, `v1.4.8`, `v1.4.9`, and `v1.4.10` (latest on `2026-11-27T21:15:13Z`), while the fork remained on `v1.4.6` (`2026-11-09T04:07:04Z`).
- All scheduled workflows on `DeepBlue9789/Echo-Music` (`Sync Upstream Release`, `Stale Issues`) stopped running after `2026-11-11T23:54:14Z`.
- Dispatching `sync-upstream.yml` via `gh workflow run` fails with `HTTP 422: Actions has been disabled for this repository` even though `GET /repos/DeepBlue9789/Echo-Music/actions/permissions` returns `{"enabled":true,"allowed_actions":"all"}`. This indicates GitHub disabled Actions for the repository/account at the platform level (billing/account status or GitHub Support intervention required to re-enable).

### B. Manual Sync & Release Resolution (`v1.4.10`)
- Merged upstream `v1.4.10` into `main` (`8f0d9faf`), resolved 22 conflicts via `.github/scripts/resolve_upstream_merge.py`, and preserved `.github/workflows/` byte-for-byte identical to fork `HEAD`.
- Built signed `assembleUniversalGmsRelease` locally (`APP_VERSION_NAME=1.4.10`, `APP_VERSION_CODE=1041000`) using permanent keystore `app/keystore/release.keystore` (`echorelease`).
- Generated `release-apks/changelog.json` and `release_body.md` via `.github/scripts/generate_release_notes.py`.
- Reconciled `origin/main` (`3d0b1217`, which had `v1.4.5` and `v1.4.6` CI merges) with `main` (`d61c7c6f`), pushed `main` and tag `v1.4.10`, and published GitHub Release `v1.4.10` with `app-universal-gms-release.apk`, `EchoMusic-v1.4.10-universal.apk`, and `changelog.json`.





