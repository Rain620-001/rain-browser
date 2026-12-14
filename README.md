# Rain Browser for Android

[![Stars](https://img.shields.io/github/stars/Rain620-001/rain-browser?label=Stars&logo=GitHub)](https://github.com/Rain620-001/rain-browser)
[![GitHub](https://img.shields.io/github/downloads/Rain620-001/rain-browser/total?label=GitHub&logo=GitHub)](https://github.com/Rain620-001/rain-browser/releases)
[![license](https://img.shields.io/badge/License-GPLv2-blue.svg)](https://github.com/Rain620-001/rain-browser/blob/main/LICENSE)
[![build](https://img.shields.io/github/actions/workflow/status/Rain620-001/rain-browser/build.yml)](https://github.com/Rain620-001/rain-browser/actions/workflows/build.yml)
[![release](https://img.shields.io/github/v/release/Rain620-001/rain-browser)](https://github.com/Rain620-001/rain-browser/releases)

A secure and fully open-source, Chromium-based web browser with support for extensions, based on [Vanadium](https://github.com/GrapheneOS/Vanadium) by [GrapheneOS](https://github.com/GrapheneOS). Rain Browser is a fork of [Titanium Browser for Android](https://github.com/jqssun/android-titanium-browser) by [jqssun](https://github.com/jqssun). To maintain a fast and native experience for everyone, advanced features are modularized into [**Titanium Extension for Android**](https://github.com/jqssun/android-titanium-extension) by jqssun, which is bundled with the browser.

For the latest builds, see [**Releases**](https://github.com/Rain620-001/rain-browser/releases/latest).

[<img height="48" alt="Get it on GitHub" src="https://img.shields.io/badge/Get_it_on-GitHub-181717?style=for-the-badge&logo=github">](https://github.com/Rain620-001/rain-browser/releases/latest)

<img alt="Rain Browser for Android" src="fastlane/metadata/android/en-US/images/phoneScreenshots/1.png" />

## Usage

### Installing Extensions

You can install extensions from the following sources:
- [Chrome Web Store (Recommended)](https://chromewebstore.google.com/)
- [Opera Add-ons](https://addons.opera.com/)
- [Microsoft Edge Add-ons](https://microsoftedge.microsoft.com/addons/)

You can also install from local CRX (or ZIP) file in the options page of the built-in [**Titanium Extension for Android**](https://github.com/jqssun/android-titanium-extension). 

Additionally, you can load an unpacked extension manually for testing purposes by navigating to [`chrome://extensions`](chrome://extensions). Enable **Developer mode**, select **Load unpacked**, and choose the folder containing the extension in the Storage Access Framework (SAF) picker. It may take a moment for the extension to load. After that, the browser starts the extension from a saved copy of its manifest instead of reading the folder at every launch. If you edit the extension's files, select **Reload** on its card in `chrome://extensions`.

### Using Extensions

To run an extension in Incognito (OTR) mode, go to **Manage extensions**, find the extension you want to use in Incognito mode, select **Details**, and turn on **Allow in Incognito**.

For advanced features including external download manager, enhanced dark mode, and additional privacy options, you can use the built-in [**Titanium Extension for Android**](https://github.com/jqssun/android-titanium-extension).

### External Download Manager

To send downloads to another app, such as Free Download Manager, ADM or 1DM, use the menu button <kbd>⋮</kbd>, then select **Settings**, **Downloads**, **External download manager**. Pick an app, or **Ask every time** to choose on each download. Apps marked **(share link)** only accept the link as shared text.

Rain Browser passes the link, file name, user agent, referrer and, if **Send cookies to download manager** is on, the site's cookies. Cookies are needed for downloads from sites you are signed in to, and the chosen app can read them. Incognito downloads, `blob:` and `data:` links, and extension (`.crx`) files are always downloaded by the browser. If the chosen app is uninstalled, downloads go back to the browser.

### Keep Site Data

Normally the browser decides which sites may keep their saved data when the device is low on space: only installed, bookmarked or often-used sites are protected. To protect every site, use the menu button <kbd>⋮</kbd>, then select **Settings**, **Site settings**, and turn on **Keep site data** at the bottom. Sites that ask (with `navigator.storage.persist()`) are then told their data is kept until you clear it yourself. Turn it off to go back to the browser's choice.

### New Tab Page Background

To use your own picture, GIF or video behind the new tab page, use the menu button <kbd>⋮</kbd>, then select **Settings**, **Homepage**, **New tab page background**. After choosing a file, move and resize the frame to pick the part to show, then select **Set background**. Open new tab pages change right away. Select the same setting again to choose another file or remove the background.

GIFs and videos are turned into a silent, looping video at up to 20 frames per second, and scaled down to 480p when the chosen part is 720p or larger. Only the first 60 seconds are used. The video only plays while the new tab page is on screen.

### Downloading Videos

Long-press a video and select **Download video**. This also works when the player covers the video with its own controls. A video that plays a single file is downloaded like any other file.

Most sites stream videos in pieces instead (HLS or DASH), which a normal download can't save. For those, Rain Browser looks at the streams the page has loaded, asks which quality to save if there are several, downloads all the pieces, merges the video and audio, and saves an MP4 (or WebM) in **Download/Rain**. Progress and a **Cancel** button are shown in a notification. Let the video play for a few seconds first so the page has loaded its stream.

Videos protected with DRM and live streams can't be downloaded. Some sites, such as YouTube, use their own streaming format, so their videos can't be found either. Downloads stop if Android closes the browser in the background.

### Debug URLs

To view and access the debug URLs, use [`chrome://chrome-urls`](chrome://chrome-urls). For **Experiments**, use [`chrome://flags`](chrome://flags).

### WebRTC IP Policy

The option is available by using the menu button <kbd>⋮</kbd> in the top right corner, then selecting **Settings**, **Privacy and security**. If you experience issues with WebRTC due to IPs being shielded by default (e.g. [Discord Voice](https://discord.com/blog/how-discord-handles-two-and-half-million-concurrent-voice-users-using-webrtc)), try changing it to **Default public interface only**, or **Default**.

## Implementation

> [!WARNING]
> [Rain Browser for Android](#rain-browser-for-android) only attempts to improve security and privacy where possible. For better protection on Android, you should instead use [GrapheneOS](https://grapheneos.org) with [Vanadium](https://vanadium.app), which additionally integrates patches into Android System WebView and provides significant kernel and memory management hardening on the OS level.

```mermaid
---
config:
  layout: dagre
---
flowchart TD
 subgraph s1["Additional Patches"]
        n5["Feature Overrides"]
        n6["UI Overrides"]
        n7["Manifest V2 + Secure Off Store Install Support"]
        n8["Miscellaneous Fixes + Improvements"]
  end
 subgraph s2["Vanadium"]
        n9["Generic Patches<small><br>patches/*.patch</small>"]
        n10["Subprojects Patches<small><br>subprojects_patches/**/*.patch</small>"]
  end
 subgraph s3["Rain Browser for Android"]
        n11["GN Build Configuration<small><br>args.gn</small>"]
        n12["Signed Release"]
  end
    n1["Chromium"] --> s1 & s2
    n5 --> n6
    n6 --> n7
    n7 --> n8
    s1 --> s3
    s2 --> s3
    n11 --> n12
    n5@{ shape: subproc}
    n6@{ shape: subproc}
    n7@{ shape: subproc}
    n8@{ shape: subproc}
    n9@{ shape: subproc}
    n10@{ shape: subproc}
    n11@{ shape: subproc}
    n12@{ shape: subproc}
    n1@{ shape: rounded}
    classDef Aqua stroke-width:1px, stroke-dasharray:none, stroke:#46EDC8, fill:#DEFFF8, color:#378E7A
    style n5 stroke:#FF6D00
    style n7 stroke:#FF6D00
```

## Building

All releases are built using [Actions](https://github.com/Rain620-001/rain-browser/actions). Current releases can also be attested using [GitHub CLI](https://github.com/cli/cli).

```shell
gh attestation verify *.apk -R Rain620-001/rain-browser
```

This repository provides the build script to compile on the latest Ubuntu, and may also work with other Linux distributions.

To build these releases yourself via CI (e.g. GitHub Actions), fork this repository. Supply your `base64` encoded `keystore.jks` and `local.properties` (containing `keyAlias`, `keyPassword` and `storePassword`) to [**Repository secrets**](https://github.com/Rain620-001/rain-browser/blob/main/.github/workflows/build.yml#L49-L50) under **Settings** > **Secrets and variables** > **Actions**. To generate a release, go to **Actions**, select **Build**, and select **Run workflow**. Under **Runner**, you can either use a GitHub-hosted runner by entering `ubuntu-latest`, or `self-hosted` for your own hardware.

## Credits

Rain Browser is forked from [Titanium Browser for Android](https://github.com/jqssun/android-titanium-browser) by [jqssun](https://github.com/jqssun). This project would not have been possible without that work, without the huge community contributions from [Vanadium](https://github.com/GrapheneOS/Vanadium), and without the privacy-focused, open-source approach shared by various other Chromium projects. All credit goes to the original authors and contributors.
