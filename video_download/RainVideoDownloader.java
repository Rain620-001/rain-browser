// Rain Browser: "Download video" for videos that are streamed in pieces.
//
// A normal download only works when a <video> plays one file. Most sites stream
// instead: an HLS (.m3u8) or DASH (.mpd) playlist of short pieces, or separate
// video and audio files fetched in ranges, played through a blob: address. This
// finds the streams the page loaded (RainMediaSniffer), lets the user pick a
// quality, downloads every piece, decrypts AES-128 HLS, merges video and audio
// into one MP4 (or WebM) and saves it in Download/Rain. DRM-protected videos and
// live streams are refused. video_download.sh copies this file to
// chrome/android/java/src/org/chromium/chrome/browser/contextmenu/.

package org.chromium.chrome.browser.contextmenu;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;
import android.util.Xml;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

import org.xmlpull.v1.XmlPullParser;

import org.chromium.base.ContextUtils;
import org.chromium.chrome.browser.content.ContentUtils;
import org.chromium.chrome.browser.ui.appmenu.AppMenuItemProperties;
import org.chromium.components.browser_ui.styles.SemanticColorUtils;
import org.chromium.components.embedder_support.contextmenu.ContextMenuParams;
import org.chromium.components.embedder_support.util.UrlUtilities;
import org.chromium.content_public.browser.WebContents;
import org.chromium.ui.modelutil.MVCListAdapter.ListItem;
import org.chromium.url.GURL;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Finds, downloads and saves streamed videos. */
public final class RainVideoDownloader {
    private static final String TAG = "RainVideoDl";
    private static final String CHANNEL_ID = "rain_video_downloads";
    private static final String NOTIFICATION_TAG = "rain_video_download";
    private static final String ACTION_CANCEL = "app.rain.browser.RAIN_CANCEL_VIDEO_DOWNLOAD";
    private static final String EXTRA_ID = "rain_video_download_id";
    private static final String SAVE_FOLDER = Environment.DIRECTORY_DOWNLOADS + "/Rain";

    private static final int PROBE_BYTES = 768 * 1024;
    private static final int MAX_FILE_CANDIDATES = 8;
    private static final int MAX_OPTIONS = 12;
    private static final int PARALLEL_PIECES = 4;
    private static final int PIECE_WINDOW = 8;
    private static final int RETRIES = 3;
    private static final long MAX_PIECES = 100000;

    private static final Handler sUi = new Handler(Looper.getMainLooper());
    private static final AtomicInteger sNextId = new AtomicInteger(0x52a1);
    private static final Map<Integer, Job> sJobs = new ConcurrentHashMap<>();
    private static boolean sReceiverRegistered;

    private RainVideoDownloader() {}

    // ---------------------------------------------------------------------------------------
    // Entry points (UI thread).

    /** Whether "Download video" needs this downloader instead of a normal download. */
    public static boolean shouldHandle(ContextMenuParams params) {
        return !(params.canSaveMedia() && UrlUtilities.isDownloadableScheme(params.getSrcUrl()));
    }

    /** Starts finding the video the user long-pressed. */
    public static void start(
            Context context, WebContents webContents, ContextMenuParams params) {
        final Context app = context.getApplicationContext();
        if (params.isEncrypted()) {
            toast(app, "This video is protected (DRM), so it can't be downloaded.");
            return;
        }
        if (webContents == null || webContents.isDestroyed()) {
            toast(app, "Rain couldn't read this page.");
            return;
        }
        String src = params.getSrcUrl().isValid() ? params.getSrcUrl().getSpec() : "";
        String pageUrl = params.getPageUrl().isValid() ? params.getPageUrl().getSpec() : "";
        find(context, webContents, src, pageUrl);
    }

    /**
     * Whether the page in {@code webContents} loaded a video that "Download video" in the app
     * menu can find. Used for pages whose players replace the long-press menu with their own.
     */
    public static boolean pageHasVideo(WebContents webContents) {
        if (webContents == null || webContents.isDestroyed()) return false;
        return !collectCandidates("", "", RainMediaSniffer.getRequests(webContents)).isEmpty();
    }

    /** "Download video" in the app menu: finds the videos the current page loaded. */
    public static void startForPage(Context context, WebContents webContents) {
        final Context app = context.getApplicationContext();
        if (webContents == null || webContents.isDestroyed()) {
            toast(app, "Rain couldn't read this page.");
            return;
        }
        GURL url = webContents.getVisibleUrl();
        find(context, webContents, "", url != null && url.isValid() ? url.getSpec() : "");
    }

    /** Gives the app menu item its title and the color of the other menu icons. */
    public static ListItem labelMenuItem(ListItem item, Context context) {
        item.model.set(AppMenuItemProperties.TITLE, "Download video");
        Drawable icon = item.model.get(AppMenuItemProperties.ICON);
        if (icon != null) {
            icon = icon.mutate();
            icon.setTint(SemanticColorUtils.getDefaultIconColor(context));
            item.model.set(AppMenuItemProperties.ICON, icon);
        }
        return item;
    }

    private static void find(
            Context context, WebContents webContents, String src, String pageUrl) {
        final Context app = context.getApplicationContext();
        final String title = webContents.getTitle();
        final String userAgent = browserUserAgent();
        final List<Candidate> candidates =
                collectCandidates(src, pageUrl, RainMediaSniffer.getRequests(webContents));
        if (candidates.isEmpty()) {
            toast(app,
                    "Rain couldn't find this video's stream yet. Let it play for a few seconds, "
                            + "then try again.");
            return;
        }
        final Activity activity = ContextUtils.activityFromContext(context);
        toast(app, "Looking for the video…");
        new Thread(
                        () -> {
                            Net net = new Net(userAgent);
                            Analysis analysis = analyze(net, candidates);
                            sUi.post(() -> choose(activity, app, analysis, title, userAgent));
                        },
                        "RainVideoFind")
                .start();
    }

    private static void choose(
            Activity activity, Context app, Analysis analysis, String title, String userAgent) {
        List<Option> options = analysis.options;
        if (options.isEmpty()) {
            toast(app,
                    analysis.problem != null
                            ? analysis.problem
                            : "Rain couldn't find a downloadable stream for this video.");
            return;
        }
        if (options.size() == 1 || activity == null || activity.isFinishing()) {
            begin(app, options.get(0), title, userAgent);
            return;
        }
        String[] labels = new String[options.size()];
        for (int i = 0; i < labels.length; i++) labels[i] = options.get(i).label;
        try {
            new AlertDialog.Builder(activity)
                    .setTitle("Download video")
                    .setItems(labels, (d, which) -> begin(app, options.get(which), title, userAgent))
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
        } catch (RuntimeException e) {
            begin(app, options.get(0), title, userAgent);
        }
    }

    private static void begin(Context app, Option option, String title, String userAgent) {
        registerCancelReceiver(app);
        int id = sNextId.incrementAndGet();
        Job job = new Job(id, app, option, title, userAgent);
        sJobs.put(id, job);
        toast(app, "Downloading video. Follow it in your notifications.");
        new Thread(job, "RainVideoDownload").start();
    }

    private static String browserUserAgent() {
        try {
            return ContentUtils.getBrowserUserAgent();
        } catch (Throwable t) {
            return null;
        }
    }

    private static void toast(Context app, String text) {
        sUi.post(() -> Toast.makeText(app, text, Toast.LENGTH_LONG).show());
    }

