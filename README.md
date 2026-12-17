# Bonsai Room

Image generation on an Android phone, offline: one download, then it works with the network off.
Text prompt in, picture out, on the phone's own GPU. No account, no API key, nothing uploaded.

<img width="390" height="866" alt="Bonsai Room before the model is downloaded: the size of the download and one button" src="docs/screenshots/01-download.png">

**Status: experimental, first trial.** The model runs, but nothing here has been tried on a phone
yet - it was built and checked on a desktop browser. Read "What is honest about it" before judging a
result.

## The model

Bonsai Image 4B (PrismML), ternary 2-bit, Apache 2.0, run through
[Diffusers.js](https://github.com/huggingface/diffusers.js) on WebGPU.

- **Download: 3.90 GB.** A Qwen3-4B text encoder at 4-bit (2.26 GB), the diffusion transformer
  (1.43 GB), and the VAE (0.17 GB).
- **It is downloaded once.** The weights go into the app's private files storage, never its cache,
  and the folder name carries no version. An update finds them, skips the download and says so on
  screen. Nothing can re-download them because of a version bump or a moved path.
- **Generation needs no connection.** The weights are served to the page from the phone, and the
  WebGPU kernels ship inside the APK, so nothing is fetched while a picture is being made.

## What it does

- **One prompt, one to three pictures.** Type something simple, pick 512 or 768 pixels, and it
  makes up to three images from that prompt so you can pick the one that worked.
- **Every result is kept.** Pictures are saved into the app's own gallery as they finish, so a good
  one is not lost when you try again. Nothing is overwritten and nothing is deleted for you.
- **Save to Downloads.** Any picture can be copied into the phone's Downloads with one tap.
- **It says what it is doing.** The screen shows the stage, the step, and how long the last run took,
  and it is honest that this is something you start and wait for.

## What is honest about it

- **It is slow.** The reference timings are from desktop GPUs. On a phone expect minutes per picture,
  not seconds, and the first run after opening the app is slower still while the weights go up to the
  GPU.
- **One subject at a time.** The 2-bit quantisation costs the model its compositional accuracy: a
  single subject, its colour and the light come out well, while counting, exact positions and two
  objects interacting get muddled. Ask for one clear thing per picture and build the image up in
  steps.
- **Text-to-image only.** This pipeline takes a prompt, not an image: there is no image-to-image and
  no inpainting in this build, because Diffusers.js does not expose an image input for this model.
- **Space.** The first run needs room for the weights plus the browser's own copy of them, so keep
  roughly 8 GB free until it has run once.
- **One permission, once.** INTERNET, for the download only.

## When something fails

The error card has a details button. It opens a panel showing every request the loader made: the URL,
the method, the status, the raw response headers, the byte range if it was a ranged request, and the
file it was reading, plus the failure and its stack. The panel copies as plain text, so a report can
be pasted instead of photographed.

## Install

Download `Bonsai-Room.apk` from the latest release and open it from Downloads. Android 10 or later,
and a WebView new enough to have WebGPU (157 or newer; update Android System WebView from Play Store
if the app says it is missing).

## Build

The page is bundled with esbuild; the APK is a WebView shell that serves the model out of private
storage.

```bash
npm ci
npm run kernels   # downloads the pinned WebGPU kernels into web/kernels (about 34 MB)
npm run build     # build/index.html + build/kernels
```

Then assemble the APK with Android Build Tools 34:

```bash
ANDROID_BUILD_TOOLS=$ANDROID_HOME/build-tools/34.0.0 \
ANDROID_JAR=$ANDROID_HOME/platforms/android-34/android.jar \
KEYSTORE_PATH=/path/to/keystore.p12 KEYSTORE_PASSWORD=... KEY_PASSWORD=... \
bash native/build.sh
```

`native/build.sh` refuses to finish unless the APK declares exactly the INTERNET permission, and
prints the signer certificate so a build can be checked against the published one.

## Layout

```
web/app.js        the whole interface: download state, prompt, generation, gallery
web/kernels/      the WebGPU kernels Diffusers.js pins, fetched once by npm run kernels
native/           WebView shell, the model downloader and store, the loopback HTTP server, APK script
```

## Licence

MIT for this app, see [LICENSE](LICENSE). The model is Apache 2.0 (PrismML Bonsai Image 4B),
Diffusers.js is Apache 2.0, and the kernels are Apache 2.0; the Qwen3-4B text encoder inside the
model carries its own Apache 2.0 licence.
