package app.streamiocast.extension;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class DebugLogTest {
    @Test
    public void linksAreCutToTheirHost() {
        assertEquals("DLNA: loading http://192.168.1.5:11470/\u2026 (video/mp4) on TV",
                DebugLog.redact("DLNA: loading http://192.168.1.5:11470/abc/0?x=1 (video/mp4) on TV"));
        assertEquals("Stream: https://real-debrid.example/\u2026",
                DebugLog.redact("Stream: https://real-debrid.example/d/TOKEN123/movie.mkv"));
        assertEquals("from https://host.example/\u2026 and \"http://a.b/\u2026\"",
                DebugLog.redact("from https://host.example/x?t=SECRET and \"http://a.b/c\""));
        assertEquals("no link here", DebugLog.redact("no link here"));
    }
}
