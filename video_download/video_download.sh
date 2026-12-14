#!/bin/bash
# "Download video" for every video, including streamed ones (see video_download.py).
# Run from chromium/src (patch.sh sources it).

CM=chrome/android/java/src/org/chromium/chrome/browser/contextmenu
cp $SCRIPT_DIR/video_download/RainMediaSniffer.java $CM/
cp $SCRIPT_DIR/video_download/RainVideoDownloader.java $CM/
cp $SCRIPT_DIR/video_download/rain_media_sniffer_android.cc chrome/browser/android/
python3 $SCRIPT_DIR/video_download/video_download.py || exit 1
