// Rain Browser: picture, GIF or video background for the new tab page.
// Copied into chrome/android/feed/core/java/src/org/chromium/chrome/browser/feed/ by
// ntp_background.sh. RainNtpBackgroundActivity picks and crops the file; GIFs and videos are
// turned into a short MP4 there, so this class only shows a picture or plays a video.

package org.chromium.chrome.browser.feed;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;

import org.chromium.base.Callback;
import org.chromium.base.ContextUtils;

import java.io.File;

/** Shows the background chosen in Settings > Homepage behind the new tab page. */
public final class RainNtpBackground {
    static final String PREF_TYPE = "rain_ntp_background_type";
    static final String PREF_FILE = "rain_ntp_background_file";
    static final String TYPE_IMAGE = "image";
    static final String TYPE_VIDEO = "video";

    /** A video's first frame, kept next to it and shown until the video starts playing. */
    static final String POSTER_SUFFIX = ".poster.jpg";

    private static final String DIR_NAME = "rain_ntp_background";

    private static String sCachedPath;
    private static Bitmap sCachedBitmap;

    private RainNtpBackground() {}

    private static SharedPreferences prefs() {
        return ContextUtils.getAppSharedPreferences();
    }

    static File getDir(Context context) {
        File dir = new File(context.getFilesDir(), DIR_NAME);
        if (!dir.isDirectory()) dir.mkdirs();
        return dir;
    }

    /** Returns the background file, or null when no background is set. */
    static File getFile(Context context) {
        String name = prefs().getString(PREF_FILE, "");
        if (name == null || name.isEmpty()) return null;
        File file = new File(getDir(context), name);
        return file.isFile() ? file : null;
    }

    static boolean isSet(Context context) {
        return getFile(context) != null;
    }

    /** The part of a file name shared by a background's files, e.g. its video and poster. */
    static String baseName(String fileName) {
        int dot = fileName.indexOf('.');
        return dot < 0 ? fileName : fileName.substring(0, dot);
    }

    private static File getPosterFile(File video) {
        return new File(video.getParentFile(), baseName(video.getName()) + POSTER_SUFFIX);
    }

    /** Makes {@code fileName}, already in the background folder, the new background. */
    static void save(Context context, String type, String fileName) {
        prefs().edit().putString(PREF_TYPE, type).putString(PREF_FILE, fileName).commit();
        deleteOthers(context, baseName(fileName));
    }

    static void clear(Context context) {
        prefs().edit().remove(PREF_TYPE).remove(PREF_FILE).commit();
        deleteOthers(context, null);
    }

    private static void deleteOthers(Context context, String keepBaseName) {
        File[] files = getDir(context).listFiles();
        if (files == null) return;
        for (File file : files) {
            if (keepBaseName == null || !keepBaseName.equals(baseName(file.getName()))) {
                file.delete();
            }
        }
    }

    /**
     * Adds the background behind the new tab page content. While the page is open it follows
     * changes made in Settings > Homepage.
     *
     * @param root The new tab page's root view; the background becomes its first child.
     * @param onShownChanged Told whether a background is shown, each time that changes later.
     * @return Whether a background is shown now.
     */
    public static boolean attach(FrameLayout root, Callback<Boolean> onShownChanged) {
        try {
            BackgroundHost host = new BackgroundHost(root.getContext(), onShownChanged);
            root.addView(host, 0, matchParent());
            return host.update();
        } catch (Throwable t) {
            // Never break the new tab page because of the background.
            return false;
        }
    }

