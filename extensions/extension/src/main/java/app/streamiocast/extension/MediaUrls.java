package app.streamiocast.extension;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;

import java.net.Inet4Address;
import java.net.InetAddress;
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
     * @return Whether the url points at the phone itself (127.0.0.1 or localhost).
     */
    public static boolean isLoopback(String url) {
        int[] host = url == null ? null : hostRange(url);
        return host != null && isLoopbackHost(url.substring(host[0], host[1]));
    }

    private static boolean isLoopbackHost(String host) {
        host = host.toLowerCase(Locale.ROOT);
        return host.equals("127.0.0.1") || host.equals("localhost");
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
     * @return The last path segment, decoded, as a fallback title.
     */
    public static String titleFrom(Uri uri) {
        String segment = uri.getLastPathSegment();
        return segment == null || segment.isEmpty() ? "Stremio" : segment;
    }

    /**
     * @return The IPv4 address of the phone on Wi-Fi or Ethernet, or null.
     */
    public static String lanIpv4(Context context) {
        ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
        if (cm == null) return null;
        String ip = ipv4Of(cm, cm.getActiveNetwork(), true);
        if (ip != null) return ip;
        // The active network can be a VPN or mobile data while Wi-Fi is still connected.
        for (Network network : cm.getAllNetworks()) {
            ip = ipv4Of(cm, network, true);
            if (ip != null) return ip;
        }
        return null;
    }

    private static String ipv4Of(ConnectivityManager cm, Network network, boolean lanOnly) {
        if (network == null) return null;
        NetworkCapabilities caps = cm.getNetworkCapabilities(network);
        if (caps == null) return null;
        if (lanOnly && !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
            return null;
        }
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
