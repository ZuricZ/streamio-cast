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

    /** Why the binaries cannot be used, for the error details; null if they can. */
    static String missing(Context context) {
        ApplicationInfo info = context.getApplicationInfo();
        if (info == null || info.nativeLibraryDir == null) return "no native library folder";
        for (String name : new String[]{FFMPEG, FFPROBE}) {
            File file = new File(info.nativeLibraryDir, name);
            if (!file.isFile()) return name + " is not in the app (patched without it?)";
            if (!file.canExecute()) return name + " cannot be run";
        }
        return null;
    }

    /** Whether the binaries are installed, so the server has its HLS converter. */
    static boolean installed(Context context) {
        return binary(context, FFMPEG) != null && binary(context, FFPROBE) != null;
    }

    /** Audio codecs a Chromecast plays itself; the converter leaves these as they are. */
    static final String[] CHROMECAST_AUDIO = {"aac", "mp3", "opus"};
    /** Video codecs the converter copies (it has no H.264 encoder in this ffmpeg build). */
    static final String[] COPIED_VIDEO = {"h264", "hevc", "vp9", "av1"};

    /**
     * Whether the stream's audio needs converting for a Chromecast, from the streams that Stremio's
     * server reports at {@code /hlsv2/probe} (ffprobe).
     *
     * @return Null if it does, else why not (the audio plays as it is, or the converter cannot help).
     */
    static String whyNotConvert(String probeJson) {
        try {
            org.json.JSONArray streams = new org.json.JSONObject(probeJson).getJSONArray("streams");
            String video = null, audio = null;
            for (int i = 0; i < streams.length(); i++) {
                org.json.JSONObject stream = streams.getJSONObject(i);
                String track = stream.optString("track"), codec = stream.optString("codec");
                if (video == null && "video".equals(track)) video = codec;
                if (audio == null && "audio".equals(track)) audio = codec;
            }
            if (audio == null) return "the stream has no audio";
            if (contains(CHROMECAST_AUDIO, audio)) return "not needed, the audio is " + audio;
            if (video != null && !contains(COPIED_VIDEO, video)) return "the video (" + video + ") would need converting too";
            return null;
        } catch (org.json.JSONException e) {
            return "could not read the stream's codecs";
        }
    }

    /**
     * Asks Stremio's server (on the phone) which codecs the stream has.
     *
     * @return Null if its audio should be converted, else why not.
     */
    static String checkCodecs(String sourceUrl) {
        String[] body = new String[1];
        String problem = get(MediaUrls.probeUrl(sourceUrl), null, body);
        return problem != null ? "the server could not read the stream (" + problem + ")" : whyNotConvert(body[0]);
    }

    /**
     * Asks Stremio's server for the HLS master playlist at {@code hlsUrl} and the start of its video
     * track, over Wi-Fi as the Chromecast will. The video track is what fails at once when the server
     * would have to encode the video, which this ffmpeg cannot.
     *
     * @return Null if both answer, else what went wrong.
     */
    static String checkConverter(Context context, String hlsUrl) {
        android.net.Network network = MediaUrls.lanNetwork(context);
        String[] body = new String[1];
        String problem = get(hlsUrl, network, body);
        if (problem != null) return problem;
        if (!body[0].startsWith("#EXTM3U")) return "not a playlist";
        problem = get(MediaUrls.hlsVideoInitUrl(hlsUrl), network, null);
        return problem == null ? null : "video track: " + problem;
    }

    /**
     * What the Chromecast gets when it asks the converter for the stream at {@code positionSec}:
     * for the video and the audio track, the playlist and the segment at that position, fetched
     * from the phone over Wi-Fi as the Chromecast does, with how long each took.
     */
    static String diagnose(Context context, String hlsUrl, double positionSec) {
        android.net.Network network = MediaUrls.lanNetwork(context);
        StringBuilder report = new StringBuilder();
        for (String track : new String[]{"video0", "audio0"}) {
            if (report.length() > 0) report.append("\n");
            report.append("• ").append(track.startsWith("video") ? "Video" : "Audio").append(": ");
            String[] body = new String[1];
            long start = android.os.SystemClock.uptimeMillis();
            String problem = get(MediaUrls.hlsTrackUrl(hlsUrl, track), network, body);
            if (problem != null) {
                report.append("playlist ").append(problem);
                continue;
            }
            String segment = MediaUrls.hlsSegmentAt(body[0], positionSec);
            if (segment == null) {
                report.append("no segment at ").append((long) positionSec).append(" s in the playlist");
                continue;
            }
            String name = segment.contains("?") ? segment.substring(0, segment.indexOf('?')) : segment;
            report.append(name.substring(name.lastIndexOf('/') + 1)).append(" ");
            long[] size = new long[1];
            start = android.os.SystemClock.uptimeMillis();
            problem = get(MediaUrls.hlsBase(hlsUrl) + segment, network, null, size);
            long ms = android.os.SystemClock.uptimeMillis() - start;
            report.append(problem != null ? problem : String.format(java.util.Locale.ROOT, "%.1f MB", size[0] / 1e6))
                    .append(String.format(java.util.Locale.ROOT, " in %.1f s", ms / 1000.0));
        }
        return report.toString();
    }

    private static String get(String address, android.net.Network network, String[] body) {
        return get(address, network, body, null);
    }

    /** A GET with a long read timeout (the server probes a torrent first). Null if it worked. */
    private static String get(String address, android.net.Network network, String[] body, long[] size) {
        try {
            java.net.URL url = new java.net.URL(address);
            java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                    (network != null ? network.openConnection(url) : url.openConnection());
            try {
                c.setConnectTimeout(5000);
                c.setReadTimeout(45_000);
                int code = c.getResponseCode();
                if (code >= 400) return "HTTP " + code;
                java.io.InputStream in = c.getInputStream();
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                long total = 0;
                for (int read; (read = in.read(buffer)) >= 0; ) {
                    total += read;
                    if (body != null && out.size() < 1 << 20) out.write(buffer, 0, read);
                }
                if (body != null) body[0] = out.toString("UTF-8");
                if (size != null) size[0] = total;
                return null;
            } finally {
                c.disconnect();
            }
        } catch (java.io.IOException | RuntimeException e) {
            return e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
        }
    }

    private static boolean contains(String[] values, String value) {
        for (String v : values) if (v.equals(value)) return true;
        return false;
    }

    private static File binary(Context context, String name) {
        ApplicationInfo info = context.getApplicationInfo();
        if (info == null || info.nativeLibraryDir == null) return null;
        File file = new File(info.nativeLibraryDir, name);
        return file.isFile() && file.canExecute() ? file : null;
    }
}
