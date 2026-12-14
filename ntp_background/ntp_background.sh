#!/bin/bash
# Rain Browser: picture, GIF or video background for the new tab page (Settings > Homepage).
# Sourced by patch.sh from chromium/src. The Java files go next to FeedSurfaceCoordinator.java;
# ntp_background.py wires them into the build, the new tab page, the settings page and the
# manifest.

cp $SCRIPT_DIR/ntp_background/RainNtpBackground.java chrome/android/feed/core/java/src/org/chromium/chrome/browser/feed/
cp $SCRIPT_DIR/ntp_background/RainNtpBackgroundActivity.java chrome/android/feed/core/java/src/org/chromium/chrome/browser/feed/
python3 $SCRIPT_DIR/ntp_background/ntp_background.py || exit 1
