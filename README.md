# Adel Camera

Free Android camera app. Takes 3 exposures, merges them, and applies a natural look (shadows, highlights, skin-safe colour, edge-only sharpening). Built with CameraX.

Install: download the APK from the Releases page, open it on the phone, allow install from this source, then open the app and allow the camera.

Not tested on a real phone yet. Image processing was tested on a computer with sample photos.

Build: `gradle :app:assembleRelease` (needs JDK 17 and the Android SDK). Signing uses the ADEL_KEYSTORE and ADEL_KS_PW environment variables.
