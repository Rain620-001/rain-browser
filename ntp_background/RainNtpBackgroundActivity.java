// Rain Browser: picks, crops and prepares the new tab page background.
// Copied next to RainNtpBackground.java by ntp_background.sh and declared in AndroidManifest.xml.
// Pictures are cropped and saved as JPEG. GIFs and videos are cropped and turned into a muted
// MP4 at 20 frames per second; when the cropped area is 720p or more it is scaled to 480p.

package org.chromium.chrome.browser.feed;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Movie;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.media.ExifInterface;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;

/** Lets the user choose a picture, GIF or video for the new tab page and crop it. */
public class RainNtpBackgroundActivity extends Activity {
    private static final String TAG = "RainNtpBackground";
    private static final int REQUEST_PICK = 1;

    private static final int KIND_IMAGE = 0;
    private static final int KIND_GIF = 1;
    private static final int KIND_VIDEO = 2;

    /** Longest side of the picture kept in memory for cropping. */
    private static final int MAX_PICTURE_SIDE = 3000;

    /** GIFs and videos are cut to this length. */
    private static final long MAX_DURATION_US = 60_000_000L;

    /** One frame every 50 ms, which is 20 frames per second. */
    private static final long FRAME_INTERVAL_US = 50_000L;

    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;

    private Uri mUri;
    private int mKind;
    private int mRotation;
    private Bitmap mPicture;
    private CropView mCropView;
    private FrameLayout mCropContainer;
    private TextView mHint;
    private View mButtons;
    private View mBusyView;
    private TextView mStatus;
    private boolean mBusy;
    private int mLastPercent = -1;
    private int mScreenLongSide;

    /** An error whose message can be shown to the user as is. */
    private static final class UserError extends IOException {
        UserError(String message) {
            super(message);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) {
            // Recreated after the app was in the background for long: start over.
            finish();
            return;
        }
        if (RainNtpBackground.isSet(this)) {
            new AlertDialog.Builder(this)
                    .setTitle("New tab page background")
                    .setItems(
                            new CharSequence[] {
                                "Choose a picture, GIF or video", "Remove background"
                            },
                            (dialog, which) -> {
                                if (which == 0) {
                                    pick();
                                } else {
                                    RainNtpBackground.clear(this);
                                    toast("New tab page background removed.");
                                    finish();
                                }
                            })
                    .setOnCancelListener(dialog -> finish())
                    .show();
        } else {
            pick();
        }
    }

