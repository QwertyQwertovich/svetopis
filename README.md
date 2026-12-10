# Svetopis

A manual camera with RAW for Android. *Svetopis* (Светопись) is Russian for "writing with light", the literal meaning of "photography".

It was built for the nubia NX725J (Z60 Ultra), but it runs on any phone whose Camera2 API reports `MANUAL_SENSOR` (manual shutter and ISO). Its RAW colour fix targets nubia firmware only.

**Download:** [latest APK](https://github.com/QwertyQwertovich/svetopis/releases/latest/download/Svetopis.apk). The app checks this repository's releases for updates and offers to install new versions.

## Features

### Shooting
- **JPG, RAW (DNG) or RAW+JPG**, switched from the top bar.
- **Every rear module:** 18 mm ultrawide, 35 mm main, 85 mm tele, a macro mode (the ultrawide focuses from 2.5 cm, with a 2× crop), and the front camera. Some vendors hide the auxiliary sensors from apps; Svetopis looks for them anyway.
- **Exposure profiles.** Each profile has a *program line*, a polyline on a shutter/ISO graph. As the scene gets darker, the camera walks along the line, so you decide what gives way first (for example: keep 1/250 s and raise ISO to 800, then slow down to 1/60 s, then raise ISO again). The first and last points are the minimum and maximum. Profiles also store metering, white balance, format and burst count, and you switch between them with one tap.
- **Scroll dials** for shutter, ISO and exposure compensation. In auto mode they follow the meter. Touching a dial switches to manual at the value it showed, so nothing jumps.
- **Metering:** matrix, center-weighted, spot, tap-to-meter, and *No clipping* mode, which keeps the brightest 0.5% of the frame (usually the sky) below white.
- **White balance** presets. Long-press the WB button to get a Kelvin dial (2000–10000 K).
- **Exposure bracketing:** 3, 5 or 7 frames, ±⅓ to ±2 EV.
- Histogram, rule-of-thirds grid, level (including flat lay), tap to focus, manual focus slider, burst and hold-to-shoot, self-timer with a custom delay, volume keys as shutter.

### Video
- 4K 30 fps, 1080p 60 fps or 1080p 30 fps, H.265 with AAC audio.
- Optical and electronic stabilization when the module supports them.
- Take photos while recording.

### Files and metadata
- **DNG colour fix.** The nubia firmware writes the current white balance into `CameraCalibration1`, so the Temperature slider in Lightroom and other raw editors moves along green–magenta. Svetopis writes an identity calibration instead.
- Location (GPS) in JPG, DNG and video.
- Author name in Artist/Copyright metadata, and an optional "© name" signature on JPGs.
- Maximum JPG file size: oversized photos are re-compressed, and EXIF is kept.
- Files are saved to `DCIM/Kadr` and show up in any gallery.

### Gallery
- Photos and videos grouped by day. RAW+JPG pairs appear as one tile, with a JPG/RAW switch in the viewer.
- Shooting info card: shutter, aperture, ISO, focal length, module, resolution, file sizes and place. Tap the place to open OpenStreetMap.
- Share as a photo or as a file (DNG/JPG/MP4 without messenger compression).
- Develop a RAW into a JPG next to it.
- **Editor:** exposure, contrast, highlights, shadows, whites, blacks, vignette, temperature, tint, vibrance, saturation, crop with aspect presets, and rotation. The original is kept and the edit is saved as a new JPG.
- Multi-select (long-press) to share, delete or develop several shots at once.

### Languages
English, Russian, Ukrainian, German, French, Spanish, Italian, Portuguese, Polish, Turkish, Chinese and Japanese. Choose the language in Settings, or in the system per-app language setting on Android 13+.

## Building

Requires JDK 17 and Android SDK 35.

```
./gradlew assembleRelease
```

The app is plain Kotlin with Android Views and Camera2, with no third-party libraries.

## Author

QwertyQwertovich, [github.com/QwertyQwertovich/svetopis](https://github.com/QwertyQwertovich/svetopis)
