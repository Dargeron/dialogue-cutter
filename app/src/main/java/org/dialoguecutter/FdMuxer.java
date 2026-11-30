package org.dialoguecutter;

import android.media.MediaCodec.BufferInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Build;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.Metadata;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.MediaFormatUtil;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.container.Mp4LocationData;
import androidx.media3.muxer.Muxer;
import com.google.common.collect.ImmutableList;
import java.io.FileDescriptor;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;

/**
 * A {@link Muxer} that writes an MP4 into an already-open file descriptor instead of a file path.
 *
 * <p>Transformer's built-in muxers only accept a path, so the app used to export into its cache
 * directory and copy the result into the chosen output folder afterwards. Android deletes cache
 * files on its own when storage runs low, which is exactly what happens while a full-length movie
 * is being written there, so the export "finished" into a file that no longer existed. Writing
 * straight into the document the user picked avoids the cache, and needs half the free space.
 *
 * <p>This mirrors Media3 1.5.1's package-private {@code FrameworkMuxer}, so the output is produced
 * by the same platform {@link MediaMuxer} as before.
 */
@UnstableApi
final class FdMuxer implements Muxer {

  /** Creates {@link FdMuxer}s that write to one file descriptor. The path passed in is ignored. */
  static final class Factory implements Muxer.Factory {
    private final FileDescriptor fd;

    /**
     * @param fd A seekable, writable descriptor for a regular file. The caller keeps ownership
     *     and must keep it open until the export has ended, then close it.
     */
    Factory(FileDescriptor fd) {
      this.fd = fd;
    }

    @Override
    public Muxer create(String path) throws MuxerException {
      try {
        return new FdMuxer(new MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4));
      } catch (IOException | RuntimeException e) {
        throw new MuxerException("Could not open the output file for writing", e);
      }
    }

    @Override
    public ImmutableList<String> getSupportedSampleMimeTypes(@C.TrackType int trackType) {
      if (trackType == C.TRACK_TYPE_VIDEO) {
        ImmutableList.Builder<String> types =
            new ImmutableList.Builder<String>()
                .add(MimeTypes.VIDEO_H264, MimeTypes.VIDEO_H263, MimeTypes.VIDEO_MP4V)
                .add(MimeTypes.VIDEO_H265);
        if (Build.VERSION.SDK_INT >= 34) {
          types.add(MimeTypes.VIDEO_AV1);
        }
        return types.build();
      } else if (trackType == C.TRACK_TYPE_AUDIO) {
        return ImmutableList.of(MimeTypes.AUDIO_AAC, MimeTypes.AUDIO_AMR_NB, MimeTypes.AUDIO_AMR_WB);
      }
      return ImmutableList.of();
    }
  }

  private static final class Track implements TrackToken {
    final int index;

    Track(int index) {
      this.index = index;
    }
  }

  private final MediaMuxer mediaMuxer;
  private final Map<Track, Long> presentationTimeOffsetsUs = new HashMap<>();
  private boolean started;
  private boolean released;

  private FdMuxer(MediaMuxer mediaMuxer) {
    this.mediaMuxer = mediaMuxer;
  }

  @Override
  public TrackToken addTrack(Format format) throws MuxerException {
    String mimeType = format.sampleMimeType;
    if (mimeType == null) {
      throw new MuxerException("Track has no sample MIME type: " + format, null);
    }
    MediaFormat mediaFormat;
    if (MimeTypes.isVideo(mimeType)) {
      mediaFormat = MediaFormat.createVideoFormat(mimeType, format.width, format.height);
      MediaFormatUtil.maybeSetColorInfo(mediaFormat, format.colorInfo);
      try {
        mediaMuxer.setOrientationHint(format.rotationDegrees);
      } catch (RuntimeException e) {
        throw new MuxerException("Could not set rotation " + format.rotationDegrees, e);
      }
    } else {
      mediaFormat = MediaFormat.createAudioFormat(mimeType, format.sampleRate, format.channelCount);
      MediaFormatUtil.maybeSetString(mediaFormat, MediaFormat.KEY_LANGUAGE, format.language);
    }
    MediaFormatUtil.setCsdBuffers(mediaFormat, format.initializationData);
    try {
      return new Track(mediaMuxer.addTrack(mediaFormat));
    } catch (RuntimeException e) {
      throw new MuxerException("Could not add track " + format, e);
    }
  }

  @Override
  public void writeSampleData(TrackToken trackToken, ByteBuffer data, BufferInfo bufferInfo)
      throws MuxerException {
    Track track = (Track) trackToken;
    long presentationTimeUs = bufferInfo.presentationTimeUs;
    if (!started) {
      // Before Android 11, MediaMuxer rejects negative timestamps, so shift that track forward.
      if (Build.VERSION.SDK_INT < 30 && presentationTimeUs < 0) {
        presentationTimeOffsetsUs.put(track, -presentationTimeUs);
      }
      start();
    }
    Long offsetUs = presentationTimeOffsetsUs.get(track);
    if (offsetUs != null) {
      presentationTimeUs += offsetUs;
      bufferInfo.set(bufferInfo.offset, bufferInfo.size, presentationTimeUs, bufferInfo.flags);
    }
    try {
      mediaMuxer.writeSampleData(track.index, data, bufferInfo);
    } catch (RuntimeException e) {
      throw new MuxerException(
          "Could not write sample at " + presentationTimeUs + "us, size " + bufferInfo.size, e);
    }
  }

  @Override
  public void addMetadataEntry(Metadata.Entry metadataEntry) {
    if (metadataEntry instanceof Mp4LocationData) {
      Mp4LocationData location = (Mp4LocationData) metadataEntry;
      mediaMuxer.setLocation(location.latitude, location.longitude);
    }
  }

  @Override
  public void close() throws MuxerException {
    if (released) {
      return;
    }
    try {
      if (!started) {
        start();
      }
      started = false;
      stop();
    } catch (RuntimeException e) {
      throw new MuxerException("Could not finish writing the output file", e);
    } finally {
      mediaMuxer.release();
      released = true;
    }
  }

  private void start() throws MuxerException {
    try {
      mediaMuxer.start();
    } catch (RuntimeException e) {
      throw new MuxerException("Could not start the muxer", e);
    }
    started = true;
  }

  /**
   * Stops the muxer. Before Android 11 a failed stop() leaves MediaMuxer in the started state, so
   * the release() that follows would throw again and hide the real error; mark it stopped first,
   * as Media3's FrameworkMuxer does.
   */
  private void stop() {
    try {
      mediaMuxer.stop();
    } catch (RuntimeException e) {
      if (Build.VERSION.SDK_INT < 30) {
        try {
          Field stoppedField = MediaMuxer.class.getDeclaredField("MUXER_STATE_STOPPED");
          stoppedField.setAccessible(true);
          Field stateField = MediaMuxer.class.getDeclaredField("mState");
          stateField.setAccessible(true);
          stateField.set(mediaMuxer, stoppedField.get(mediaMuxer));
        } catch (Exception ignored) {
          // Best effort only.
        }
      }
      throw e;
    }
  }
}
