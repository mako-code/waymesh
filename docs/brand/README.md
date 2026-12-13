# Waymesh artwork

![Waymesh network globe and wordmark](../../metadata/en-US/images/featureGraphic.png)

[Product tour](https://github.com/mako-code/waymesh/releases/download/v1.0.1/Waymesh-tour.mp4) · [Vector mark](mark.svg) · [App icon](../../metadata/en-US/images/icon.png) · [Screenshots](../../metadata/en-US/images/phoneScreenshots) · [Press notes and copy](press.md) · [Listing](../../metadata/en-US)

The mark pairs a silhouette of Earth with a single satellite above the Mediterranean. Keep the coastlines transparent and the gap around the satellite clear. Use the supplied single-color silhouette on small surfaces.

In the app, Earth uses the Material primary color and the satellite uses tertiary. Alpine is the default. Choose Solstice or, on Android 12 and newer, Device colors in **Settings → Appearance**. The splash screen and widget follow the system. The launcher controls [themed icons](https://developer.android.com/develop/ui/compose/system/icon_design_adaptive) separately. The standard icon is mint and lime on evergreen.

[Natural Earth](https://www.naturalearthdata.com/downloads/110m-physical-vectors/110m-land/) supplies the public-domain land data used by the app and banner.

## Regenerate the artwork

The renderer reads the vector mark and the app’s projected globe points. It embeds the actual screenshots in the promotional SVG files. Keep videos, exported artwork and the ZIP outside the source repository. Use a disposable network with fictional names for every capture.

From the repository root, install the renderer in an isolated folder. Use Node.js, and Helvetica Neue or Arial.

```sh
studio="$(mktemp -d)"
npm install --prefix "$studio" --no-audit --no-fund @resvg/resvg-js@2.6.2
export NODE_PATH="$studio/node_modules"
node docs/brand/render.cjs --android
node docs/brand/render.cjs ../Waymesh-Android
(cd ../Waymesh-Android && zip -qr Waymesh-Press-Kit.zip Waymesh-Press-Kit -x '*.DS_Store')
```

Supply `Waymesh-Android.mp4` and eight 1080 × 2400 captures in the input directory. Name them `Waymesh-light.png`, `Waymesh-dark.png`, `Waymesh-device.png`, `Waymesh-ping.png`, `Waymesh-places.png`, `Waymesh-rule.png`, `Waymesh-settings.png` and `Waymesh-appearance.png`.

Run the Android option after changing [mark.svg](mark.svg). Keep the two filled paths in order, Earth first and satellite second, in the 66-unit viewport. Use absolute or relative SVG path commands supported by VectorDrawable. This step regenerates the two Compose layers, the status and Quick Settings masks, the adaptive icon and splash vectors, TV banner, store icon, feature graphic and repository banner. The launcher uses the same opaque foreground as its monochrome mask. The 51 dp globe fits in the 66 dp adaptive safe area.

The export command refreshes the README header, store listing images and a separate press kit with editable SVGs, PNGs, copy and video. Check text widths if the installed fonts differ.

## README motion

Run `node docs/brand/render.cjs --readme` with the same dependencies to rebuild the animated banner. It uses the same globe, paths and wordmark as the static image. The dots travel only when the viewer allows motion. Both animated images have static alternatives.

The controls preview uses the silent middle section of the [tour](https://github.com/mako-code/waymesh/releases/download/v1.0.1/Waymesh-tour.mp4). From the repository root, with the video in the current directory and FFmpeg and WebP tools installed, run the following.

```sh
frames="$(mktemp -d)"
ffmpeg -v error -ss 9.84 -i Waymesh-tour.mp4 -t 15.36 -vf 'fps=12.5,scale=768:432:flags=lanczos' -an "$frames/%03d.png"
img2webp -loop 0 -lossy -q 70 -m 5 -d 80 "$frames/"*.png -o docs/images/controls.webp
```

## App colors

Alpine and Device colors use the Android color roles in `Theme.kt`. Solstice has its own light and dark roles in `PaletteColors.kt`. Check the swatches and text contrast in both modes and run `cd android && ./gradlew testDebugUnitTest --tests '*PaletteTest'` after editing them. The Appearance examples in the README use the Android emulator. Device colors vary with the system palette.
