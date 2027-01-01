package us.shandian.giga.get;

import com.github.bravepipeproject.sabr.SabrStreamInfo;

import androidx.annotation.Nullable;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * Serializable SABR download state carried in {@link DownloadMission#braveArbitraryData}, so it
 * is persisted with the mission metadata file (like PipePipe's `sabrCheckpoint` field, but
 * without adding fields to the upstream mission class).
 */
public final class SabrMissionState implements Serializable {
    private static final long serialVersionUID = 1L;

    @Nullable
    public SabrStreamInfo info;
    public boolean started;
    @Nullable
    public String workDirPath;
    public List<Resource> resources = new ArrayList<Resource>();

    /** Per-resource resume checkpoint. */
    public static final class Resource implements Serializable {
        private static final long serialVersionUID = 1L;

        public int index;
        public int itag;
        @Nullable
        public String xtags;
        @Nullable
        public String tempPath;
        public long lastModified;
        public int nextSequence;
        public long bytesWritten;
        public int initializationBytes;
    }
}
