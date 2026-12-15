package app.streamiocast.extension;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.system.Os;
import android.util.Log;

import java.io.File;

/**
 * The ffmpeg and ffprobe that the patch adds to the app's native libraries
 * (scripts/build-ffmpeg-android.sh). Stremio's streaming server finds them through FFMPEG_BIN and
 * FFPROBE_BIN, which turns on its HLS converter (/hlsv2/): the Chromecast then gets the video as it
 * is and the audio as stereo AAC, as desktop Stremio does it.
 */
final class Ffmpeg {
    static final String FFMPEG = "libstreamiocast_ffmpeg.so";
    static final String FFPROBE = "libstreamiocast_ffprobe.so";

    private Ffmpeg() {
    }

    /**
     * Sets FFMPEG_BIN and FFPROBE_BIN for Stremio's server. Called in Application.onCreate of every
     * process, before the server process starts Node, which reads them once at start.
     */
    static void exportForServer(Context context) {
        try {
            File ffmpeg = binary(context, FFMPEG);
            File ffprobe = binary(context, FFPROBE);
            if (ffmpeg == null || ffprobe == null) {
                Log.w(CastHook.TAG, "ffmpeg not in the native libraries, no audio conversion for casting");
                return;
            }
            Os.setenv("FFMPEG_BIN", ffmpeg.getAbsolutePath(), true);
            Os.setenv("FFPROBE_BIN", ffprobe.getAbsolutePath(), true);
        } catch (Throwable t) {
            Log.w(CastHook.TAG, "Could not set FFMPEG_BIN", t);
        }
    }

    /** Whether the binaries are installed, so the server has its HLS converter. */
    static boolean installed(Context context) {
        return binary(context, FFMPEG) != null && binary(context, FFPROBE) != null;
    }

    /**
     * Asks Stremio's server for the HLS master playlist at {@code hlsUrl}, over Wi-Fi as the
     * Chromecast will. The server probes the stream first, which for a torrent can take a while.
     *
     * @return Null if it answers with a playlist, else what went wrong.
     */
    static String checkConverter(Context context, String hlsUrl) {
        try {
            java.net.URL url = new java.net.URL(hlsUrl);
            android.net.Network network = MediaUrls.lanNetwork(context);
            java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                    (network != null ? network.openConnection(url) : url.openConnection());
            try {
                c.setConnectTimeout(5000);
                c.setReadTimeout(45_000);
                int code = c.getResponseCode();
                if (code >= 400) return "HTTP " + code;
                byte[] start = new byte[7];
                int n = 0;
                java.io.InputStream in = c.getInputStream();
                while (n < start.length) {
                    int read = in.read(start, n, start.length - n);
                    if (read < 0) break;
                    n += read;
                }
                return n == start.length
                        && new String(start, java.nio.charset.StandardCharsets.US_ASCII).equals("#EXTM3U")
                        ? null : "not a playlist";
            } finally {
                c.disconnect();
            }
        } catch (java.io.IOException | RuntimeException e) {
            return e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
        }
    }

    private static File binary(Context context, String name) {
        ApplicationInfo info = context.getApplicationInfo();
        if (info == null || info.nativeLibraryDir == null) return null;
        File file = new File(info.nativeLibraryDir, name);
        return file.isFile() && file.canExecute() ? file : null;
    }
}
