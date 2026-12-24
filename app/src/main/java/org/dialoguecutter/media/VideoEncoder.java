package org.dialoguecutter.media;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.effect.Presentation;
import androidx.media3.transformer.Composition;
import androidx.media3.transformer.DefaultEncoderFactory;
import androidx.media3.transformer.EditedMediaItem;
import androidx.media3.transformer.EditedMediaItemSequence;
import androidx.media3.transformer.Effects;
import androidx.media3.transformer.ExportException;
import androidx.media3.transformer.ExportResult;
import androidx.media3.transformer.Transformer;
import androidx.media3.transformer.VideoEncoderSettings;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.dialoguecutter.cut.CutPlan;
import org.dialoguecutter.cut.Span;

/** Re-encodes pieces of the picture with Media3 Transformer, one at a time. */
@UnstableApi
public final class VideoEncoder implements Closeable {
    /** Jumping to the next scene can take long on a slow card, during which nothing is written. */
    private static final long LONGEST_SILENCE_MS = 120_000;

    private final Context context;
    private final Uri movie;
    private final int height;
    private final int bitrate;
    private final HandlerThread thread = new HandlerThread("Encoder");
    private final Handler handler;

    public VideoEncoder(Context context, Uri movie, int height, int bitrate) {
        this.context = context;
        this.movie = movie;
        this.height = height;
        this.bitrate = bitrate;
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    /**
     * Encodes the given stretches into {@code target}, and returns when the piece is complete.
     * Frame times in the piece are planned times, counted from the start of the piece.
     */
    public void encode(List<Span> spans, File target, Task task) throws IOException {
        File unfinished = Spool.unfinished(target);
        if (unfinished.exists() && !unfinished.delete()) {
            throw new IOException("Could not replace a temporary file");
        }
        CompletableFuture<ExportResult> result = new CompletableFuture<>();
        SpoolMuxer.Factory muxer = new SpoolMuxer.Factory();
        Transformer[] running = new Transformer[1];
        handler.post(() -> {
            try {
                running[0] = transformer(muxer, result);
                running[0].start(composition(spans), target.getAbsolutePath());
            } catch (RuntimeException e) {
                result.completeExceptionally(e);
            }
        });
        double length = CutPlan.lengthUs(spans);
        try {
            while (true) {
                try {
                    result.get(500, TimeUnit.MILLISECONDS);
                    break;
                } catch (TimeoutException stillRunning) {
                    task.check();
                    task.progress(Math.min(1, muxer.writtenUs() / length));
                }
            }
            Spool.publish(target);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException();
        } catch (ExecutionException e) {
            throw new IOException("Encoding failed", e.getCause());
        } finally {
            if (!result.isDone()) stop(running);
        }
    }

    private void stop(Transformer[] running) {
        CompletableFuture<Void> stopped = new CompletableFuture<>();
        handler.post(() -> {
            try {
                if (running[0] != null) running[0].cancel();
            } catch (RuntimeException ignored) {
                // It has already ended.
            }
            stopped.complete(null);
        });
        boolean interrupted = Thread.interrupted();
        try {
            stopped.get(10, TimeUnit.SECONDS);
        } catch (InterruptedException | ExecutionException | TimeoutException ignored) {
            // The process will release the codecs.
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private Transformer transformer(SpoolMuxer.Factory muxer, CompletableFuture<ExportResult> result) {
        // Asking for a bitrate also makes sure that Transformer always encodes. Left to itself it
        // copies a piece that starts at 0 and needs no scaling, which then has other headers than
        // the rest of the movie.
        DefaultEncoderFactory encoders = new DefaultEncoderFactory.Builder(context)
                .setRequestedVideoEncoderSettings(new VideoEncoderSettings.Builder()
                        .setBitrate(bitrate)
                        .setiFrameIntervalSeconds(2)
                        .build())
                .build();
        return new Transformer.Builder(context)
                .setLooper(thread.getLooper())
                .setMuxerFactory(muxer)
                .setEncoderFactory(encoders)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setMaxDelayBetweenMuxerSamplesMs(LONGEST_SILENCE_MS)
                .addListener(new Transformer.Listener() {
                    @Override
                    public void onCompleted(Composition composition, ExportResult r) {
                        result.complete(r);
                    }

                    @Override
                    public void onError(Composition c, ExportResult r, ExportException e) {
                        result.completeExceptionally(e);
                    }
                })
                .build();
    }

    private Composition composition(List<Span> spans) {
        List<EditedMediaItem> items = new ArrayList<>();
        Effects size = new Effects(Collections.emptyList(),
                Collections.singletonList(Presentation.createForHeight(height)));
        for (Span s : spans) {
            MediaItem item = new MediaItem.Builder()
                    .setUri(movie)
                    .setClippingConfiguration(new MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionUs(s.startUs)
                            .setEndPositionUs(s.endUs)
                            .build())
                    .build();
            items.add(new EditedMediaItem.Builder(item).setRemoveAudio(true).setEffects(size).build());
        }
        return new Composition.Builder(new EditedMediaItemSequence.Builder(items).build()).build();
    }

    @Override
    public void close() {
        thread.quitSafely();
    }

    /**
     * Bits per second to encode with. Media3's own choice for the size and frame rate is the upper
     * limit. Below that, half again as much as the source uses is enough for H.264, and twice for
     * the more efficient newer formats; a device's encoder needs more bits than the one that made
     * the movie. More would only cost storage and time.
     */
    public static int bitrate(MovieInfo movie, int outputHeight) {
        double scale = Math.min(1, outputHeight / (double) movie.height);
        double pixels = movie.width * (double) movie.height * scale * scale;
        double limit = pixels * movie.frameRate * 0.14;
        double source = movie.videoBitrate * scale * scale
                * (MimeTypes.VIDEO_H264.equals(movie.videoMime) ? 1.5 : 2);
        return (int) Math.max(500_000, Math.max(limit / 2, Math.min(limit, source)));
    }
}
