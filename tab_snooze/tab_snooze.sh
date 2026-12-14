#!/bin/bash
# Rain Browser: snoozing tabs to save memory. Sourced by patch.sh from chromium/src.

mkdir -p chrome/android/java/src/org/chromium/chrome/browser/rain
cp $SCRIPT_DIR/tab_snooze/RainTabSnoozer.java chrome/android/java/src/org/chromium/chrome/browser/rain/
python3 $SCRIPT_DIR/tab_snooze/tab_snooze.py || exit 1
