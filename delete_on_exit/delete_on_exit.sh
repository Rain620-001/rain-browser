#!/bin/bash
# Rain Browser: Exit, and deleting browsing data on exit. Sourced by patch.sh from chromium/src.

mkdir -p chrome/android/java/src/org/chromium/chrome/browser/rain
cp $SCRIPT_DIR/delete_on_exit/RainExit.java chrome/android/java/src/org/chromium/chrome/browser/rain/
python3 $SCRIPT_DIR/delete_on_exit/delete_on_exit.py || exit 1
