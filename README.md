# JAN Manager

Decompile an Android APK into its **original files and folders**, edit them, and **compile** back to an installable APK. An Android app (WebView shell) talks to a small cloud server that does the work. By Jan Tech.

## What you get when you decompile

```
LudoLeague/
  AndroidManifest.xml   readable manifest
  java/                 decompiled app code (JADX) — close to the original, not letter-for-letter
  assets/               original files, byte-for-byte (the web app in Ludo League)
  lib/ kotlin/ …        any other original files
  .jan/                 original.apk + hashes (needed by Compile — keep it)
```
No `res/`, no `smali/`, no `.dex`.

## Compile

Starts from the original APK and applies every change you made to the original files (modified / added / deleted), removes the old signature, zip-aligns and signs. **Edits to `AndroidManifest.xml` and `java/` are detected and reported but not compiled yet.**
Rebuilt APKs are signed with the server's key (set `JANM_KEYSTORE_B64`, `JANM_KEYSTORE_PASS`, `JANM_KEY_ALIAS` to use your own, e.g. so updates install over the original).

## Run

```bash
npm test
JANM_TOKEN=long-random node src/server.js     # needs: unzip, zip, jadx, apksigner, zipalign, a JRE
```
or `docker build -t jan-manager . && docker run -p 8788:8788 -e JANM_TOKEN=… -e PORT=8788 jan-manager`.

Render: `render.yaml` (Docker, free plan). Env: `JANM_TOKEN`, optional `JANM_MAX_MB` (default 150).

## Safety
Token auth with lockout, zip-slip / absolute-path rejection, upload size cap, one job at a time, files auto-deleted after 1 hour, download links are unguessable 192-bit ids. Only decompile apps you own or have permission to modify.