    private void pick() {
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[] {"image/*", "video/*"});
        try {
            startActivityForResult(intent, REQUEST_PICK);
        } catch (RuntimeException e) {
            toast("No app found to choose a file.");
            finish();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_PICK) return;
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            finish();
            return;
        }
        mUri = data.getData();
        buildUi();
        showBusy("Opening…");
        new Thread(this::loadPicture, "RainNtpBackgroundLoad").start();
    }

    // UI.

    private int dp(float value) {
        return Math.round(
                TypedValue.applyDimension(
                        TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        root.setFitsSystemWindows(true);

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        root.addView(column, new FrameLayout.LayoutParams(MATCH, MATCH));

        int pad = dp(16);
        mHint = new TextView(this);
        mHint.setText("Drag the frame to move it. Pinch to make it bigger or smaller.");
        mHint.setTextColor(Color.WHITE);
        mHint.setGravity(Gravity.CENTER);
        mHint.setPadding(pad, pad, pad, pad);
        mHint.setVisibility(View.INVISIBLE);
        column.addView(mHint, new LinearLayout.LayoutParams(MATCH, WRAP));

        mCropContainer = new FrameLayout(this);
        column.addView(mCropContainer, new LinearLayout.LayoutParams(MATCH, 0, 1f));

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.END);
        buttons.setPadding(pad, pad / 2, pad, pad / 2);
        Button cancel = new Button(this);
        cancel.setText("Cancel");
        cancel.setOnClickListener(v -> finish());
        Button use = new Button(this);
        use.setText("Set background");
        use.setOnClickListener(v -> startProcessing());
        buttons.addView(cancel);
        buttons.addView(use);
        buttons.setVisibility(View.INVISIBLE);
        mButtons = buttons;
        column.addView(buttons, new LinearLayout.LayoutParams(MATCH, WRAP));

        LinearLayout busy = new LinearLayout(this);
        busy.setOrientation(LinearLayout.VERTICAL);
        busy.setGravity(Gravity.CENTER);
        busy.setBackgroundColor(0xB3000000);
        busy.setClickable(true);
        busy.addView(new ProgressBar(this), new LinearLayout.LayoutParams(WRAP, WRAP));
        mStatus = new TextView(this);
        mStatus.setTextColor(Color.WHITE);
        mStatus.setGravity(Gravity.CENTER);
        mStatus.setPadding(pad, pad, pad, pad);
        busy.addView(mStatus, new LinearLayout.LayoutParams(WRAP, WRAP));
        busy.setVisibility(View.GONE);
        mBusyView = busy;
        root.addView(busy, new FrameLayout.LayoutParams(MATCH, MATCH));

        setContentView(root);
    }

    private void showBusy(String text) {
        mBusy = true;
        mStatus.setText(text);
        mBusyView.setVisibility(View.VISIBLE);
    }

    private void toast(String text) {
        Toast.makeText(getApplicationContext(), text, Toast.LENGTH_LONG).show();
    }

    /** The whole screen, also in split screen, in its current orientation. */
    private Rect screenBounds() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return getWindowManager().getMaximumWindowMetrics().getBounds();
        }
        DisplayMetrics metrics = new DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(metrics);
        return new Rect(0, 0, metrics.widthPixels, metrics.heightPixels);
    }

    private void showCrop(Bitmap picture) {
        if (isFinishing() || isDestroyed()) return;
        mPicture = picture;
        // The frame has the shape of the screen held upright.
        Rect screen = screenBounds();
        int shortSide = Math.min(screen.width(), screen.height());
        int longSide = Math.max(screen.width(), screen.height());
        mScreenLongSide = longSide;
        float aspect = longSide > 0 && shortSide > 0 ? (float) shortSide / longSide : 0.5f;
        mCropView = new CropView(this, picture, aspect);
        mCropContainer.addView(mCropView, new FrameLayout.LayoutParams(MATCH, MATCH));
        mBusy = false;
        mBusyView.setVisibility(View.GONE);
        mHint.setVisibility(View.VISIBLE);
        mButtons.setVisibility(View.VISIBLE);
    }

    private void fail(String message) {
        toast(message);
        finish();
    }

    private void progress(long done, long total) {
        int percent = (int) Math.max(0, Math.min(100, done * 100 / Math.max(1, total)));
        if (percent == mLastPercent) return;
        mLastPercent = percent;
        runOnUiThread(() -> mStatus.setText("Converting… " + percent + "%"));
    }

    // Loading the picture shown in the crop screen.

    private void loadPicture() {
        try {
            String mime = getContentResolver().getType(mUri);
            if (mime == null) mime = "";
            Bitmap picture = null;
            if (mime.startsWith("video/")) {
                mKind = KIND_VIDEO;
                picture = loadVideoFrame();
            } else {
                boolean gif =
                        "image/gif".equals(mime) || (!mime.startsWith("image/") && looksLikeGif());
                mKind = gif ? KIND_GIF : KIND_IMAGE;
                picture = loadImage();
                if (picture == null && !mime.startsWith("image/")) {
                    mKind = KIND_VIDEO;
                    picture = loadVideoFrame();
                }
            }
            if (picture == null) throw new UserError("Couldn't open this file.");
            Bitmap result = picture;
            runOnUiThread(() -> showCrop(result));
        } catch (Throwable t) {
            Log.w(TAG, "Couldn't open the background file", t);
            runOnUiThread(() -> fail("Couldn't open this file."));
        }
    }

    /** Whether the file starts like a GIF, for files whose type the picker doesn't report. */
    private boolean looksLikeGif() {
        try (InputStream in = getContentResolver().openInputStream(mUri)) {
            if (in == null) return false;
            byte[] header = new byte[4];
            int read = 0;
            while (read < header.length) {
                int count = in.read(header, read, header.length - read);
                if (count <= 0) break;
                read += count;
            }
            return read == header.length
                    && header[0] == 'G'
                    && header[1] == 'I'
                    && header[2] == 'F'
                    && header[3] == '8';
        } catch (Exception e) {
            return false;
        }
    }

    private Bitmap loadImage() throws IOException {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream in = getContentResolver().openInputStream(mUri)) {
            BitmapFactory.decodeStream(in, null, bounds);
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        int sample = 1;
        while (Math.max(bounds.outWidth, bounds.outHeight) / sample > MAX_PICTURE_SIDE) {
            sample *= 2;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        Bitmap bitmap;
        try (InputStream in = getContentResolver().openInputStream(mUri)) {
            bitmap = BitmapFactory.decodeStream(in, null, options);
        }
        if (bitmap == null) return null;
        int degrees = 0;
        if (mKind == KIND_IMAGE) {
            try (InputStream in = getContentResolver().openInputStream(mUri)) {
                ExifInterface exif = new ExifInterface(in);
                int orientation =
                        exif.getAttributeInt(
                                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
                if (orientation == ExifInterface.ORIENTATION_ROTATE_90) {
                    degrees = 90;
                } else if (orientation == ExifInterface.ORIENTATION_ROTATE_180) {
                    degrees = 180;
                } else if (orientation == ExifInterface.ORIENTATION_ROTATE_270) {
                    degrees = 270;
                }
            } catch (Exception e) {
                // No orientation information: keep the picture as stored.
            }
        }
        return rotate(bitmap, degrees);
    }

    private Bitmap loadVideoFrame() {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(this, mUri);
            mRotation =
                    parseInt(
                            retriever.extractMetadata(
                                    MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION));
            int width =
                    parseInt(
                            retriever.extractMetadata(
                                    MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            int height =
                    parseInt(
                            retriever.extractMetadata(
                                    MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            Bitmap frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (frame == null) return null;
            boolean turned = mRotation == 90 || mRotation == 270;
            int uprightWidth = turned ? height : width;
            int uprightHeight = turned ? width : height;
            // Some devices return the frame as stored, others already upright.
            if (uprightWidth > 0
                    && uprightHeight > 0
                    && uprightWidth != uprightHeight
                    && (frame.getWidth() > frame.getHeight()) != (uprightWidth > uprightHeight)) {
                frame = rotate(frame, mRotation);
            }
            return scaleDown(frame, MAX_PICTURE_SIDE);
        } catch (RuntimeException e) {
            Log.w(TAG, "Couldn't read the video", e);
            return null;
        } finally {
            try {
                retriever.release();
            } catch (Exception e) {
                // Ignore.
            }
        }
    }

    private static int parseInt(String value) {
        try {
            return value == null ? 0 : Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static Bitmap scaleDown(Bitmap bitmap, int maxSide) {
        int longSide = Math.max(bitmap.getWidth(), bitmap.getHeight());
        if (longSide <= maxSide) return bitmap;
        float scale = (float) maxSide / longSide;
        Bitmap scaled =
                Bitmap.createScaledBitmap(
                        bitmap,
                        Math.max(1, Math.round(bitmap.getWidth() * scale)),
                        Math.max(1, Math.round(bitmap.getHeight() * scale)),
                        true);
        if (scaled != bitmap) bitmap.recycle();
        return scaled;
    }

    private static Bitmap rotate(Bitmap bitmap, int degrees) {
        if (degrees % 360 == 0) return bitmap;
        Matrix matrix = new Matrix();
        matrix.postRotate(degrees);
        Bitmap rotated =
                Bitmap.createBitmap(
                        bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix, true);
        if (rotated != bitmap) bitmap.recycle();
        return rotated;
    }

    // Saving.

    private void startProcessing() {
        if (mBusy || mCropView == null) return;
        RectF crop = mCropView.getCrop();
        showBusy(mKind == KIND_IMAGE ? "Saving…" : "Converting… 0%");
        new Thread(
                        () -> {
                            String error = null;
                            try {
                                process(crop);
                            } catch (Throwable t) {
                                Log.w(TAG, "Couldn't set the background", t);
                                error =
                                        t instanceof UserError
                                                ? t.getMessage()
                                                : "Couldn't use this file as a background.";
                            }
                            String message = error;
                            runOnUiThread(() -> done(message));
                        },
                        "RainNtpBackgroundConvert")
                .start();
    }

    private void done(String error) {
        toast(error != null ? error : "New tab page background set.");
        finish();
    }

    private void process(RectF crop) throws Exception {
        File dir = RainNtpBackground.getDir(this);
        String name = "background_" + System.currentTimeMillis();
        Movie movie = mKind == KIND_GIF ? decodeMovie() : null;
        boolean animatedGif =
                movie != null && movie.duration() > 0 && movie.width() > 0 && movie.height() > 0;
        if (mKind == KIND_VIDEO || animatedGif) {
            File video = new File(dir, name + ".mp4");
            // The first frame, shown on the new tab page until the video starts playing.
            File poster = new File(dir, name + RainNtpBackground.POSTER_SUFFIX);
            try {
                savePicture(crop, poster);
                if (animatedGif) {
                    gifToVideo(movie, crop, video);
                } else {
                    transcodeVideo(crop, video);
                }
            } catch (Exception e) {
                video.delete();
                poster.delete();
                throw e;
            }
            RainNtpBackground.save(this, RainNtpBackground.TYPE_VIDEO, video.getName());
            return;
        }
        // Pictures, and GIFs with a single frame.
        File picture = new File(dir, name + ".jpg");
        try {
            savePicture(crop, picture);
        } catch (Exception e) {
            picture.delete();
            throw e;
        }
        RainNtpBackground.save(this, RainNtpBackground.TYPE_IMAGE, picture.getName());
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private void savePicture(RectF crop, File out) throws IOException {
        Bitmap source = mPicture;
        int width = source.getWidth();
        int height = source.getHeight();
        int left = clamp(Math.round(crop.left * width), 0, width - 1);
        int top = clamp(Math.round(crop.top * height), 0, height - 1);
        int right = clamp(Math.round(crop.right * width), left + 1, width);
        int bottom = clamp(Math.round(crop.bottom * height), top + 1, height);
        Rect from = new Rect(left, top, right, bottom);
        // No need to keep more detail than the screen can show.
        int maxSide = mScreenLongSide > 0 ? mScreenLongSide : 2400;
        float scale = Math.min(1f, (float) maxSide / Math.max(from.width(), from.height()));
        int outWidth = Math.max(1, Math.round(from.width() * scale));
        int outHeight = Math.max(1, Math.round(from.height() * scale));
        Bitmap result = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(result);
        canvas.drawColor(Color.BLACK);
        canvas.drawBitmap(
                source, from, new Rect(0, 0, outWidth, outHeight), new Paint(Paint.FILTER_BITMAP_FLAG));
        try (FileOutputStream stream = new FileOutputStream(out)) {
            if (!result.compress(Bitmap.CompressFormat.JPEG, 92, stream)) {
                throw new IOException("Couldn't save the picture");
            }
        }
        result.recycle();
    }

    /** Size of the converted video: 480p when the cropped area is 720p or more. */
    private static int[] outputSize(float cropWidth, float cropHeight) {
        float shortSide = Math.min(cropWidth, cropHeight);
        float scale = shortSide >= 720f ? 480f / shortSide : 1f;
        return new int[] {roundTo16(cropWidth * scale), roundTo16(cropHeight * scale)};
    }

    private static int roundTo16(float value) {
        return Math.max(16, Math.round(value / 16f) * 16);
    }

    private Movie decodeMovie() throws IOException {
        try (InputStream in = getContentResolver().openInputStream(mUri)) {
            if (in == null) throw new IOException("No data");
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[65536];
            int count;
            while ((count = in.read(buffer)) > 0) bytes.write(buffer, 0, count);
            byte[] data = bytes.toByteArray();
            return Movie.decodeByteArray(data, 0, data.length);
        }
    }

    private void gifToVideo(Movie movie, RectF crop, File out) throws IOException {
        float cropX = crop.left * movie.width();
        float cropY = crop.top * movie.height();
        float cropWidth = Math.max(1f, crop.width() * movie.width());
        float cropHeight = Math.max(1f, crop.height() * movie.height());
        int[] size = outputSize(cropWidth, cropHeight);
        int outWidth = size[0];
        int outHeight = size[1];
        Bitmap frame = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(frame);
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        int[] pixels = new int[outWidth * outHeight];
        long durationMs = Math.min(movie.duration(), MAX_DURATION_US / 1000);
        int frameMs = (int) (FRAME_INTERVAL_US / 1000);
        int count = (int) Math.max(1, (durationMs + frameMs - 1) / frameMs);
        VideoEncoder encoder = new VideoEncoder(out, outWidth, outHeight);
        try {
            for (int i = 0; i < count; i++) {
                movie.setTime(i * frameMs);
                canvas.drawColor(Color.BLACK);
                canvas.save();
                canvas.scale(outWidth / cropWidth, outHeight / cropHeight);
                canvas.translate(-cropX, -cropY);
                movie.draw(canvas, 0, 0, paint);
                canvas.restore();
                frame.getPixels(pixels, 0, outWidth, 0, 0, outWidth, outHeight);
                encoder.encodeArgb(pixels, i * FRAME_INTERVAL_US);
                progress(i + 1, count);
            }
            encoder.finish();
        } finally {
            encoder.release();
            frame.recycle();
        }
    }

    private void transcodeVideo(RectF crop, File out) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec decoder = null;
        VideoEncoder encoder = null;
        try {
            extractor.setDataSource(this, mUri, null);
            int track = -1;
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat trackFormat = extractor.getTrackFormat(i);
                String trackMime = trackFormat.getString(MediaFormat.KEY_MIME);
                if (trackMime != null && trackMime.startsWith("video/")) {
                    track = i;
                    format = trackFormat;
                    break;
                }
            }
            if (track < 0 || format == null) throw new UserError("This file has no video.");
            extractor.selectTrack(track);
            String mime = format.getString(MediaFormat.KEY_MIME);
            int width = format.getInteger(MediaFormat.KEY_WIDTH);
            int height = format.getInteger(MediaFormat.KEY_HEIGHT);
            long durationUs =
                    format.containsKey(MediaFormat.KEY_DURATION)
                            ? format.getLong(MediaFormat.KEY_DURATION)
                            : 0;
            long limitUs = durationUs > 0 ? Math.min(durationUs, MAX_DURATION_US) : MAX_DURATION_US;
            boolean turned = mRotation == 90 || mRotation == 270;
            float uprightWidth = turned ? height : width;
            float uprightHeight = turned ? width : height;
            int[] size = outputSize(crop.width() * uprightWidth, crop.height() * uprightHeight);
            PixelMap map = new PixelMap(size[0], size[1], mRotation, crop, width, height);
            encoder = new VideoEncoder(out, size[0], size[1]);

            format.setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            decoder = MediaCodec.createDecoderByType(mime);
            configureDecoder(decoder, format);
            decoder.start();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            long firstSampleUs = -1;
            long firstFrameUs = -1;
            long nextFrameUs = 0;
            int idle = 0;
            while (true) {
                if (!inputDone) {
                    int inIndex = decoder.dequeueInputBuffer(10_000);
                    if (inIndex >= 0) {
                        ByteBuffer buffer = decoder.getInputBuffer(inIndex);
                        int sampleSize = buffer == null ? -1 : extractor.readSampleData(buffer, 0);
                        long sampleUs = extractor.getSampleTime();
                        if (sampleSize >= 0 && firstSampleUs < 0) firstSampleUs = sampleUs;
                        if (sampleSize < 0 || sampleUs - firstSampleUs > limitUs + 1_000_000L) {
                            decoder.queueInputBuffer(
                                    inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            decoder.queueInputBuffer(inIndex, 0, sampleSize, sampleUs, 0);
                            extractor.advance();
                        }
                    }
                }
                int outIndex = decoder.dequeueOutputBuffer(info, 10_000);
                if (outIndex >= 0) {
                    idle = 0;
                    boolean end = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    if (info.size > 0) {
                        if (firstFrameUs < 0) firstFrameUs = info.presentationTimeUs;
                        long frameUs = info.presentationTimeUs - firstFrameUs;
                        if (frameUs > limitUs) {
                            end = true;
                        } else if (frameUs + 1_000 >= nextFrameUs) {
                            Image image = decoder.getOutputImage(outIndex);
                            if (image == null
                                    || (image.getFormat() != ImageFormat.YUV_420_888
                                            && image.getFormat() != ImageFormat.YCBCR_P010)) {
                                throw new UserError("This video's format isn't supported.");
                            }
                            encoder.encodeMapped(image, map, frameUs);
                            nextFrameUs += FRAME_INTERVAL_US;
                            while (nextFrameUs <= frameUs) nextFrameUs += FRAME_INTERVAL_US;
                            progress(frameUs, limitUs);
                        }
                    }
                    decoder.releaseOutputBuffer(outIndex, false);
                    if (end) break;
                } else if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    // Stop if the decoder gives nothing for 5 seconds after the last input.
                    if (inputDone && ++idle > 500) break;
                }
            }
            encoder.finish();
        } finally {
            if (decoder != null) {
                try {
                    decoder.stop();
                } catch (Exception e) {
                    // Ignore.
                }
                try {
                    decoder.release();
                } catch (Exception e) {
                    // Ignore.
                }
            }
            if (encoder != null) encoder.release();
            extractor.release();
        }
    }

    /**
     * Configures the decoder. On Android 13 and later it first asks for HDR videos to be turned
     * into normal (SDR) colors; decoders that can't do that are configured without the request.
     */
    private static void configureDecoder(MediaCodec decoder, MediaFormat format) {
        if (Build.VERSION.SDK_INT >= 33) {
            MediaFormat sdr = new MediaFormat(format);
            sdr.setInteger(
                    MediaFormat.KEY_COLOR_TRANSFER_REQUEST, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
            try {
                decoder.configure(sdr, null, null, 0);
                return;
            } catch (RuntimeException e) {
                decoder.reset();
            }
        }
        decoder.configure(format, null, null, 0);
    }

    /** Writes an ARGB frame into an encoder input image as YUV 4:2:0. */
    private static void writeArgb(int[] argb, int width, int height, Image image) {
        Image.Plane[] planes = image.getPlanes();
        ByteBuffer yPlane = planes[0].getBuffer();
        ByteBuffer uPlane = planes[1].getBuffer();
        ByteBuffer vPlane = planes[2].getBuffer();
        int yRow = planes[0].getRowStride();
        int yPixel = planes[0].getPixelStride();
        int uRow = planes[1].getRowStride();
        int uPixel = planes[1].getPixelStride();
        int vRow = planes[2].getRowStride();
        int vPixel = planes[2].getPixelStride();
        for (int row = 0; row < height; row++) {
            int base = row * yRow;
            int source = row * width;
            for (int col = 0; col < width; col++) {
                int color = argb[source + col];
                int r = (color >> 16) & 0xff;
                int g = (color >> 8) & 0xff;
                int b = color & 0xff;
                yPlane.put(base + col * yPixel, (byte) (((66 * r + 129 * g + 25 * b + 128) >> 8) + 16));
            }
        }
        for (int row = 0; row < height / 2; row++) {
            for (int col = 0; col < width / 2; col++) {
                int color = argb[row * 2 * width + col * 2];
                int r = (color >> 16) & 0xff;
                int g = (color >> 8) & 0xff;
                int b = color & 0xff;
                uPlane.put(
                        row * uRow + col * uPixel,
                        (byte) (((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128));
                vPlane.put(
                        row * vRow + col * vPixel,
                        (byte) (((112 * r - 94 * g - 18 * b + 128) >> 8) + 128));
            }
        }
    }

    /** Maps pixels of the converted video to the decoded frame: crop, turn upright and scale. */
    private static final class PixelMap {
        private final int mOutWidth;
        private final int mOutHeight;
        private final int mRotation;
        private final RectF mCrop;
        private final int mVideoWidth;
        private final int mVideoHeight;
        private int[] mLuma;
        private int[] mChromaU;
        private int[] mChromaV;
        private final int[] mKey = new int[11];

        /**
         * @param videoWidth Width of the video as stored, before turning it upright. Decoded
         *     frames can be a few pixels larger (padding); the extra pixels are ignored.
         * @param videoHeight Height of the video as stored.
         */
        PixelMap(
                int outWidth,
                int outHeight,
                int rotation,
                RectF crop,
                int videoWidth,
                int videoHeight) {
            mOutWidth = outWidth;
            mOutHeight = outHeight;
            mRotation = rotation;
            mCrop = new RectF(crop);
            mVideoWidth = videoWidth;
            mVideoHeight = videoHeight;
        }

        void copy(Image source, Image target) {
            Image.Plane[] from = source.getPlanes();
            ensureMaps(source, from);
            ByteBuffer fromY = from[0].getBuffer();
            ByteBuffer fromU = from[1].getBuffer();
            ByteBuffer fromV = from[2].getBuffer();
            Image.Plane[] to = target.getPlanes();
            ByteBuffer toY = to[0].getBuffer();
            ByteBuffer toU = to[1].getBuffer();
            ByteBuffer toV = to[2].getBuffer();
            int yRow = to[0].getRowStride();
            int yPixel = to[0].getPixelStride();
            int uRow = to[1].getRowStride();
            int uPixel = to[1].getPixelStride();
            int vRow = to[2].getRowStride();
            int vPixel = to[2].getPixelStride();
            int i = 0;
            for (int row = 0; row < mOutHeight; row++) {
                int base = row * yRow;
                for (int col = 0; col < mOutWidth; col++) {
                    toY.put(base + col * yPixel, fromY.get(mLuma[i++]));
                }
            }
            i = 0;
            for (int row = 0; row < mOutHeight / 2; row++) {
                for (int col = 0; col < mOutWidth / 2; col++) {
                    toU.put(row * uRow + col * uPixel, fromU.get(mChromaU[i]));
                    toV.put(row * vRow + col * vPixel, fromV.get(mChromaV[i]));
                    i++;
                }
            }
        }

        private void ensureMaps(Image source, Image.Plane[] planes) {
            Rect frame = source.getCropRect();
            int left = 0;
            int top = 0;
            int width = source.getWidth();
            int height = source.getHeight();
            if (frame != null && frame.width() > 0 && frame.height() > 0) {
                left = frame.left;
                top = frame.top;
                width = frame.width();
                height = frame.height();
            }
            if (mVideoWidth > 0) width = Math.min(width, mVideoWidth);
            if (mVideoHeight > 0) height = Math.min(height, mVideoHeight);
            // 10-bit frames (P010) store each sample in 2 bytes, little-endian, with the value in
            // the top bits: the second byte holds its 8 most significant bits.
            int highByte = source.getFormat() == ImageFormat.YCBCR_P010 ? 1 : 0;
            int[] key = {
                planes[0].getRowStride(), planes[0].getPixelStride(),
                planes[1].getRowStride(), planes[1].getPixelStride(),
                planes[2].getRowStride(), planes[2].getPixelStride(),
                left, top, width, height, highByte
            };
            if (mLuma != null && java.util.Arrays.equals(key, mKey)) return;
            System.arraycopy(key, 0, mKey, 0, key.length);

            boolean turned = mRotation == 90 || mRotation == 270;
            int uprightWidth = turned ? height : width;
            int uprightHeight = turned ? width : height;
            float cropX = mCrop.left * uprightWidth;
            float cropY = mCrop.top * uprightHeight;
            float cropWidth = mCrop.width() * uprightWidth;
            float cropHeight = mCrop.height() * uprightHeight;

            mLuma = new int[mOutWidth * mOutHeight];
            mChromaU = new int[(mOutWidth / 2) * (mOutHeight / 2)];
            mChromaV = new int[(mOutWidth / 2) * (mOutHeight / 2)];
            int i = 0;
            for (int row = 0; row < mOutHeight; row++) {
                int y = clamp((int) (cropY + (row + 0.5f) * cropHeight / mOutHeight), 0, uprightHeight - 1);
                for (int col = 0; col < mOutWidth; col++) {
                    int x = clamp((int) (cropX + (col + 0.5f) * cropWidth / mOutWidth), 0, uprightWidth - 1);
                    int sx = clamp(sourceX(x, y, width, height), 0, width - 1);
                    int sy = clamp(sourceY(x, y, width, height), 0, height - 1);
                    mLuma[i++] = (top + sy) * key[0] + (left + sx) * key[1] + highByte;
                    if ((row & 1) == 0 && (col & 1) == 0 && row / 2 < mOutHeight / 2
                            && col / 2 < mOutWidth / 2) {
                        int cx = (left + sx) / 2;
                        int cy = (top + sy) / 2;
                        int index = (row / 2) * (mOutWidth / 2) + col / 2;
                        mChromaU[index] = cy * key[2] + cx * key[3] + highByte;
                        mChromaV[index] = cy * key[4] + cx * key[5] + highByte;
                    }
                }
            }
        }

        /** Column in the stored frame for a point in the upright frame. */
        private int sourceX(int x, int y, int width, int height) {
            switch (mRotation) {
                case 90:
                    return y;
                case 180:
                    return width - 1 - x;
                case 270:
                    return width - 1 - y;
                default:
                    return x;
            }
        }

        /** Row in the stored frame for a point in the upright frame. */
        private int sourceY(int x, int y, int width, int height) {
            switch (mRotation) {
                case 90:
                    return height - 1 - x;
                case 180:
                    return height - 1 - y;
                case 270:
                    return x;
                default:
                    return y;
            }
        }
    }

    /** Encodes frames to an H.264 MP4 file at 20 frames per second, without sound. */
    private static final class VideoEncoder {
        private final MediaCodec mCodec;
        private final MediaMuxer mMuxer;
        private final MediaCodec.BufferInfo mInfo = new MediaCodec.BufferInfo();
        private final int mWidth;
        private final int mHeight;
        private int mTrack = -1;
        private boolean mMuxerStarted;
        private boolean mMuxerStopped;
        private long mLastPtsUs = -1;

        VideoEncoder(File out, int width, int height) throws IOException {
            mWidth = width;
            mHeight = height;
            MediaFormat format =
                    MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
            format.setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            format.setInteger(
                    MediaFormat.KEY_BIT_RATE, Math.max(500_000, (int) (width * height * 20 * 0.12f)));
            format.setInteger(MediaFormat.KEY_FRAME_RATE, 20);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            MediaCodec codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            MediaMuxer muxer;
            try {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                codec.start();
                muxer = new MediaMuxer(out.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            } catch (IOException | RuntimeException e) {
                codec.release();
                throw e;
            }
            mCodec = codec;
            mMuxer = muxer;
        }

        void encodeArgb(int[] argb, long ptsUs) {
            int index = dequeueInput();
            Image image = mCodec.getInputImage(index);
            if (image == null) throw new IllegalStateException("No encoder input image");
            writeArgb(argb, mWidth, mHeight, image);
            queue(index, ptsUs);
        }

        void encodeMapped(Image source, PixelMap map, long ptsUs) {
            int index = dequeueInput();
            Image image = mCodec.getInputImage(index);
            if (image == null) throw new IllegalStateException("No encoder input image");
            map.copy(source, image);
            queue(index, ptsUs);
        }

        private int dequeueInput() {
            for (int tries = 0; tries < 1000; tries++) {
                int index = mCodec.dequeueInputBuffer(10_000);
                if (index >= 0) return index;
                drain(false);
            }
            throw new IllegalStateException("Encoder is stuck");
        }

        private void queue(int index, long ptsUs) {
            if (ptsUs <= mLastPtsUs) ptsUs = mLastPtsUs + 1;
            mLastPtsUs = ptsUs;
            mCodec.queueInputBuffer(index, 0, mWidth * mHeight * 3 / 2, ptsUs, 0);
            drain(false);
        }

        void finish() {
            int index = dequeueInput();
            mCodec.queueInputBuffer(
                    index, 0, 0, Math.max(0, mLastPtsUs + 1), MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            drain(true);
            if (!mMuxerStarted) throw new IllegalStateException("No video was written");
            mMuxer.stop();
            mMuxerStopped = true;
        }

        private void drain(boolean untilEnd) {
            int idle = 0;
            while (true) {
                int index = mCodec.dequeueOutputBuffer(mInfo, untilEnd ? 10_000 : 0);
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!untilEnd) return;
                    if (++idle > 500) throw new IllegalStateException("Encoder timed out");
                    continue;
                }
                idle = 0;
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!mMuxerStarted) {
                        mTrack = mMuxer.addTrack(mCodec.getOutputFormat());
                        mMuxer.start();
                        mMuxerStarted = true;
                    }
                    continue;
                }
                if (index < 0) continue;
                ByteBuffer data = mCodec.getOutputBuffer(index);
                boolean end = (mInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                if ((mInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) mInfo.size = 0;
                if (mInfo.size > 0 && data != null && mMuxerStarted) {
                    data.position(mInfo.offset);
                    data.limit(mInfo.offset + mInfo.size);
                    mMuxer.writeSampleData(mTrack, data, mInfo);
                }
                mCodec.releaseOutputBuffer(index, false);
                if (end) return;
            }
        }

        void release() {
            try {
                mCodec.stop();
            } catch (Exception e) {
                // Ignore.
            }
            try {
                mCodec.release();
            } catch (Exception e) {
                // Ignore.
            }
            if (mMuxerStarted && !mMuxerStopped) {
                try {
                    mMuxer.stop();
                } catch (Exception e) {
                    // Ignore.
                }
            }
            try {
                mMuxer.release();
            } catch (Exception e) {
                // Ignore.
            }
        }
    }

    /** Shows the picture with a frame shaped like the screen that can be moved and resized. */
    private static final class CropView extends View {
        private final Bitmap mBitmap;
        private final float mAspect;
        private final RectF mImage = new RectF();
        private final RectF mFrame = new RectF();
        private final Paint mBitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Paint mShade = new Paint();
        private final Paint mBorder = new Paint();
        private final ScaleGestureDetector mScaleDetector;
        private float mLastX;
        private float mLastY;

        CropView(Context context, Bitmap bitmap, float aspect) {
            super(context);
            mBitmap = bitmap;
            mAspect = aspect;
            mShade.setColor(0xA0000000);
            mBorder.setColor(Color.WHITE);
            mBorder.setStyle(Paint.Style.STROKE);
            mBorder.setStrokeWidth(
                    TypedValue.applyDimension(
                            TypedValue.COMPLEX_UNIT_DIP, 2, getResources().getDisplayMetrics()));
            mScaleDetector =
                    new ScaleGestureDetector(
                            context,
                            new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                                @Override
                                public boolean onScale(ScaleGestureDetector detector) {
                                    float factor = detector.getScaleFactor();
                                    if (factor > 0f) resizeFrame(1f / factor);
                                    return true;
                                }
                            });
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            float pad =
                    TypedValue.applyDimension(
                            TypedValue.COMPLEX_UNIT_DIP, 16, getResources().getDisplayMetrics());
            float availableWidth = Math.max(1f, w - 2 * pad);
            float availableHeight = Math.max(1f, h - 2 * pad);
            float scale =
                    Math.min(
                            availableWidth / mBitmap.getWidth(),
                            availableHeight / mBitmap.getHeight());
            float bitmapWidth = mBitmap.getWidth() * scale;
            float bitmapHeight = mBitmap.getHeight() * scale;
            mImage.set(
                    (w - bitmapWidth) / 2f,
                    (h - bitmapHeight) / 2f,
                    (w + bitmapWidth) / 2f,
                    (h + bitmapHeight) / 2f);
            float frameWidth = mImage.width();
            float frameHeight = frameWidth / mAspect;
            if (frameHeight > mImage.height()) {
                frameHeight = mImage.height();
                frameWidth = frameHeight * mAspect;
            }
            mFrame.set(
                    mImage.centerX() - frameWidth / 2f,
                    mImage.centerY() - frameHeight / 2f,
                    mImage.centerX() + frameWidth / 2f,
                    mImage.centerY() + frameHeight / 2f);
        }

        private void resizeFrame(float factor) {
            float maxWidth = Math.min(mImage.width(), mImage.height() * mAspect);
            float minWidth = maxWidth * 0.2f;
            float frameWidth = Math.max(minWidth, Math.min(maxWidth, mFrame.width() * factor));
            float frameHeight = frameWidth / mAspect;
            float centerX = mFrame.centerX();
            float centerY = mFrame.centerY();
            mFrame.set(
                    centerX - frameWidth / 2f,
                    centerY - frameHeight / 2f,
                    centerX + frameWidth / 2f,
                    centerY + frameHeight / 2f);
            keepInside();
            invalidate();
        }

        private void keepInside() {
            float dx = 0;
            float dy = 0;
            if (mFrame.left < mImage.left) {
                dx = mImage.left - mFrame.left;
            } else if (mFrame.right > mImage.right) {
                dx = mImage.right - mFrame.right;
            }
            if (mFrame.top < mImage.top) {
                dy = mImage.top - mFrame.top;
            } else if (mFrame.bottom > mImage.bottom) {
                dy = mImage.bottom - mFrame.bottom;
            }
            mFrame.offset(dx, dy);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            mScaleDetector.onTouchEvent(event);
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                mLastX = event.getX();
                mLastY = event.getY();
            } else if (action == MotionEvent.ACTION_POINTER_UP && event.getPointerCount() > 1) {
                int remaining = event.getActionIndex() == 0 ? 1 : 0;
                mLastX = event.getX(remaining);
                mLastY = event.getY(remaining);
            } else if (action == MotionEvent.ACTION_MOVE
                    && event.getPointerCount() == 1
                    && !mScaleDetector.isInProgress()) {
                float x = event.getX();
                float y = event.getY();
                mFrame.offset(x - mLastX, y - mLastY);
                keepInside();
                invalidate();
                mLastX = x;
                mLastY = y;
            }
            return true;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            canvas.drawBitmap(mBitmap, null, mImage, mBitmapPaint);
            float width = getWidth();
            float height = getHeight();
            canvas.drawRect(0, 0, width, mFrame.top, mShade);
            canvas.drawRect(0, mFrame.bottom, width, height, mShade);
            canvas.drawRect(0, mFrame.top, mFrame.left, mFrame.bottom, mShade);
            canvas.drawRect(mFrame.right, mFrame.top, width, mFrame.bottom, mShade);
            canvas.drawRect(mFrame, mBorder);
        }

        private static float fraction(float value) {
            return Math.max(0f, Math.min(1f, value));
        }

        /** The frame as fractions of the picture's width and height. */
        RectF getCrop() {
            float width = mImage.width();
            float height = mImage.height();
            if (width <= 0 || height <= 0) return new RectF(0, 0, 1, 1);
            return new RectF(
                    fraction((mFrame.left - mImage.left) / width),
                    fraction((mFrame.top - mImage.top) / height),
                    fraction((mFrame.right - mImage.left) / width),
                    fraction((mFrame.bottom - mImage.top) / height));
        }
    }
}
