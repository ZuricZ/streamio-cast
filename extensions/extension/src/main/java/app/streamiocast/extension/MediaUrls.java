package app.streamiocast.extension;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;

import java.io.UnsupportedEncodingException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URLEncoder;
import java.util.Locale;

/**
 * Stream URL helpers. Pure functions are separate from the Android lookups so they can be tested on
 * the JVM.
 */
public final class MediaUrls {
    private MediaUrls() {
    }

    /**
     * Torrent streams are served by Stremio's server on the phone at 127.0.0.1:11470. The server
     * listens on all interfaces, so the Chromecast reaches it at the phone's LAN address.
     *
     * @return The url with a loopback host replaced by {@code lanIp}, or the url unchanged.
     */
    public static String rewriteLoopback(String url, String lanIp) {
        if (url == null || lanIp == null) return url;
        int[] host = hostRange(url);
        if (host == null || !isLoopbackHost(url.substring(host[0], host[1]))) return url;
        return url.substring(0, host[0]) + lanIp + url.substring(host[1]);
    }

    /**
     * The Chromecast loads subtitles with fetch(), so they need CORS headers, and Stremio's receiver
     * parses SRT-like text. Stremio's server on the phone serves any subtitle that way at
     * {@code /subtitles.vtt?from=<url>} (and links already on that server only need their host
     * rewritten).
     *
     * Stremio's player gets addon subtitles as {@code http://127.0.0.1:11470/subtitles.srt?from=...}
     * (or {@code .vtt}); the server writes WebVTT only for {@code /subtitles.vtt}, so the path is
     * changed to that.
     *
     * @param offsetMs Delay the server applies (positive: later), or 0 for none.
     * @return A WebVTT subtitle url the Chromecast can load, or null without a LAN address.
     */
    public static String subtitleUrl(String url, String lanIp, long offsetMs) {
        if (url == null || lanIp == null) return null;
        String result;
        if (isLoopback(url)) {
            result = rewriteLoopback(url, lanIp);
            int[] host = hostRange(result);
            int pathStart = host == null ? -1 : result.indexOf('/', host[1]);
            int query = result.indexOf('?');
            if (pathStart >= 0 && query > pathStart && result.startsWith("/subtitles.", pathStart)) {
                result = result.substring(0, pathStart) + "/subtitles.vtt" + result.substring(query);
            }
        } else {
            try {
                result = "http://" + lanIp + ":11470/subtitles.vtt?from=" + URLEncoder.encode(url, "UTF-8");
            } catch (UnsupportedEncodingException e) {
                throw new IllegalStateException(e);
            }
        }
        if (offsetMs != 0 && result.contains("/subtitles.vtt?")) result += "&offset=" + offsetMs;
        return result;
    }

    /**
     * The address of Stremio's HLS converter for {@code sourceUrl}, as a Chromecast reaches it: the
     * video copied (any codec listed, so never converted on the phone's CPU), the audio converted to
     * stereo AAC unless it is AAC, MP3 or Opus already. The server reads {@code sourceUrl} itself, so
     * a 127.0.0.1 link stays as it is.
     *
     * @param id The converter's id: the same id reuses the server's converter for that stream.
     */
    public static String hlsUrl(String sourceUrl, String lanIp, String id) {
        StringBuilder url = new StringBuilder("http://").append(lanIp).append(":11470/hlsv2/")
                .append(id).append("/master.m3u8?mediaURL=").append(encode(sourceUrl));
        for (String codec : new String[]{"h264", "hevc", "vp9", "av1"}) url.append("&videoCodecs=").append(codec);
        for (String codec : new String[]{"aac", "mp3", "opus"}) url.append("&audioCodecs=").append(codec);
        return url.append("&maxAudioChannels=2").toString();
    }

    /** A converter id for a stream: the same stream gets the same id. */
    public static String hlsId(String sourceUrl) {
        return "streamiocast-" + Integer.toHexString(sourceUrl.hashCode());
    }

    /** Whether the link is already HLS or DASH, which the converter does not take. */
    public static boolean isPlaylist(String url) {
        String type = guessContentType(url);
        return type.equals("application/x-mpegurl") || type.equals("application/dash+xml");
    }

    /** The converter's first video segment (init) for an {@link #hlsUrl} address. */
    public static String hlsVideoInitUrl(String hlsUrl) {
        return hlsUrl.replaceFirst("/master\\.m3u8\\?", "/video0/init.mp4?");
    }

    /** A track playlist (video0, audio0) of an {@link #hlsUrl} address. */
    public static String hlsTrackUrl(String hlsUrl, String track) {
        return hlsUrl.replaceFirst("/master\\.m3u8\\?", "/" + track + ".m3u8?");
    }

    /** The folder of an {@link #hlsUrl} address, which the playlists' links are relative to. */
    public static String hlsBase(String hlsUrl) {
        String path = hlsUrl.contains("?") ? hlsUrl.substring(0, hlsUrl.indexOf('?')) : hlsUrl;
        return path.substring(0, path.lastIndexOf('/') + 1);
    }

