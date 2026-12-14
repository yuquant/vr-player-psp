# MemoVR Player User Guide

**Make VR a simpler way to record life**

## Overview

- Browse and manage standard SBS ERP VR180 MP4, JPG, and PNG files.
- Open native VR-camera video and JPG/PNG photos with real-time stabilization—no complex export step after shooting (currently DJI Osmo 360 modded and QooCam 3 Ultra modded; more cameras to follow).
- Supports on-device storage, camera USB, and LAN SMB shares (read/write enables delete) for easier VR media management.

## Quick controls

| Action | Control |
|------|------|
| Show HUD | Trigger |
| Pause / seek | HUD play / scrubber |
| Rewind / fast-forward | Left / right stick |
| Prev / next video | HUD ◀ ▶ |
| Prev / next photo | Stick left / right |
| Swap eyes | Click stick |
| Brightness | Stick up / down |
| Slow motion | 0.2x |
| Favorite | Double-tap trigger, or heart in browser |
| Mark a short | While playing, hold the trigger still for ~0.5 s; release to save (red heart pulses at lower right) |
| Delete a short | Long-press a red range on the HUD scrubber, then aim at Delete; or Shorts card ⋮ → Delete |
| Browse shorts | Left "Shorts" tab; covers are each clip's opening frame, tap to play that range |
| Loop / auto-next | Leftmost arrow button on the HUD: with "1" = repeat the current video or clip, without "1" = play the next one (last clip wraps to the first). Tap to toggle |
| Rebuild index | Settings → Rebuild video index (re-link shorts after moving/renaming videos) |
| Delete | Browser: ⋮ → Delete, or Select → Delete; playback: HUD ⋮ → Delete, then aim at Delete in the headset prompt to confirm |
| Exit playback / go up | B button |

---

## Shorts

- While a video plays, hold the trigger still. After about half a second marking starts and a red heart pulses at the lower right of the view; the full transport strip hides and is replaced by the small bottom progress bar (the same one used for stick seeking), with saved clips and the range being marked shown in red. Release to save that range (very short holds are ignored).
- Saved clips appear red on the HUD scrubber. Long-press a red range to open the delete prompt and aim at Delete to remove that clip.
- The left "Shorts" tab lists every clip. Covers use the clip's opening frame and the same crop as browser thumbnails. Tap a cover to play the clip and pause at its end; the card ⋮ can also delete it.
- Clips are tied to the MD5 of the video's first 128 KB, not its path. After moving/renaming a video, use Settings → Rebuild video index; it scans the logged-in SMB shares and re-links the clips.

---

## Supported formats

| Type | Notes |
|------|------|
| `.osv` | Dual-fisheye (e.g. DJI), 195° fisheye playback, real-time stab |
| QooCam 3 Ultra dual fisheye | Aspect ~1:2 → top/bottom fisheye (200°), real-time stab |
| Other `.mp4` | Aspect ~2:1 → SBS ERP VR180; otherwise flat 2D |
| `.jpg` / `.jpeg` / `.png` | Aspect ~2:1 → SBS ERP VR180; otherwise flat 2D |

---

## Author

- Author: memovr
- Email: memovr180@gmail.com
