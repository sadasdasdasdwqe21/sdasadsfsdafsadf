# SiteStamp

An Android camera for site photos and videos. Every picture gets a stamp with the date, time, GPS position and address. Save your project sites once, and the app writes the right project name on the stamp by itself whenever the phone is on that site.

## Get it

Every push to the `site-camera` branch builds an APK and publishes it under **Releases** as `SiteStamp.apk`. Download it on the phone and open it. All builds are signed with the same key, so a new one installs over the old one. Needs Android 10 or newer.

To build it yourself: open the folder in Android Studio and press **Run**, or run `./gradlew assembleDebug` with `ANDROID_HOME` pointing at an Android SDK.

## Use it

**Save your sites (once).** Tap the pin icon. At a site, press **Add the site I am standing on**, type the project name, and save. Or press **Add a site by its coordinates** and paste a position from a map. Each site is a centre point and a circle (150 m unless you change it). A site can also carry a line above the name (company or contractor) and a line below it (town or area).

**Shoot.** The pill at the top of the picture shows what GPS found: the project you are on, or the nearest one and how far it is. On a site, the project name is on the stamp. Away from every site, the stamp has the date, time, coordinates and address only.

Tap the pill to choose the project by hand for now, for example indoors where GPS is weak. That choice lasts until the app is closed, then it goes back to automatic.

**Photo and video.** Switch with PHOTO / VIDEO under the picture. In video the stamp is part of every frame and its clock runs. Volume keys work as the shutter. Pinch to zoom, tap to focus. The top icons are flash, photo timer and grid.

**Where pictures go.** `DCIM/SiteStamp/<project name>/`, one folder per project, with file names like `ZONAL OFFICE_20261110_150322.jpg`. Pictures taken away from every site go in `Other`. Each photo also carries its position, time and project name in its hidden details (EXIF).

**Stamp photos you already have** (picture icon at the top of the camera screen, or Share > Add SiteStamp from the gallery). Pick photos from the grid, then check the list: each photo gets the project whose circle its saved GPS position falls in, and the date and time it was taken. Tap "Project name on the stamp" to set one project for all of them, or tap a single photo to change just that one. Stamped copies go to `DCIM/SiteStamp/<project name>/`; the original photos are not changed.

This screen reads the gallery itself rather than through Android's photo picker, because the picker removes the GPS position from photos. It asks for access to photos and to the location saved in them. Photos with no position can still be stamped with a project you choose, and can optionally show that site's position.

**Videos.** Record in VIDEO mode; the stamp, with a running clock, is in the video. With "Keep a copy without the stamp" on (Settings, on by default) the camera records the video clean while showing the stamp on screen, then adds the stamp straight after you stop (a yellow label shows the progress). If the app closes first, it finishes the next time the camera opens. If the stamp cannot be added, the video is saved without it in `DCIM/SiteStamp Originals/`.

**Stamp videos you already have.** Picture icon > "Add stamp to videos in the gallery". Same steps as photos; the project comes from the GPS saved in each video, and the clock starts at the time the video was recorded. Uses Android's Media3 video editor on the phone. HDR videos come out in normal colour.

**Remove a stamp.** Picture icon > "Remove a stamp", or Share > Remove SiteStamp from the gallery. Pick items; the version without the stamp goes back to `DCIM/SiteStamp Originals/<project>/` and the stamped one is deleted (or keep both). This works for anything stamped from version 1.3 on while "Keep a copy without the stamp" is on, because a stamp drawn into a picture cannot be wiped off the pixels; the app keeps the clean version in its own storage instead. Settings shows how much space those copies use and can delete them.

**Quality.** Photos use the largest size the phone offers apps (CameraX's highest available size, including its slower high-resolution sizes), the best-quality capture mode and JPEG quality 100. Video defaults to the highest the phone allows: 8K through a Camera2 recorder (`Camera8K`) when the phone offers 8K to apps and has an encoder for it, otherwise 4K through CameraX at a high bitrate. If 8K fails it falls back to 4K and remembers. Stamped videos keep the original's bitrate. A badge at the top of the camera screen shows the resolution really in use, and Settings shows what the phone allows (`CameraCaps`). Phone makers may keep modes such as 200 MP photos for their own camera app; such photos and videos can still be stamped at full size from the gallery.

**Settings** (sliders icon), with a sample picture at the top that changes as you choose:

- Position: nine places (each corner, the middle of each side, and the centre), plus how far the stamp sits from the edge.
- Text size: a slider from 40% to 300% in steps of 5%. If the text would not fit the picture, it is shrunk to fit.
- Text colour, and the box behind the text: none, dark or light.
- Which lines the stamp shows, date and coordinate style.
- Photo size and video quality.
- Theme: dark, light, or the same as the phone.

## How it finds the project

`SiteMatcher` measures the distance from the phone to each saved centre point. Inside a circle means on that site. If two circles overlap, the closer centre wins. Once on a site, the name is kept until the phone is clearly outside (the radius plus 20%, at least 25 m), so it does not flicker at the edge. This uses the coordinates only and works with no internet. Only the street address needs internet.

## The code

- `Geo`, `SiteMatcher`, `StampText`, `Names`, `Project` – plain Java: distances, typed coordinates, which site, the stamp's lines, file names. `tests/run.sh` checks them on a PC with only a JDK.
- `StampRenderer` – draws the stamp. The same code draws it on the preview, into a photo and into each video frame.
- `CameraRig` – the camera (CameraX). Photos are stamped after capture at full size. Video uses an overlay drawn into the camera stream before the recorder.
- `PhotoSaver` – turns the photo upright, stamps it, saves it to the gallery with EXIF.
- `StampPhotosActivity`, `PhotoInfo` – stamping photos and videos already in the gallery.
- `VideoStamper`, `VideoQueue` – burning the stamp into existing video files (Media3), and stamping camera videos after recording.
- `StampLog`, `Gallery`, `RemoveStampActivity` – the record of stamped items with their clean copies, and removing stamps.
- `LocationTracker` – GPS and network position, and the address lookup.
- `MainActivity`, `ProjectsActivity`, `SettingsActivity` and the small view classes – the screens.
