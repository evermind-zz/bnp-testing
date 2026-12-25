package us.shandian.giga.postprocessing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class SponsorCutContainerTest {
    private static List<String> codecs(final String... values) {
        return Arrays.asList(values);
    }

    @Test
    public void h264WithAacMapsToMp4() {
        assertEquals("mp4", SponsorCutPostprocessing.containerFor(
                "both", codecs("h264"), codecs("aac")));
        assertEquals("mp4", SponsorCutPostprocessing.containerFor(
                "both", codecs("h264"), Collections.emptyList()));
        assertEquals("mp4", SponsorCutPostprocessing.containerFor(
                "video", codecs("h264"), codecs("opus")));
    }

    @Test
    public void webmCodecsMapToWebm() {
        assertEquals("webm", SponsorCutPostprocessing.containerFor(
                "both", codecs("vp9"), codecs("opus")));
        assertEquals("webm", SponsorCutPostprocessing.containerFor(
                "both", codecs("av1"), codecs("vorbis")));
        assertEquals("webm", SponsorCutPostprocessing.containerFor(
                "video", codecs("vp8"), Collections.emptyList()));
    }

    @Test
    public void audioOnlyKindsMapByCodec() {
        assertEquals("mp4", SponsorCutPostprocessing.containerFor(
                "audio", Collections.emptyList(), codecs("aac")));
        assertEquals("mp3", SponsorCutPostprocessing.containerFor(
                "audio", Collections.emptyList(), codecs("mp3")));
        assertEquals("ogg", SponsorCutPostprocessing.containerFor(
                "audio", Collections.emptyList(), codecs("opus")));
        assertEquals("ogg", SponsorCutPostprocessing.containerFor(
                "audio", Collections.emptyList(), codecs("vorbis")));
    }

    @Test
    public void incompatibleCombinationsReturnNull() {
        // h264 video with a non-aac audio track cannot go into mp4 output
        assertNull(SponsorCutPostprocessing.containerFor(
                "both", codecs("h264"), codecs("opus")));
        // vp9 video with aac audio is neither a valid mp4 nor webm set
        assertNull(SponsorCutPostprocessing.containerFor(
                "both", codecs("vp9"), codecs("aac")));
        // hevc is not supported by the binary's decoder/parser set
        assertNull(SponsorCutPostprocessing.containerFor(
                "both", codecs("hevc"), codecs("aac")));
        assertNull(SponsorCutPostprocessing.containerFor(
                "both", Collections.emptyList(), Collections.emptyList()));
        assertNull(SponsorCutPostprocessing.containerFor(
                "audio", Collections.emptyList(), Collections.emptyList()));
    }
}
