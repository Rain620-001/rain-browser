// Rain Browser: the video and audio requests a tab has made (see
// rain_media_sniffer_android.cc). video_download.sh copies this file to
// chrome/android/java/src/org/chromium/chrome/browser/contextmenu/.

package org.chromium.chrome.browser.contextmenu;

import org.jni_zero.JniType;
import org.jni_zero.NativeMethods;

import org.chromium.content_public.browser.WebContents;

import java.util.ArrayList;
import java.util.List;

/** Reads the playlists and media files a page loaded. */
public final class RainMediaSniffer {
    /** One request: "hls", "dash" or "media". */
    public static final class Request {
        public final String kind;
        public final String mime;
        public final long bytes;
        public final String frameUrl;
        public final String url;

        Request(String kind, String mime, long bytes, String frameUrl, String url) {
            this.kind = kind;
            this.mime = mime;
            this.bytes = bytes;
            this.frameUrl = frameUrl;
            this.url = url;
        }
    }

    private RainMediaSniffer() {}

    /** The requests of the page in {@code webContents}, newest first. Call on the UI thread. */
    public static List<Request> getRequests(WebContents webContents) {
        List<Request> result = new ArrayList<>();
        if (webContents == null || webContents.isDestroyed()) return result;
        String dump;
        try {
            dump = RainMediaSnifferJni.get().getRequests(webContents);
        } catch (Throwable t) {
            return result;
        }
        if (dump == null || dump.isEmpty()) return result;
        for (String line : dump.split("\n")) {
            String[] f = line.split("\t", -1);
            if (f.length < 5) continue;
            long bytes = 0;
            try {
                bytes = Long.parseLong(f[2]);
            } catch (NumberFormatException e) {
                // Keep 0.
            }
            result.add(0, new Request(f[0], f[1], bytes, f[3], f[4]));
        }
        return result;
    }

    @NativeMethods
    interface Natives {
        @JniType("std::string")
        String getRequests(WebContents webContents);
    }
}