    /** The link of the segment that holds {@code positionSec} in a media playlist, or null. */
    public static String hlsSegmentAt(String playlist, double positionSec) {
        double start = 0, duration = -1;
        String last = null;
        for (String line : playlist.split("\n")) {
            line = line.trim();
            if (line.startsWith("#EXTINF:")) {
                String value = line.substring(8);
                int comma = value.indexOf(',');
                try {
                    duration = Double.parseDouble(comma >= 0 ? value.substring(0, comma) : value);
                } catch (NumberFormatException e) {
                    duration = -1;
                }
            } else if (!line.isEmpty() && !line.startsWith("#") && duration >= 0) {
                last = line;
                if (positionSec < start + duration) return line;
                start += duration;
                duration = -1;
            }
        }
        return last;
    }

    /** Stremio's server's ffprobe of a stream, asked on the phone itself. */
    public static String probeUrl(String sourceUrl) {
        return "http://127.0.0.1:11470/hlsv2/probe?mediaURL=" + encode(sourceUrl);
    }

    private static String encode(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * @return Whether the url points at the phone itself (127.0.0.1, localhost, 0.0.0.0 or [::1]).
     */
    public static boolean isLoopback(String url) {
        int[] host = url == null ? null : hostRange(url);
        return host != null && isLoopbackHost(url.substring(host[0], host[1]));
    }

    private static boolean isLoopbackHost(String host) {
        host = host.toLowerCase(Locale.ROOT);
        return host.equals("127.0.0.1") || host.equals("localhost") || host.equals("0.0.0.0")
                || host.equals("[::1]");
    }

    /** Start and end index of the host, or null if the url has no scheme. Ignores user info. */
    private static int[] hostRange(String url) {
        int schemeEnd = url.indexOf("://");
        if (schemeEnd < 0) return null;
        int start = schemeEnd + 3;
        int end = start;
        while (end < url.length() && "/?#".indexOf(url.charAt(end)) < 0) end++;
        int at = url.lastIndexOf('@', end - 1);
        if (at >= start) start = at + 1;
        int hostEnd = start;
        if (hostEnd < end && url.charAt(hostEnd) == '[') {
            int close = url.indexOf(']', hostEnd);
            if (close >= 0 && close < end) return new int[]{start, close + 1};
        }
        while (hostEnd < end && url.charAt(hostEnd) != ':') hostEnd++;
        return new int[]{start, hostEnd};
    }

    /**
     * Stremio's receiver plays any video/* type in a video element and sends HLS to hls.js.
     */
    public static String guessContentType(String url) {
        String path = url;
        int cut = indexOfAny(path, "?#");
        if (cut >= 0) path = path.substring(0, cut);
        path = path.toLowerCase(Locale.ROOT);
        if (path.endsWith(".m3u8") || path.contains("/hlsv2/")) return "application/x-mpegurl";
        if (path.endsWith(".mpd")) return "application/dash+xml";
        if (path.endsWith(".webm")) return "video/webm";
        if (path.endsWith(".mkv")) return "video/x-matroska";
        return "video/mp4";
    }

    /**
     * @return The last path segment, decoded, as a fallback title. Torrent stream urls end in the
     * file index, such as {@code /<infohash>/0}, so a number gives "Stremio".
     */
    public static String titleFrom(Uri uri) {
        return titleFromSegment(uri.getLastPathSegment());
    }

    static String titleFromSegment(String segment) {
        return segment == null || segment.isEmpty() || segment.matches("\\d+") ? "Stremio" : segment;
    }

    /**
     * @return The IPv4 address of the phone on Wi-Fi or Ethernet, or null.
     */
    public static String lanIpv4(Context context) {
        Network network = lanNetwork(context);
        return network == null ? null : ipv4Of(context.getSystemService(ConnectivityManager.class), network);
    }

    /**
     * The Wi-Fi or Ethernet network with an IPv4 address, not a VPN: the one the Chromecast or TV is
     * on. Null without one.
     */
    public static Network lanNetwork(Context context) {
        ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
        if (cm == null) return null;
        if (isLan(cm, cm.getActiveNetwork())) return cm.getActiveNetwork();
        // The active network can be a VPN or mobile data while Wi-Fi is still connected.
        for (Network network : cm.getAllNetworks()) {
            if (isLan(cm, network)) return network;
        }
        return null;
    }

    private static boolean isLan(ConnectivityManager cm, Network network) {
        if (network == null) return false;
        NetworkCapabilities caps = cm.getNetworkCapabilities(network);
        if (caps == null) return false;
        // A VPN network also reports the transport under it (Wi-Fi) from Android 12, but its
        // address is not reachable from the Chromecast.
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
            return false;
        }
        return ipv4Of(cm, network) != null;
    }

    private static String ipv4Of(ConnectivityManager cm, Network network) {
        LinkProperties props = cm.getLinkProperties(network);
        if (props == null) return null;
        for (LinkAddress address : props.getLinkAddresses()) {
            InetAddress inet = address.getAddress();
            if (inet instanceof Inet4Address && !inet.isLoopbackAddress()) {
                return inet.getHostAddress();
            }
        }
        return null;
    }

    private static int indexOfAny(String s, String chars) {
        for (int i = 0; i < s.length(); i++) {
            if (chars.indexOf(s.charAt(i)) >= 0) return i;
        }
        return -1;
    }
}
