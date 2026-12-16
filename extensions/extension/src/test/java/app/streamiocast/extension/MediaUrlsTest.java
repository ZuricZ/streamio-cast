package app.streamiocast.extension;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class MediaUrlsTest {
    private static final String IP = "192.168.1.23";

    @Test
    public void rewritesStremioServerUrls() {
        assertEquals("http://192.168.1.23:11470/abc/0",
                MediaUrls.rewriteLoopback("http://127.0.0.1:11470/abc/0", IP));
        assertEquals("http://192.168.1.23:11470/subtitles.vtt?from=x",
                MediaUrls.rewriteLoopback("http://localhost:11470/subtitles.vtt?from=x", IP));
        assertEquals("http://192.168.1.23/x", MediaUrls.rewriteLoopback("http://LOCALHOST/x", IP));
        assertEquals("http://user@192.168.1.23:11470/x", MediaUrls.rewriteLoopback("http://user@127.0.0.1:11470/x", IP));
    }

    @Test
    public void servesSubtitlesThroughThePhone() {
        assertEquals("http://192.168.1.23:11470/subtitles.vtt?from=https%3A%2F%2Fsubs.example.com%2Fa+b.srt",
                MediaUrls.subtitleUrl("https://subs.example.com/a b.srt", IP, 0));
        assertEquals("http://192.168.1.23:11470/subtitles.vtt?from=x",
                MediaUrls.subtitleUrl("http://127.0.0.1:11470/subtitles.vtt?from=x", IP, 0));
        // Stremio's player gets SRT links from its server; the Chromecast needs the WebVTT route.
        assertEquals("http://192.168.1.23:11470/subtitles.vtt?from=x&offset=-500",
                MediaUrls.subtitleUrl("http://127.0.0.1:11470/subtitles.srt?from=x", IP, -500));
        assertEquals(null, MediaUrls.subtitleUrl("https://subs.example.com/a.srt", null, 0));
    }

    @Test
    public void readsPlayerNames() {
        java.util.Map<String, String> map = new java.util.HashMap<>();
        StremioPlayer.parseInto(map, "load=Y;seek=O;;bad;play=");
        assertEquals("Y", map.get("load"));
        assertEquals("O", map.get("seek"));
        assertEquals(2, map.size());
    }

    @Test
    public void keepsOtherUrls() {
        String debrid = "https://download.example.com/dl/127.0.0.1/file.mkv";
        assertEquals(debrid, MediaUrls.rewriteLoopback(debrid, IP));
        assertEquals("http://127.0.0.10/x", MediaUrls.rewriteLoopback("http://127.0.0.10/x", IP));
        assertEquals("http://127.0.0.1/x", MediaUrls.rewriteLoopback("http://127.0.0.1/x", null));
        assertEquals("not a url", MediaUrls.rewriteLoopback("not a url", IP));
    }

    @Test
    public void detectsLoopback() {
        assertTrue(MediaUrls.isLoopback("http://127.0.0.1:11470/abc/0"));
        assertTrue(MediaUrls.isLoopback("http://localhost/abc"));
        assertFalse(MediaUrls.isLoopback("https://example.com/127.0.0.1"));
        assertFalse(MediaUrls.isLoopback(null));
        assertTrue(MediaUrls.isLoopback("http://0.0.0.0:11470/abc/0"));
        assertTrue(MediaUrls.isLoopback("http://[::1]:11470/abc/0"));
        assertFalse(MediaUrls.isLoopback("http://[fe80::1]:11470/abc/0"));
        assertEquals("http://192.168.1.23:11470/abc/0", MediaUrls.rewriteLoopback("http://[::1]:11470/abc/0", IP));
    }

    @Test
    public void titles() {
        assertEquals("Stremio", MediaUrls.titleFromSegment("0"));
        assertEquals("Stremio", MediaUrls.titleFromSegment(null));
        assertEquals("Movie.2024.mkv", MediaUrls.titleFromSegment("Movie.2024.mkv"));
    }

    @Test
    public void guessesContentTypes() {
        assertEquals("application/x-mpegurl", MediaUrls.guessContentType("http://h/x/master.m3u8?token=1"));
        assertEquals("application/x-mpegurl", MediaUrls.guessContentType("http://127.0.0.1:11470/hlsv2/abc/master"));
        assertEquals("application/dash+xml", MediaUrls.guessContentType("https://h/manifest.mpd"));
        assertEquals("video/webm", MediaUrls.guessContentType("https://h/a.webm"));
        assertEquals("video/x-matroska", MediaUrls.guessContentType("https://h/a.MKV#t=1"));
        assertEquals("video/mp4", MediaUrls.guessContentType("https://h/a.mp4"));
        // Torrent streams have no extension.
        assertEquals("video/mp4", MediaUrls.guessContentType("http://127.0.0.1:11470/abc/0"));
    }

    @Test
    public void hlsUrlAsksTheConverterForAacStereo() {
        String url = MediaUrls.hlsUrl("http://192.168.0.5:11470/abc/0?x=1&y=2", "192.168.0.5", "id1");
        assertEquals("http://192.168.0.5:11470/hlsv2/id1/master.m3u8"
                + "?mediaURL=http%3A%2F%2F192.168.0.5%3A11470%2Fabc%2F0%3Fx%3D1%26y%3D2"
                + "&videoCodecs=h264&videoCodecs=hevc&videoCodecs=vp9&videoCodecs=av1"
                + "&audioCodecs=aac&audioCodecs=mp3&audioCodecs=opus&maxAudioChannels=2", url);
    }

    @Test
    public void hlsIdIsStablePerStream() {
        assertEquals(MediaUrls.hlsId("http://h/a.mkv"), MediaUrls.hlsId("http://h/a.mkv"));
        org.junit.Assert.assertNotEquals(MediaUrls.hlsId("http://h/a.mkv"), MediaUrls.hlsId("http://h/b.mkv"));
        org.junit.Assert.assertTrue(MediaUrls.hlsId("http://h/a.mkv").matches("streamiocast-[0-9a-f]+"));
    }

    @Test
    public void isPlaylistOnlyForHlsAndDash() {
        org.junit.Assert.assertTrue(MediaUrls.isPlaylist("https://h/master.m3u8"));
        org.junit.Assert.assertTrue(MediaUrls.isPlaylist("https://h/manifest.mpd"));
        org.junit.Assert.assertFalse(MediaUrls.isPlaylist("https://h/a.mkv"));
        org.junit.Assert.assertFalse(MediaUrls.isPlaylist("http://127.0.0.1:11470/abc/0"));
    }

    @Test
    public void converterSideUrls() {
        String hls = MediaUrls.hlsUrl("http://127.0.0.1:11470/abc/0", "192.168.0.5", "id1");
        assertEquals(hls.replace("/id1/master.m3u8?", "/id1/video0/init.mp4?"), MediaUrls.hlsVideoInitUrl(hls));
        assertEquals("http://127.0.0.1:11470/hlsv2/probe?mediaURL=http%3A%2F%2F127.0.0.1%3A11470%2Fabc%2F0",
                MediaUrls.probeUrl("http://127.0.0.1:11470/abc/0"));
    }

    @Test
    public void findsTheSegmentAtAPosition() {
        String playlist = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXT-X-MAP:URI=\"video0/init.mp4?q\"\n"
                + "#EXTINF:6.000000,\nvideo0/segment1.m4s?q\n#EXTINF:6.000000,\nvideo0/segment2.m4s?q\n"
                + "#EXTINF:4.5,\nvideo0/segment3.m4s?q\n#EXT-X-ENDLIST";
        assertEquals("video0/segment1.m4s?q", MediaUrls.hlsSegmentAt(playlist, 0));
        assertEquals("video0/segment2.m4s?q", MediaUrls.hlsSegmentAt(playlist, 6));
        assertEquals("video0/segment3.m4s?q", MediaUrls.hlsSegmentAt(playlist, 15.9));
        assertEquals("video0/segment3.m4s?q", MediaUrls.hlsSegmentAt(playlist, 99));
        org.junit.Assert.assertNull(MediaUrls.hlsSegmentAt("#EXTM3U\n", 1));
    }

    @Test
    public void trackAndBaseOfAConverterAddress() {
        String hls = MediaUrls.hlsUrl("http://127.0.0.1:11470/abc/0", "192.168.0.5", "id1");
        assertEquals("http://192.168.0.5:11470/hlsv2/id1/", MediaUrls.hlsBase(hls));
        assertEquals(hls.replace("/master.m3u8?", "/audio0.m3u8?"), MediaUrls.hlsTrackUrl(hls, "audio0"));
    }
}