    private static void registerCancelReceiver(Context app) {
        if (sReceiverRegistered) return;
        sReceiverRegistered = true;
        BroadcastReceiver receiver =
                new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context context, Intent intent) {
                        Job job = sJobs.get(intent.getIntExtra(EXTRA_ID, -1));
                        if (job != null) job.cancelled = true;
                    }
                };
        try {
            ContextUtils.registerNonExportedBroadcastReceiver(
                    app, receiver, new IntentFilter(ACTION_CANCEL));
        } catch (RuntimeException e) {
            Log.w(TAG, "Cancel receiver not registered", e);
        }
    }

    // ---------------------------------------------------------------------------------------
    // Candidates: streams the page loaded.

    private static final class Candidate {
        final String kind; // "hls", "dash" or "media"
        final String url;
        final String referer;
        long bytes;

        Candidate(String kind, String url, String referer, long bytes) {
            this.kind = kind;
            this.url = url;
            this.referer = referer;
            this.bytes = bytes;
        }
    }

    private static List<Candidate> collectCandidates(
            String src, String pageUrl, List<RainMediaSniffer.Request> requests) {
        List<Candidate> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (isHttp(src)) {
            result.add(new Candidate(kindOfUrl(src), src, pageUrl, 0));
            seen.add(src);
        }
        // Playlists, newest first: the video being watched loaded the last one.
        for (RainMediaSniffer.Request r : requests) {
            if (!"hls".equals(r.kind) && !"dash".equals(r.kind)) continue;
            if (!seen.add(r.url)) continue;
            result.add(new Candidate(r.kind, r.url, refererFor(r, pageUrl), r.bytes));
        }
        // Whole files, or files fetched in ranges (the range parameters are dropped so the
        // whole file is downloaded). Pieces of a playlist are skipped.
        LinkedHashMap<String, Candidate> files = new LinkedHashMap<>();
        for (RainMediaSniffer.Request r : requests) {
            if (!"media".equals(r.kind)) continue;
            String path = pathOf(r.url);
            if (path.endsWith(".ts") || path.endsWith(".m4s") || path.endsWith(".aac")) continue;
            String whole = stripRangeParams(r.url);
            Candidate c = files.get(whole);
            if (c == null) {
                files.put(whole, new Candidate("media", whole, refererFor(r, pageUrl), r.bytes));
            } else {
                c.bytes += r.bytes;
            }
        }
        // Many different files are pieces of a stream, not whole videos.
        if (files.size() <= MAX_FILE_CANDIDATES) {
            for (Candidate c : files.values()) {
                if (seen.add(c.url)) result.add(c);
            }
        }
        return result;
    }

    private static String refererFor(RainMediaSniffer.Request r, String pageUrl) {
        return isHttp(r.frameUrl) ? r.frameUrl : pageUrl;
    }

    private static String kindOfUrl(String url) {
        String path = pathOf(url);
        if (path.endsWith(".m3u8") || path.endsWith(".m3u")) return "hls";
        if (path.endsWith(".mpd")) return "dash";
        return "media";
    }

    private static String pathOf(String url) {
        try {
            String path = Uri.parse(url).getPath();
            return path == null ? "" : path.toLowerCase(Locale.ROOT);
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static boolean isHttp(String url) {
        return url != null && (url.startsWith("http://") || url.startsWith("https://"));
    }

    private static final Set<String> RANGE_PARAMS =
            new HashSet<>(
                    java.util.Arrays.asList(
                            "bytestart", "byteend", "range", "rn", "rbuf", "start_byte",
                            "end_byte"));

    /** Drops query parameters that ask for part of a file, keeping the rest byte for byte. */
    private static String stripRangeParams(String url) {
        int q = url.indexOf('?');
        if (q < 0) return url;
        int hash = url.indexOf('#', q);
        String query = hash < 0 ? url.substring(q + 1) : url.substring(q + 1, hash);
        StringBuilder kept = new StringBuilder();
        for (String part : query.split("&")) {
            if (part.isEmpty()) continue;
            int eq = part.indexOf('=');
            String key = (eq < 0 ? part : part.substring(0, eq)).toLowerCase(Locale.ROOT);
            if (RANGE_PARAMS.contains(key)) continue;
            if (kept.length() > 0) kept.append('&');
            kept.append(part);
        }
        String base = url.substring(0, q);
        return kept.length() == 0 ? base : base + "?" + kept;
    }

    // ---------------------------------------------------------------------------------------
    // Analysis: turns candidates into downloadable choices (background thread).

    /** A segment: one piece of a stream (or a part of a file). */
    private static final class Piece {
        final String url;
        final long offset; // -1: whole resource
        final long length;
        final String keyUrl; // AES-128 key, or null
        final byte[] iv;

        Piece(String url, long offset, long length, String keyUrl, byte[] iv) {
            this.url = url;
            this.offset = offset;
            this.length = length;
            this.keyUrl = keyUrl;
            this.iv = iv;
        }
    }

    /** One track to download: pieces of a playlist, or a single file. */
    private static final class Track {
        List<Piece> pieces; // null for a single file
        String fileUrl; // a whole file, or a playlist address resolved when downloading
        boolean hlsPlaylist;
        String referer;
    }

    private static final class Option {
        String label;
        int height;
        long bandwidth;
        Track video;
        Track audio; // null when the video track has its own sound
        boolean audioOnly;
    }

    private static final class Analysis {
        final List<Option> options = new ArrayList<>();
        String problem;
    }

    private static final class UserException extends IOException {
        UserException(String message) {
            super(message);
        }
    }

    private static Analysis analyze(Net net, List<Candidate> candidates) {
        Analysis analysis = new Analysis();
        List<Candidate> files = new ArrayList<>();
        Set<String> seenTracks = new HashSet<>();
        for (Candidate c : candidates) {
            try {
                if ("hls".equals(c.kind)) {
                    addHlsOptions(net, c, analysis, seenTracks);
                } else if ("dash".equals(c.kind)) {
                    addDashOptions(net, c, analysis, seenTracks);
                } else {
                    files.add(c);
                }
            } catch (UserException e) {
                analysis.problem = e.getMessage();
            } catch (Exception e) {
                Log.w(TAG, "Skipping " + c.url, e);
            }
            if (analysis.options.size() >= MAX_OPTIONS) break;
        }
        if (!files.isEmpty() && analysis.options.size() < MAX_OPTIONS) {
            try {
                addFileOptions(net, files, analysis);
            } catch (Exception e) {
                Log.w(TAG, "File probing failed", e);
            }
        }
        // Best quality first.
        Collections.sort(
                analysis.options,
                (a, b) -> {
                    if (a.audioOnly != b.audioOnly) return a.audioOnly ? 1 : -1;
                    if (a.height != b.height) return Integer.compare(b.height, a.height);
                    return Long.compare(b.bandwidth, a.bandwidth);
                });
        while (analysis.options.size() > MAX_OPTIONS) {
            analysis.options.remove(analysis.options.size() - 1);
        }
        return analysis;
    }

    private static String qualityLabel(int height, long bandwidth) {
        if (height > 0) return height + "p";
        if (bandwidth > 0) {
            return String.format(Locale.US, "%.1f Mbps", bandwidth / 1_000_000.0);
        }
        return "Video";
    }

    private static String hostOf(String url) {
        try {
            String host = Uri.parse(url).getHost();
            return host == null ? "" : host;
        } catch (RuntimeException e) {
            return "";
        }
    }

    // --- HLS -------------------------------------------------------------------------------

    private static final Pattern ATTR =
            Pattern.compile("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)");

    private static Map<String, String> attrs(String line) {
        Map<String, String> map = new HashMap<>();
        int colon = line.indexOf(':');
        if (colon < 0) return map;
        Matcher m = ATTR.matcher(line.substring(colon + 1));
        while (m.find()) {
            String v = m.group(2);
            if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
                v = v.substring(1, v.length() - 1);
            }
            map.put(m.group(1), v);
        }
        return map;
    }

    private static void addHlsOptions(
            Net net, Candidate c, Analysis analysis, Set<String> seenTracks) throws IOException {
        String text = net.fetchText(c.url, c.referer);
        if (!text.startsWith("#EXTM3U") && !text.contains("#EXTINF")) return;
        if (!text.contains("#EXT-X-STREAM-INF")) {
            // A media playlist: one quality. Check it can be downloaded.
            parseHlsMedia(text, c.url);
            if (!seenTracks.add(c.url)) return;
            Option o = new Option();
            o.video = hlsTrack(c.url, c.referer);
            o.label = "Video · " + hostOf(c.url);
            analysis.options.add(o);
            return;
        }
        // A master playlist: one choice per quality.
        Map<String, List<Map<String, String>>> audioGroups = new HashMap<>();
        String[] lines = text.split("\r?\n");
        for (String line : lines) {
            if (!line.startsWith("#EXT-X-MEDIA:")) continue;
            Map<String, String> a = attrs(line);
            if (!"AUDIO".equals(a.get("TYPE")) || a.get("URI") == null) continue;
            String group = a.get("GROUP-ID");
            List<Map<String, String>> list = audioGroups.get(group);
            if (list == null) {
                list = new ArrayList<>();
                audioGroups.put(group, list);
            }
            list.add(a);
        }
        for (int i = 0; i < lines.length; i++) {
            if (!lines[i].startsWith("#EXT-X-STREAM-INF:")) continue;
            Map<String, String> a = attrs(lines[i]);
            String uri = null;
            for (int j = i + 1; j < lines.length; j++) {
                String l = lines[j].trim();
                if (l.isEmpty() || l.startsWith("#")) continue;
                uri = l;
                break;
            }
            if (uri == null) continue;
            String variantUrl = resolve(c.url, uri);
            if (!seenTracks.add(variantUrl)) continue;
            Option o = new Option();
            o.bandwidth = parseLong(a.get("BANDWIDTH"), 0);
            String res = a.get("RESOLUTION");
            if (res != null && res.contains("x")) {
                o.height = (int) parseLong(res.substring(res.indexOf('x') + 1), 0);
            }
            o.video = hlsTrack(variantUrl, c.referer);
            List<Map<String, String>> group = audioGroups.get(a.get("AUDIO"));
            if (group != null && !group.isEmpty()) {
                Map<String, String> pick = group.get(0);
                for (Map<String, String> g : group) {
                    if ("YES".equals(g.get("DEFAULT"))) {
                        pick = g;
                        break;
                    }
                }
                o.audio = hlsTrack(resolve(c.url, pick.get("URI")), c.referer);
            }
            o.label = qualityLabel(o.height, o.bandwidth) + " · stream · " + hostOf(c.url);
            analysis.options.add(o);
        }
    }

    private static Track hlsTrack(String url, String referer) {
        Track t = new Track();
        t.fileUrl = url;
        t.hlsPlaylist = true;
        t.referer = referer;
        return t;
    }

    /** The pieces of an HLS media playlist, in order. */
    private static List<Piece> parseHlsMedia(String text, String playlistUrl) throws IOException {
        List<Piece> pieces = new ArrayList<>();
        long sequence = 0;
        String keyUrl = null;
        byte[] keyIv = null;
        String mapKey = null;
        long nextLength = -1;
        long nextOffset = -1;
        Map<String, Long> rangeEnds = new HashMap<>();
        boolean ended = false;
        boolean vod = false;
        long index = 0;
        for (String raw : text.split("\r?\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                sequence = parseLong(line.substring(line.indexOf(':') + 1), 0);
            } else if (line.startsWith("#EXT-X-ENDLIST")) {
                ended = true;
            } else if (line.startsWith("#EXT-X-PLAYLIST-TYPE:")) {
                vod = line.endsWith("VOD");
            } else if (line.startsWith("#EXT-X-KEY:")) {
                Map<String, String> a = attrs(line);
                String method = a.get("METHOD");
                String format = a.get("KEYFORMAT");
                if (method == null || "NONE".equals(method)) {
                    keyUrl = null;
                    keyIv = null;
                } else if ("AES-128".equals(method)
                        && (format == null || "identity".equals(format))
                        && a.get("URI") != null) {
                    keyUrl = resolve(playlistUrl, a.get("URI"));
                    keyIv = a.get("IV") != null ? parseIv(a.get("IV")) : null;
                } else {
                    throw new UserException(
                            "This video is protected (DRM), so it can't be downloaded.");
                }
            } else if (line.startsWith("#EXT-X-MAP:")) {
                Map<String, String> a = attrs(line);
                if (a.get("URI") == null) continue;
                String url = resolve(playlistUrl, a.get("URI"));
                long off = -1;
                long len = -1;
                String br = a.get("BYTERANGE");
                if (br != null) {
                    long[] r = parseByteRange(br, 0);
                    len = r[0];
                    off = r[1];
                }
                String key = url + "@" + off;
                if (!key.equals(mapKey)) {
                    mapKey = key;
                    pieces.add(new Piece(url, off, len, keyUrl, keyIv != null ? keyIv : new byte[16]));
                }
            } else if (line.startsWith("#EXT-X-BYTERANGE:")) {
                long[] r = parseByteRange(line.substring(line.indexOf(':') + 1), -1);
                nextLength = r[0];
                nextOffset = r[1];
            } else if (!line.startsWith("#")) {
                String url = resolve(playlistUrl, line);
                long off = -1;
                long len = -1;
                if (nextLength >= 0) {
                    len = nextLength;
                    off = nextOffset >= 0 ? nextOffset : rangeEnds.containsKey(url) ? rangeEnds.get(url) : 0;
                    rangeEnds.put(url, off + len);
                }
                byte[] iv = null;
                if (keyUrl != null) iv = keyIv != null ? keyIv : sequenceIv(sequence + index);
                pieces.add(new Piece(url, off, len, keyUrl, iv));
                nextLength = -1;
                nextOffset = -1;
                index++;
                if (pieces.size() > MAX_PIECES) throw new IOException("Too many pieces");
            }
        }
        if (!ended && !vod) {
            throw new UserException("This is a live stream, so it can't be downloaded.");
        }
        if (index == 0) throw new IOException("Empty playlist");
        return pieces;
    }

    /** {length, offset} from "length[@offset]"; offset is {@code defaultOffset} if missing. */
    private static long[] parseByteRange(String value, long defaultOffset) {
        String v = value.trim();
        int at = v.indexOf('@');
        if (at < 0) return new long[] {parseLong(v, 0), defaultOffset};
        return new long[] {parseLong(v.substring(0, at), 0), parseLong(v.substring(at + 1), 0)};
    }

    private static byte[] parseIv(String hex) {
        String h = hex.trim();
        if (h.startsWith("0x") || h.startsWith("0X")) h = h.substring(2);
        // Right-align to 32 hex digits (16 bytes).
        StringBuilder padded = new StringBuilder();
        for (int i = h.length(); i < 32; i++) padded.append('0');
        padded.append(h);
        String digits = padded.substring(padded.length() - 32);
        byte[] iv = new byte[16];
        for (int i = 0; i < 16; i++) {
            iv[i] = (byte) Integer.parseInt(digits.substring(2 * i, 2 * i + 2), 16);
        }
        return iv;
    }

    private static byte[] sequenceIv(long sequence) {
        byte[] iv = new byte[16];
        for (int i = 0; i < 8; i++) iv[15 - i] = (byte) (sequence >>> (8 * i));
        return iv;
    }

    // --- DASH ------------------------------------------------------------------------------

    /** A minimal XML element tree. */
    private static final class XNode {
        final String name;
        final Map<String, String> attrs = new HashMap<>();
        final List<XNode> kids = new ArrayList<>();
        final StringBuilder text = new StringBuilder();

        XNode(String name) {
            this.name = name;
        }

        String attr(String key) {
            return attrs.get(key);
        }

        XNode child(String n) {
            for (XNode k : kids) if (k.name.equals(n)) return k;
            return null;
        }

        List<XNode> children(String n) {
            List<XNode> list = new ArrayList<>();
            for (XNode k : kids) if (k.name.equals(n)) list.add(k);
            return list;
        }
    }

    private static String localName(String name) {
        int colon = name.indexOf(':');
        return colon < 0 ? name : name.substring(colon + 1);
    }

    private static XNode parseXml(String xml) throws Exception {
        XmlPullParser parser = Xml.newPullParser();
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false);
        parser.setInput(new StringReader(xml));
        ArrayDeque<XNode> stack = new ArrayDeque<>();
        XNode root = null;
        for (int e = parser.getEventType(); e != XmlPullParser.END_DOCUMENT; e = parser.next()) {
            if (e == XmlPullParser.START_TAG) {
                XNode n = new XNode(localName(parser.getName()));
                for (int i = 0; i < parser.getAttributeCount(); i++) {
                    n.attrs.put(localName(parser.getAttributeName(i)), parser.getAttributeValue(i));
                }
                if (stack.isEmpty()) {
                    root = n;
                } else {
                    stack.peek().kids.add(n);
                }
                stack.push(n);
            } else if (e == XmlPullParser.END_TAG) {
                if (!stack.isEmpty()) stack.pop();
            } else if (e == XmlPullParser.TEXT && !stack.isEmpty()) {
                stack.peek().text.append(parser.getText());
            }
        }
        return root;
    }

    private static String baseUrlOf(String parent, XNode node) {
        XNode base = node.child("BaseURL");
        if (base == null) return parent;
        String text = base.text.toString().trim();
        return text.isEmpty() ? parent : resolve(parent, text);
    }

    /** Seconds in an ISO 8601 duration like PT1H2M3.5S. */
    private static double parseDuration(String value) {
        if (value == null) return 0;
        Matcher m =
                Pattern.compile(
                                "P(?:(\\d+(?:\\.\\d+)?)D)?(?:T(?:(\\d+(?:\\.\\d+)?)H)?"
                                        + "(?:(\\d+(?:\\.\\d+)?)M)?(?:(\\d+(?:\\.\\d+)?)S)?)?")
                        .matcher(value.trim());
        if (!m.matches()) return 0;
        double s = 0;
        if (m.group(1) != null) s += Double.parseDouble(m.group(1)) * 86400;
        if (m.group(2) != null) s += Double.parseDouble(m.group(2)) * 3600;
        if (m.group(3) != null) s += Double.parseDouble(m.group(3)) * 60;
        if (m.group(4) != null) s += Double.parseDouble(m.group(4));
        return s;
    }

    private static final class DashRep {
        boolean video;
        int height;
        long bandwidth;
        String codecs = "";
        Track track;
    }

    private static void addDashOptions(
            Net net, Candidate c, Analysis analysis, Set<String> seenTracks) throws Exception {
        XNode mpd = parseXml(net.fetchText(c.url, c.referer));
        if (mpd == null || !"MPD".equals(mpd.name)) return;
        if ("dynamic".equals(mpd.attr("type"))) {
            throw new UserException("This is a live stream, so it can't be downloaded.");
        }
        XNode period = mpd.child("Period");
        if (period == null) return;
        double duration = parseDuration(period.attr("duration"));
        if (duration <= 0) duration = parseDuration(mpd.attr("mediaPresentationDuration"));
        String base = baseUrlOf(baseUrlOf(c.url, mpd), period);

        List<DashRep> videos = new ArrayList<>();
        List<DashRep> audios = new ArrayList<>();
        boolean sawProtected = false;
        for (XNode set : period.children("AdaptationSet")) {
            if (set.child("ContentProtection") != null) {
                sawProtected = true;
                continue;
            }
            String setBase = baseUrlOf(base, set);
            for (XNode rep : set.children("Representation")) {
                if (rep.child("ContentProtection") != null) {
                    sawProtected = true;
                    continue;
                }
                String mime = firstNonNull(rep.attr("mimeType"), set.attr("mimeType"), "");
                String type = firstNonNull(set.attr("contentType"), "");
                boolean isVideo = mime.startsWith("video/") || type.equals("video");
                boolean isAudio = mime.startsWith("audio/") || type.equals("audio");
                if (!isVideo && !isAudio) continue;
                DashRep r = new DashRep();
                r.video = isVideo;
                r.height = (int) parseLong(firstNonNull(rep.attr("height"), set.attr("height"), "0"), 0);
                r.bandwidth = parseLong(rep.attr("bandwidth"), 0);
                r.codecs = firstNonNull(rep.attr("codecs"), set.attr("codecs"), "");
                r.track = dashTrack(set, rep, baseUrlOf(setBase, rep), duration, c.referer);
                if (r.track == null) continue;
                (isVideo ? videos : audios).add(r);
            }
        }
        if (videos.isEmpty() && audios.isEmpty()) {
            if (sawProtected) {
                throw new UserException("This video is protected (DRM), so it can't be downloaded.");
            }
            return;
        }
        for (DashRep v : videos) {
            String key = c.url + "#" + v.height + "/" + v.bandwidth;
            if (!seenTracks.add(key)) continue;
            Option o = new Option();
            o.height = v.height;
            o.bandwidth = v.bandwidth;
            o.video = v.track;
            DashRep a = bestAudio(audios, v.codecs);
            if (a != null) o.audio = a.track;
            o.label = qualityLabel(v.height, v.bandwidth) + " · stream · " + hostOf(c.url);
            analysis.options.add(o);
        }
        if (videos.isEmpty()) {
            DashRep a = bestAudio(audios, "");
            Option o = new Option();
            o.audioOnly = true;
            o.video = a.track;
            o.label = "Audio only · " + hostOf(c.url);
            analysis.options.add(o);
        }
    }

    private static DashRep bestAudio(List<DashRep> audios, String videoCodecs) {
        boolean webm = videoCodecs.startsWith("vp8") || videoCodecs.startsWith("vp9")
                || videoCodecs.startsWith("vp09");
        DashRep best = null;
        DashRep bestMatching = null;
        for (DashRep a : audios) {
            boolean webmAudio = a.codecs.startsWith("opus") || a.codecs.startsWith("vorbis");
            if (best == null || a.bandwidth > best.bandwidth) best = a;
            if (webmAudio == webm && (bestMatching == null || a.bandwidth > bestMatching.bandwidth)) {
                bestMatching = a;
            }
        }
        return bestMatching != null ? bestMatching : best;
    }

    private static Track dashTrack(
            XNode set, XNode rep, String repBase, double duration, String referer) {
        Track t = new Track();
        t.referer = referer;
        XNode setTemplate = set.child("SegmentTemplate");
        XNode repTemplate = rep.child("SegmentTemplate");
        if (setTemplate != null || repTemplate != null) {
            t.pieces = templatePieces(setTemplate, repTemplate, rep, repBase, duration);
            return t.pieces == null || t.pieces.isEmpty() ? null : t;
        }
        XNode list = firstNonNull(rep.child("SegmentList"), set.child("SegmentList"), null);
        if (list != null) {
            t.pieces = new ArrayList<>();
            XNode init = list.child("Initialization");
            if (init != null) {
                t.pieces.add(rangePiece(
                        init.attr("sourceURL") != null ? resolve(repBase, init.attr("sourceURL")) : repBase,
                        init.attr("range")));
            }
            for (XNode s : list.children("SegmentURL")) {
                String media = s.attr("media");
                t.pieces.add(rangePiece(media != null ? resolve(repBase, media) : repBase, s.attr("mediaRange")));
            }
            return t.pieces.isEmpty() ? null : t;
        }
        // SegmentBase or a plain BaseURL: the representation is one whole file.
        if (!isHttp(repBase)) return null;
        t.fileUrl = repBase;
        return t;
    }

    private static Piece rangePiece(String url, String range) {
        if (range == null || !range.contains("-")) return new Piece(url, -1, -1, null, null);
        long start = parseLong(range.substring(0, range.indexOf('-')), 0);
        long end = parseLong(range.substring(range.indexOf('-') + 1), start);
        return new Piece(url, start, end - start + 1, null, null);
    }

    private static String templateAttr(XNode rep, XNode set, String key) {
        String v = rep != null ? rep.attr(key) : null;
        if (v == null && set != null) v = set.attr(key);
        return v;
    }

    private static List<Piece> templatePieces(
            XNode setT, XNode repT, XNode rep, String repBase, double duration) {
        String id = firstNonNull(rep.attr("id"), "");
        long bandwidth = parseLong(rep.attr("bandwidth"), 0);
        long timescale = parseLong(templateAttr(repT, setT, "timescale"), 1);
        if (timescale <= 0) timescale = 1;
        long startNumber = parseLong(templateAttr(repT, setT, "startNumber"), 1);
        long segDuration = parseLong(templateAttr(repT, setT, "duration"), 0);
        long offset = parseLong(templateAttr(repT, setT, "presentationTimeOffset"), 0);
        String init = templateAttr(repT, setT, "initialization");
        String media = templateAttr(repT, setT, "media");
        if (media == null) return null;
        List<Piece> pieces = new ArrayList<>();
        if (init != null) {
            pieces.add(new Piece(resolve(repBase, fill(init, id, 0, 0, bandwidth)), -1, -1, null, null));
        }
        XNode timeline = repT != null ? repT.child("SegmentTimeline") : null;
        if (timeline == null && setT != null) timeline = setT.child("SegmentTimeline");
        if (timeline != null) {
            long time = 0;
            long number = startNumber;
            long end = offset + (long) (duration * timescale);
            for (XNode s : timeline.children("S")) {
                if (s.attr("t") != null) time = parseLong(s.attr("t"), time);
                long d = parseLong(s.attr("d"), 0);
                long r = parseLong(s.attr("r"), 0);
                if (d <= 0) continue;
                if (r < 0) r = Math.max(0, (long) Math.ceil((end - time) / (double) d) - 1);
                for (long i = 0; i <= r; i++) {
                    pieces.add(new Piece(resolve(repBase, fill(media, id, number, time, bandwidth)), -1, -1, null, null));
                    time += d;
                    number++;
                    if (pieces.size() > MAX_PIECES) return null;
                }
            }
        } else if (segDuration > 0 && duration > 0) {
            long count = (long) Math.ceil(duration * timescale / segDuration);
            if (count > MAX_PIECES) return null;
            for (long i = 0; i < count; i++) {
                pieces.add(new Piece(
                        resolve(repBase, fill(media, id, startNumber + i, i * segDuration, bandwidth)),
                        -1, -1, null, null));
            }
        } else {
            return null;
        }
        return pieces;
    }

    private static final Pattern TEMPLATE_VAR =
            Pattern.compile("\\$(RepresentationID|Number|Time|Bandwidth|)(?:%0(\\d+)d)?\\$");

    private static String fill(String template, String id, long number, long time, long bandwidth) {
        Matcher m = TEMPLATE_VAR.matcher(template);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            String name = m.group(1);
            String value;
            if (name.isEmpty()) {
                value = "$";
            } else if (name.equals("RepresentationID")) {
                value = id;
            } else {
                long n = name.equals("Number") ? number : name.equals("Time") ? time : bandwidth;
                int width = m.group(2) != null ? Integer.parseInt(m.group(2)) : 0;
                value = width > 0 ? String.format(Locale.US, "%0" + width + "d", n) : Long.toString(n);
            }
            m.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        m.appendTail(out);
        return out.toString();
    }

    // --- Whole files -----------------------------------------------------------------------

    private static final class FileInfo {
        Candidate candidate;
        boolean known; // the start of the file could be read
        boolean hasVideo;
        boolean hasAudio;
        int height;
        long size = -1;
    }

    private static void addFileOptions(Net net, List<Candidate> files, Analysis analysis) {
        List<FileInfo> infos = new ArrayList<>();
        for (Candidate c : files) infos.add(probe(net, c));
        FileInfo bestAudio = null;
        for (FileInfo f : infos) {
            if (f.known && f.hasAudio && !f.hasVideo) {
                if (bestAudio == null || f.size > bestAudio.size) bestAudio = f;
            }
        }
        boolean anyVideo = false;
        for (FileInfo f : infos) {
            if (f.known && !f.hasVideo) continue;
            anyVideo = true;
            Option o = new Option();
            o.height = f.height;
            o.video = fileTrack(f.candidate);
            if (f.known && !f.hasAudio && bestAudio != null) o.audio = fileTrack(bestAudio.candidate);
            StringBuilder label = new StringBuilder(f.height > 0 ? f.height + "p" : "Video");
            label.append(" · file");
            if (f.size > 0) label.append(" · ").append(formatSize(f.size));
            if (o.audio != null) label.append(" + audio");
            o.label = label.toString();
            analysis.options.add(o);
        }
        if (!anyVideo && bestAudio != null) {
            Option o = new Option();
            o.audioOnly = true;
            o.video = fileTrack(bestAudio.candidate);
            o.label = "Audio only · file" + (bestAudio.size > 0 ? " · " + formatSize(bestAudio.size) : "");
            analysis.options.add(o);
        }
    }

    private static Track fileTrack(Candidate c) {
        Track t = new Track();
        t.fileUrl = c.url;
        t.referer = c.referer;
        return t;
    }

    /** Reads the start of a file to see its tracks and size. */
    private static FileInfo probe(Net net, Candidate c) {
        FileInfo info = new FileInfo();
        info.candidate = c;
        File tmp = null;
        MediaExtractor extractor = null;
        try {
            tmp = File.createTempFile("rain-probe", ".bin");
            HttpURLConnection conn = net.open(c.url, c.referer, 0, PROBE_BYTES);
            try {
                info.size = totalSize(conn);
                try (InputStream in = conn.getInputStream();
                        OutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[64 * 1024];
                    int total = 0;
                    int n;
                    while (total < PROBE_BYTES && (n = in.read(buf, 0, Math.min(buf.length, PROBE_BYTES - total))) > 0) {
                        out.write(buf, 0, n);
                        total += n;
                    }
                }
            } finally {
                conn.disconnect();
            }
            extractor = new MediaExtractor();
            extractor.setDataSource(tmp.getPath());
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime == null) continue;
                if (mime.startsWith("video/")) {
                    info.hasVideo = true;
                    if (f.containsKey(MediaFormat.KEY_HEIGHT) && f.containsKey(MediaFormat.KEY_WIDTH)) {
                        info.height = Math.min(f.getInteger(MediaFormat.KEY_HEIGHT), f.getInteger(MediaFormat.KEY_WIDTH));
                    }
                } else if (mime.startsWith("audio/")) {
                    info.hasAudio = true;
                }
            }
            info.known = info.hasVideo || info.hasAudio;
        } catch (Exception e) {
            Log.i(TAG, "Couldn't read the start of " + c.url + ": " + e);
        } finally {
            if (extractor != null) extractor.release();
            if (tmp != null) tmp.delete();
        }
        return info;
    }

    private static long totalSize(HttpURLConnection conn) {
        String range = conn.getHeaderField("Content-Range");
        if (range != null && range.contains("/")) {
            return parseLong(range.substring(range.lastIndexOf('/') + 1), -1);
        }
        try {
            if (conn.getResponseCode() == 200) return conn.getContentLengthLong();
        } catch (IOException e) {
            // Unknown.
        }
        return -1;
    }

    private static String formatSize(long bytes) {
        if (bytes >= 1024L * 1024 * 1024) {
            return String.format(Locale.US, "%.1f GB", bytes / (1024.0 * 1024 * 1024));
        }
        return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024));
    }

    // ---------------------------------------------------------------------------------------
    // Network.

    private static final class Net {
        final String userAgent;
        final Map<String, byte[]> keys = new ConcurrentHashMap<>();

        Net(String userAgent) {
            this.userAgent = userAgent;
        }

        /** Opens {@code url}; {@code offset} >= 0 asks for a range. Follows redirects. */
        HttpURLConnection open(String url, String referer, long offset, long length)
                throws IOException {
            String current = url;
            for (int hop = 0; hop < 8; hop++) {
                HttpURLConnection c = (HttpURLConnection) new URL(current).openConnection();
                c.setConnectTimeout(20000);
                c.setReadTimeout(30000);
                c.setInstanceFollowRedirects(false);
                c.setRequestProperty("Accept", "*/*");
                c.setRequestProperty("Accept-Encoding", "identity");
                if (userAgent != null) c.setRequestProperty("User-Agent", userAgent);
                if (isHttp(referer)) {
                    c.setRequestProperty("Referer", referer);
                    String origin = originOf(referer);
                    if (origin != null && !origin.equals(originOf(current))) {
                        c.setRequestProperty("Origin", origin);
                    }
                }
                if (offset >= 0) {
                    c.setRequestProperty(
                            "Range",
                            "bytes=" + offset + "-" + (length > 0 ? (offset + length - 1) : ""));
                }
                int code = c.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String location = c.getHeaderField("Location");
                    c.disconnect();
                    if (location == null) throw new IOException("Redirect without a location");
                    current = resolve(current, location);
                    continue;
                }
                if (code >= 400) {
                    c.disconnect();
                    throw new IOException("HTTP " + code);
                }
                return c;
            }
            throw new IOException("Too many redirects");
        }

        String fetchText(String url, String referer) throws IOException {
            return new String(fetch(url, referer, -1, -1), StandardCharsets.UTF_8);
        }

        /** The bytes of {@code url}, or of a range of it. */
        byte[] fetch(String url, String referer, long offset, long length) throws IOException {
            HttpURLConnection c = open(url, referer, offset, length);
            try (InputStream in = c.getInputStream()) {
                // A server that ignores the range sends the whole file.
                if (offset > 0 && c.getResponseCode() == 200) skipFully(in, offset);
                ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
                byte[] buf = new byte[64 * 1024];
                long left = length > 0 ? length : Long.MAX_VALUE;
                int n;
                while (left > 0 && (n = in.read(buf, 0, (int) Math.min(buf.length, left))) > 0) {
                    out.write(buf, 0, n);
                    left -= n;
                }
                return out.toByteArray();
            } finally {
                c.disconnect();
            }
        }

        byte[] key(String url, String referer) throws IOException {
            byte[] k = keys.get(url);
            if (k == null) {
                k = fetch(url, referer, -1, -1);
                if (k.length != 16) throw new IOException("Bad key");
                keys.put(url, k);
            }
            return k;
        }
    }

    private static void skipFully(InputStream in, long count) throws IOException {
        byte[] buf = new byte[64 * 1024];
        long left = count;
        while (left > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (n < 0) throw new IOException("Unexpected end of data");
            left -= n;
        }
    }

    private static String originOf(String url) {
        try {
            Uri u = Uri.parse(url);
            if (u.getScheme() == null || u.getHost() == null) return null;
            return u.getScheme() + "://" + u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "");
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String resolve(String base, String relative) {
        try {
            return new URL(new URL(base), relative.trim()).toString();
        } catch (Exception e) {
            return relative.trim();
        }
    }

    private static long parseLong(String value, long fallback) {
        if (value == null) return fallback;
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            try {
                return (long) Double.parseDouble(value.trim());
            } catch (NumberFormatException e2) {
                return fallback;
            }
        }
    }

    @SafeVarargs
    private static <T> T firstNonNull(T... values) {
        for (T v : values) if (v != null) return v;
        return null;
    }

    // ---------------------------------------------------------------------------------------
    // Download job (background thread).

    private static final class CancelledException extends Exception {}

    private static final class Job implements Runnable {
        final int id;
        final Context app;
        final Option option;
        final String name;
        final Net net;
        volatile boolean cancelled;
        private long mLastNotified;
        private double mPhaseStart;
        private double mPhaseEnd = 1;

        Job(int id, Context app, Option option, String title, String userAgent) {
            this.id = id;
            this.app = app;
            this.option = option;
            this.net = new Net(userAgent);
            String base = cleanName(title);
            if (option.height > 0) base += " (" + option.height + "p)";
            this.name = base;
        }

        @Override
        public void run() {
            File dir = new File(app.getCacheDir(), "rain_video_download");
            File videoFile = new File(dir, id + "-video");
            File audioFile = new File(dir, id + "-audio");
            try {
                dir.mkdirs();
                progress(0, 0, "Starting…");
                boolean withAudio = option.audio != null;
                phase(0, withAudio ? 0.8 : 0.97);
                downloadTrack(option.video, videoFile);
                if (withAudio) {
                    phase(0.8, 0.97);
                    downloadTrack(option.audio, audioFile);
                }
                checkCancelled();
                progress(0, 0, "Saving…");
                Saved saved = save(videoFile, withAudio ? audioFile : null);
                finished(saved);
            } catch (CancelledException e) {
                notificationManager().cancel(NOTIFICATION_TAG, id);
                toast(app, "Video download cancelled.");
            } catch (Throwable e) {
                Log.w(TAG, "Video download failed", e);
                String reason = e instanceof UserException ? e.getMessage() : "Download failed.";
                failed(reason);
            } finally {
                videoFile.delete();
                audioFile.delete();
                sJobs.remove(id);
            }
        }

        private void checkCancelled() throws CancelledException {
            if (cancelled) throw new CancelledException();
        }

        private void phase(double start, double end) {
            mPhaseStart = start;
            mPhaseEnd = end;
        }

        private void downloadTrack(Track track, File out) throws Exception {
            if (track.hlsPlaylist) {
                String text = net.fetchText(track.fileUrl, track.referer);
                if (text.contains("#EXT-X-STREAM-INF")) {
                    throw new IOException("Expected a media playlist");
                }
                downloadPieces(parseHlsMedia(text, track.fileUrl), track.referer, out);
            } else if (track.pieces != null) {
                downloadPieces(track.pieces, track.referer, out);
            } else {
                downloadFile(track.fileUrl, track.referer, out);
            }
        }

        /** Downloads pieces a few at a time and writes them in order. */
        private void downloadPieces(List<Piece> pieces, String referer, File out) throws Exception {
            ExecutorService pool = Executors.newFixedThreadPool(PARALLEL_PIECES);
            try (OutputStream os = new BufferedOutputStream(new FileOutputStream(out), 256 * 1024)) {
                ArrayDeque<Future<byte[]>> window = new ArrayDeque<>();
                int next = 0;
                int done = 0;
                while (done < pieces.size()) {
                    while (next < pieces.size() && window.size() < PIECE_WINDOW) {
                        final Piece p = pieces.get(next++);
                        window.add(pool.submit(() -> fetchPiece(p, referer)));
                    }
                    checkCancelled();
                    byte[] data;
                    try {
                        data = window.poll().get();
                    } catch (ExecutionException e) {
                        Throwable cause = e.getCause();
                        if (cause instanceof Exception) throw (Exception) cause;
                        throw e;
                    }
                    os.write(data);
                    done++;
                    progress(done, pieces.size(), null);
                }
            } finally {
                pool.shutdownNow();
            }
        }

        private byte[] fetchPiece(Piece p, String referer) throws Exception {
            IOException last = null;
            for (int attempt = 0; attempt < RETRIES; attempt++) {
                if (cancelled) throw new CancelledException();
                try {
                    byte[] data = net.fetch(p.url, referer, p.offset, p.length);
                    if (p.keyUrl != null) {
                        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
                        cipher.init(
                                Cipher.DECRYPT_MODE,
                                new SecretKeySpec(net.key(p.keyUrl, referer), "AES"),
                                new IvParameterSpec(p.iv != null ? p.iv : new byte[16]));
                        data = cipher.doFinal(data);
                    }
                    return data;
                } catch (IOException e) {
                    last = e;
                    SystemClock.sleep(700L * (attempt + 1));
                }
            }
            throw last != null ? last : new IOException("Piece failed");
        }

        /** Downloads a whole file, resuming after dropped connections. */
        private void downloadFile(String url, String referer, File out) throws Exception {
            long have = 0;
            long total = -1;
            int failures = 0;
            out.delete();
            while (true) {
                checkCancelled();
                HttpURLConnection c = null;
                try {
                    c = net.open(url, referer, have > 0 ? have : -1, -1);
                    boolean resumed = have > 0 && c.getResponseCode() == 206;
                    if (have > 0 && !resumed) have = 0; // Server restarted from the beginning.
                    if (total < 0) {
                        long size = totalSize(c);
                        if (size < 0 && c.getContentLengthLong() > 0) size = have + c.getContentLengthLong();
                        total = size;
                    }
                    try (InputStream in = c.getInputStream();
                            OutputStream os = new BufferedOutputStream(new FileOutputStream(out, have > 0), 256 * 1024)) {
                        byte[] buf = new byte[128 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            if (cancelled) throw new CancelledException();
                            os.write(buf, 0, n);
                            have += n;
                            progress(have, total, null);
                        }
                    }
                    if (total > 0 && have < total) throw new IOException("Connection dropped");
                    return;
                } catch (IOException e) {
                    if (++failures > 5) throw e;
                    SystemClock.sleep(1000L * failures);
                } finally {
                    if (c != null) c.disconnect();
                }
            }
        }

        // --- Saving --------------------------------------------------------------------------

        private static final class Saved {
            Uri uri;
            String mime;
            String fileName;
        }

        private static final class TrackRef {
            File file;
            int index;
            MediaFormat format;
            String mime;
        }

        private Saved save(File video, File audio) throws Exception {
            // Pick the tracks: video (and audio) from the first file, audio from the second.
            List<TrackRef> tracks = new ArrayList<>();
            TrackRef v = findTrack(video, "video/");
            TrackRef a = audio != null ? findTrack(audio, "audio/") : findTrack(video, "audio/");
            if (v != null) tracks.add(v);
            if (a != null) tracks.add(a);
            if (!tracks.isEmpty()) {
                int container = containerFor(tracks);
                if (container >= 0) {
                    try {
                        return mux(tracks, container, v == null);
                    } catch (Exception e) {
                        Log.w(TAG, "Merging failed, saving the stream as it is", e);
                    }
                }
            }
            // The tracks can't go in an MP4 or WebM: keep the downloaded stream as it is.
            Saved saved = copyRaw(video, name);
            if (audio != null && audio.length() > 0) copyRaw(audio, name + " (audio)");
            return saved;
        }

        private TrackRef findTrack(File file, String prefix) {
            MediaExtractor ex = new MediaExtractor();
            try {
                ex.setDataSource(file.getPath());
                for (int i = 0; i < ex.getTrackCount(); i++) {
                    MediaFormat f = ex.getTrackFormat(i);
                    String mime = f.getString(MediaFormat.KEY_MIME);
                    if (mime != null && mime.startsWith(prefix)) {
                        TrackRef t = new TrackRef();
                        t.file = file;
                        t.index = i;
                        t.format = f;
                        t.mime = mime;
                        return t;
                    }
                }
            } catch (Exception e) {
                Log.i(TAG, "Couldn't read tracks of the download: " + e);
            } finally {
                ex.release();
            }
            return null;
        }

        private static final Set<String> MP4_MIMES =
                new HashSet<>(
                        java.util.Arrays.asList(
                                MediaFormat.MIMETYPE_VIDEO_AVC,
                                MediaFormat.MIMETYPE_VIDEO_HEVC,
                                MediaFormat.MIMETYPE_VIDEO_MPEG4,
                                MediaFormat.MIMETYPE_VIDEO_H263,
                                MediaFormat.MIMETYPE_AUDIO_AAC,
                                MediaFormat.MIMETYPE_AUDIO_AMR_NB,
                                MediaFormat.MIMETYPE_AUDIO_AMR_WB));
        private static final Set<String> WEBM_MIMES =
                new HashSet<>(
                        java.util.Arrays.asList(
                                MediaFormat.MIMETYPE_VIDEO_VP8,
                                MediaFormat.MIMETYPE_VIDEO_VP9,
                                MediaFormat.MIMETYPE_AUDIO_VORBIS,
                                MediaFormat.MIMETYPE_AUDIO_OPUS));

        private static int containerFor(List<TrackRef> tracks) {
            boolean mp4 = true;
            boolean webm = true;
            for (TrackRef t : tracks) {
                boolean av1 = MediaFormat.MIMETYPE_VIDEO_AV1.equals(t.mime)
                        && Build.VERSION.SDK_INT >= 34;
                if (!MP4_MIMES.contains(t.mime) && !av1) mp4 = false;
                if (!WEBM_MIMES.contains(t.mime)) webm = false;
            }
            if (mp4) return MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4;
            if (webm) return MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM;
            return -1;
        }

        private Saved mux(List<TrackRef> tracks, int container, boolean audioOnly) throws Exception {
            boolean mp4 = container == MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4;
            String mime = mp4 ? (audioOnly ? "audio/mp4" : "video/mp4") : (audioOnly ? "audio/webm" : "video/webm");
            String ext = mp4 ? (audioOnly ? ".m4a" : ".mp4") : ".webm";
            Saved saved = insert(name + ext, mime);
            ContentResolver resolver = app.getContentResolver();
            boolean ok = false;
            List<MediaExtractor> extractors = new ArrayList<>();
            MediaMuxer muxer = null;
            try (ParcelFileDescriptor pfd = resolver.openFileDescriptor(saved.uri, "rw")) {
                muxer = new MediaMuxer(pfd.getFileDescriptor(), container);
                int n = tracks.size();
                int[] muxTracks = new int[n];
                ByteBuffer[] buffers = new ByteBuffer[n];
                for (int i = 0; i < n; i++) {
                    TrackRef t = tracks.get(i);
                    MediaExtractor ex = new MediaExtractor();
                    extractors.add(ex);
                    ex.setDataSource(t.file.getPath());
                    ex.selectTrack(t.index);
                    muxTracks[i] = muxer.addTrack(t.format);
                    if (t.mime.startsWith("video/") && t.format.containsKey(MediaFormat.KEY_ROTATION)) {
                        muxer.setOrientationHint(t.format.getInteger(MediaFormat.KEY_ROTATION));
                    }
                    int size = t.format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)
                            ? t.format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                            : 0;
                    buffers[i] = ByteBuffer.allocateDirect(Math.max(size, 8 * 1024 * 1024));
                }
                muxer.start();
                // Start the earliest track at 0 and keep the others in sync with it.
                long startUs = Long.MAX_VALUE;
                for (MediaExtractor ex : extractors) {
                    long t = ex.getSampleTime();
                    if (t >= 0) startUs = Math.min(startUs, t);
                }
                if (startUs == Long.MAX_VALUE) throw new IOException("No samples");
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                boolean[] done = new boolean[n];
                long[] lastUs = new long[n];
                java.util.Arrays.fill(lastUs, -1);
                int samples = 0;
                while (true) {
                    int pick = -1;
                    long pickTime = Long.MAX_VALUE;
                    for (int i = 0; i < n; i++) {
                        if (done[i]) continue;
                        long t = extractors.get(i).getSampleTime();
                        if (t < 0) {
                            done[i] = true;
                            continue;
                        }
                        if (t < pickTime) {
                            pickTime = t;
                            pick = i;
                        }
                    }
                    if (pick < 0) break;
                    MediaExtractor ex = extractors.get(pick);
                    ByteBuffer buf = buffers[pick];
                    buf.clear();
                    int size = ex.readSampleData(buf, 0);
                    if (size < 0) {
                        done[pick] = true;
                        continue;
                    }
                    long time = Math.max(0, pickTime - startUs);
                    int flags = (ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                            ? MediaCodec.BUFFER_FLAG_KEY_FRAME
                            : 0;
                    info.set(0, size, time, flags);
                    muxer.writeSampleData(muxTracks[pick], buf, info);
                    lastUs[pick] = time;
                    ex.advance();
                    if ((++samples & 255) == 0) checkCancelled();
                }
                muxer.stop();
                muxer.release();
                muxer = null;
                ok = true;
            } finally {
                for (MediaExtractor ex : extractors) ex.release();
                if (muxer != null) {
                    try {
                        muxer.release();
                    } catch (RuntimeException e) {
                        // Already failed.
                    }
                }
                if (ok) {
                    publish(saved);
                } else {
                    resolver.delete(saved.uri, null, null);
                }
            }
            return saved;
        }

        private Saved copyRaw(File file, String baseName) throws IOException {
            String ext = ".mp4";
            String mime = "video/mp4";
            byte[] head = new byte[12];
            try (InputStream in = new FileInputStream(file)) {
                int n = in.read(head);
                if (n > 0 && head[0] == 0x47) {
                    ext = ".ts";
                    mime = "video/mp2t";
                } else if (n >= 4 && (head[0] & 0xff) == 0x1a && (head[1] & 0xff) == 0x45
                        && (head[2] & 0xff) == 0xdf && (head[3] & 0xff) == 0xa3) {
                    ext = ".webm";
                    mime = "video/webm";
                }
            }
            Saved saved = insert(baseName + ext, mime);
            ContentResolver resolver = app.getContentResolver();
            boolean ok = false;
            try (InputStream in = new FileInputStream(file);
                    OutputStream out = resolver.openOutputStream(saved.uri)) {
                if (out == null) throw new IOException("Can't write to Downloads");
                byte[] buf = new byte[256 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                ok = true;
            } finally {
                if (ok) {
                    publish(saved);
                } else {
                    resolver.delete(saved.uri, null, null);
                }
            }
            return saved;
        }

        private Saved insert(String fileName, String mime) throws IOException {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
            values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, SAVE_FOLDER);
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri uri = app.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) throw new UserException("Couldn't save to the Download folder.");
            Saved saved = new Saved();
            saved.uri = uri;
            saved.mime = mime;
            saved.fileName = fileName;
            return saved;
        }

        private void publish(Saved saved) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            app.getContentResolver().update(saved.uri, values, null, null);
        }

        // --- Notifications -------------------------------------------------------------------

        private NotificationManager notificationManager() {
            NotificationManager nm =
                    (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel channel =
                        new NotificationChannel(
                                CHANNEL_ID, "Video downloads", NotificationManager.IMPORTANCE_LOW);
                nm.createNotificationChannel(channel);
            }
            return nm;
        }

        private void notifySafely(Notification n) {
            try {
                notificationManager().notify(NOTIFICATION_TAG, id, n);
            } catch (RuntimeException e) {
                // No permission to show notifications: the toasts still tell the user.
            }
        }

        /** Shows progress; {@code total} <= 0 shows an indeterminate bar. */
        private void progress(long done, long total, String text) {
            long now = SystemClock.elapsedRealtime();
            if (text == null && now - mLastNotified < 700) return;
            mLastNotified = now;
            int percent = -1;
            if (total > 0) {
                double f = mPhaseStart + (mPhaseEnd - mPhaseStart) * Math.min(1.0, done / (double) total);
                percent = (int) Math.round(f * 100);
            }
            Intent cancel = new Intent(ACTION_CANCEL).setPackage(app.getPackageName()).putExtra(EXTRA_ID, id);
            PendingIntent cancelIntent =
                    PendingIntent.getBroadcast(
                            app, id, cancel,
                            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder b =
                    new Notification.Builder(app, CHANNEL_ID)
                            .setSmallIcon(android.R.drawable.stat_sys_download)
                            .setContentTitle(name)
                            .setContentText(text != null ? text : percent >= 0 ? percent + "%" : "Downloading…")
                            .setOngoing(true)
                            .setOnlyAlertOnce(true)
                            .setProgress(100, Math.max(0, percent), percent < 0)
                            .addAction(
                                    new Notification.Action.Builder(
                                                    Icon.createWithResource(app, android.R.drawable.ic_menu_close_clear_cancel),
                                                    "Cancel",
                                                    cancelIntent)
                                            .build());
            notifySafely(b.build());
        }

        private void finished(Saved saved) {
            Intent view = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(saved.uri, saved.mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent open =
                    PendingIntent.getActivity(
                            app, id, view, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification n =
                    new Notification.Builder(app, CHANNEL_ID)
                            .setSmallIcon(android.R.drawable.stat_sys_download_done)
                            .setContentTitle(saved.fileName)
                            .setContentText("Saved in Download/Rain. Tap to open.")
                            .setContentIntent(open)
                            .setAutoCancel(true)
                            .build();
            notifySafely(n);
            toast(app, "Video saved in Download/Rain.");
        }

        private void failed(String reason) {
            Notification n =
                    new Notification.Builder(app, CHANNEL_ID)
                            .setSmallIcon(android.R.drawable.stat_notify_error)
                            .setContentTitle(name)
                            .setContentText(reason)
                            .setAutoCancel(true)
                            .build();
            notifySafely(n);
            toast(app, "Video download failed: " + reason);
        }
    }

    private static String cleanName(String title) {
        String t = title == null ? "" : title.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", " ").trim();
        t = t.replaceAll("\\s+", " ");
        if (t.length() > 80) t = t.substring(0, 80).trim();
        return t.isEmpty() ? "video" : t;
    }
}