    private static FrameLayout.LayoutParams matchParent() {
        return new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    private static Bitmap loadBitmap(File file) {
        String path = file.getPath();
        if (path.equals(sCachedPath) && sCachedBitmap != null) return sCachedBitmap;
        Bitmap bitmap = BitmapFactory.decodeFile(path);
        if (bitmap != null) {
            sCachedPath = path;
            sCachedBitmap = bitmap;
        }
        return bitmap;
    }

    private static ImageView createImage(Context context, Bitmap bitmap) {
        ImageView image = new ImageView(context);
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        image.setImageBitmap(bitmap);
        return image;
    }

    /** Builds the view for a background file, or returns null if it can't be shown. */
    private static View createContent(Context context, File file, String type) {
        if (TYPE_IMAGE.equals(type)) {
            Bitmap bitmap = loadBitmap(file);
            return bitmap == null ? null : createImage(context, bitmap);
        }
        if (TYPE_VIDEO.equals(type)) {
            FrameLayout frame = new FrameLayout(context);
            File poster = getPosterFile(file);
            Bitmap posterBitmap = poster.isFile() ? loadBitmap(poster) : null;
            if (posterBitmap != null) frame.addView(createImage(context, posterBitmap), matchParent());
            frame.addView(new VideoBackgroundView(context, file), matchParent());
            return frame;
        }
        return null;
    }

    /** Holds the background and swaps it when the user picks another one. */
    private static final class BackgroundHost extends FrameLayout
            implements SharedPreferences.OnSharedPreferenceChangeListener {
        private final Callback<Boolean> mOnShownChanged;
        private String mShownPath = "";
        private boolean mShown;

        BackgroundHost(Context context, Callback<Boolean> onShownChanged) {
            super(context);
            mOnShownChanged = onShownChanged;
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        }

        /** Shows the current background. Returns whether one is shown. */
        boolean update() {
            File file = null;
            String type = "";
            try {
                file = getFile(getContext());
                type = prefs().getString(PREF_TYPE, "");
            } catch (RuntimeException e) {
                // Treat as no background.
            }
            String path = file == null ? "" : file.getPath();
            if (path.equals(mShownPath)) return mShown;
            removeAllViews();
            mShownPath = path;
            View content = null;
            if (file != null) {
                try {
                    content = createContent(getContext(), file, type);
                } catch (Throwable t) {
                    content = null;
                }
            }
            if (content != null) addView(content, matchParent());
            mShown = content != null;
            return mShown;
        }

        private void refresh() {
            boolean wasShown = mShown;
            boolean shown = update();
            if (shown != wasShown) mOnShownChanged.onResult(shown);
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            prefs().registerOnSharedPreferenceChangeListener(this);
            refresh();
        }

        @Override
        protected void onDetachedFromWindow() {
            prefs().unregisterOnSharedPreferenceChangeListener(this);
            super.onDetachedFromWindow();
        }

        @Override
        public void onSharedPreferenceChanged(SharedPreferences sharedPreferences, String key) {
            if (key == null || PREF_FILE.equals(key) || PREF_TYPE.equals(key)) refresh();
        }
    }

    /**
     * Plays the background video muted and looped, scaled to fill the page. The player only
     * exists while the page is on screen, so nothing plays in the background.
     */
    private static final class VideoBackgroundView extends TextureView
            implements TextureView.SurfaceTextureListener {
        private final File mFile;
        private Surface mSurface;
        private MediaPlayer mPlayer;
        private int mVideoWidth;
        private int mVideoHeight;
        private boolean mVisible = true;
        private boolean mWindowVisible = true;

        VideoBackgroundView(Context context, File file) {
            super(context);
            mFile = file;
            setOpaque(false);
            setSurfaceTextureListener(this);
        }

        @Override
        public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
            releaseSurface();
            mSurface = new Surface(texture);
            updatePlayback();
        }

        @Override
        public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) {
            updateTransform();
        }

        @Override
        public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
            releasePlayer();
            releaseSurface();
            return true;
        }

        @Override
        public void onSurfaceTextureUpdated(SurfaceTexture texture) {}

        @Override
        public void onVisibilityAggregated(boolean isVisible) {
            super.onVisibilityAggregated(isVisible);
            mVisible = isVisible;
            updatePlayback();
        }

        @Override
        protected void onWindowVisibilityChanged(int visibility) {
            super.onWindowVisibilityChanged(visibility);
            mWindowVisible = visibility == View.VISIBLE;
            updatePlayback();
        }

        @Override
        protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            super.onLayout(changed, left, top, right, bottom);
            if (changed) updateTransform();
        }

        private void updatePlayback() {
            boolean play = mVisible && mWindowVisible && mSurface != null;
            if (play && mPlayer == null) {
                startPlayer();
            } else if (!play && mPlayer != null) {
                releasePlayer();
            }
        }

        private void startPlayer() {
            MediaPlayer player = new MediaPlayer();
            mPlayer = player;
            try {
                player.setDataSource(mFile.getPath());
                player.setSurface(mSurface);
                player.setLooping(true);
                player.setVolume(0f, 0f);
                player.setOnVideoSizeChangedListener(
                        (mp, videoWidth, videoHeight) -> {
                            mVideoWidth = videoWidth;
                            mVideoHeight = videoHeight;
                            updateTransform();
                        });
                player.setOnPreparedListener(
                        mp -> {
                            if (mp == mPlayer) mp.start();
                        });
                player.setOnErrorListener(
                        (mp, what, extra) -> {
                            // Try again the next time the page comes back on screen.
                            if (mp == mPlayer) releasePlayer();
                            return true;
                        });
                player.prepareAsync();
            } catch (Exception e) {
                releasePlayer();
            }
        }

        private void updateTransform() {
            float viewWidth = getWidth();
            float viewHeight = getHeight();
            if (mVideoWidth <= 0 || mVideoHeight <= 0 || viewWidth <= 0 || viewHeight <= 0) {
                return;
            }
            float scale = Math.max(viewWidth / mVideoWidth, viewHeight / mVideoHeight);
            Matrix matrix = new Matrix();
            matrix.setScale(
                    mVideoWidth * scale / viewWidth,
                    mVideoHeight * scale / viewHeight,
                    viewWidth / 2f,
                    viewHeight / 2f);
            setTransform(matrix);
        }

        private void releasePlayer() {
            MediaPlayer player = mPlayer;
            mPlayer = null;
            if (player == null) return;
            try {
                player.release();
            } catch (RuntimeException e) {
                // Already gone.
            }
        }

        private void releaseSurface() {
            if (mSurface == null) return;
            mSurface.release();
            mSurface = null;
        }
    }
}
