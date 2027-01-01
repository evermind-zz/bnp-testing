package us.shandian.giga.get;

import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.extractor.stream.DeliveryMethod;
import org.schabi.newpipe.extractor.stream.Stream;
import org.schabi.newpipe.extractor.stream.VideoStream;

import androidx.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;

/** SABR stream compatibility helpers for the download paths (adapted from PipePipeClient). */
public final class SabrDownloadStreamHelper {

    private SabrDownloadStreamHelper() {
    }

    public static boolean containsSabrResource(
            @Nullable final MissionRecoveryInfo[] recoveryInfo) {
        if (recoveryInfo != null) {
            for (final MissionRecoveryInfo recovery : recoveryInfo) {
                if (recovery != null && recovery.isSabr()) {
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean containsSabrStream(@Nullable final Stream selectedStream,
                                             @Nullable final Stream secondaryStream) {
        return isSabr(selectedStream) || isSabr(secondaryStream);
    }

    public static boolean isSabr(@Nullable final Stream stream) {
        return stream != null && stream.getDeliveryMethod() == DeliveryMethod.SABR;
    }

    /** Audio candidates compatible with the given video stream's delivery method. */
    public static List<AudioStream> audioStreamsForVideo(
            @Nullable final List<AudioStream> audioStreams,
            @Nullable final VideoStream videoStream) {
        if (audioStreams == null || audioStreams.isEmpty()) {
            return audioStreams;
        }
        final List<AudioStream> result = new ArrayList<AudioStream>();
        for (final AudioStream audioStream : audioStreams) {
            if (isSabr(audioStream) == isSabr(videoStream)) {
                result.add(audioStream);
            }
        }
        return result;
    }

    /**
     * A secondary (audio) stream is compatible when both streams are SABR or both are not.
     */
    public static boolean isCompatibleSecondaryStream(@Nullable final Stream selectedStream,
                                                      @Nullable final Stream secondaryStream) {
        if (secondaryStream == null) {
            return true;
        }
        if (!isSabr(selectedStream) && !isSabr(secondaryStream)) {
            return true;
        }
        return isSabr(selectedStream) && isSabr(secondaryStream);
    }
}
