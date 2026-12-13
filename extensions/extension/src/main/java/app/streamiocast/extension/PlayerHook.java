package app.streamiocast.extension;

import android.net.Uri;
import android.util.Log;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;

/**
 * Called from the player libraries inside Stremio when a stream starts or ends. Their class and
 * method names are fixed (native code calls them by name), so the patch finds them without
 * Stremio's obfuscated names. Everything here goes through reflection, and a failure only hides
 * the cast button.
 */
@SuppressWarnings("unused")
public final class PlayerHook {
    private PlayerHook() {
    }

    // region libVLC: org.videolan.libvlc.MediaPlayer

    /** Start of {@code MediaPlayer.setMedia(IMedia)}, and the end of {@code MediaPlayer(IMedia)}. */
    public static void onVlcMedia(Object player, Object media) {
        try {
            if (player == null || media == null) return;
            Object uri = media.getClass().getMethod("getUri").invoke(media);
            if (!(uri instanceof Uri)) return;
            CastButton.onStream((Uri) uri, new VlcAdapter(player));
        } catch (Throwable t) {
            Log.w(CastHook.TAG, "libVLC hook failed", t);
        }
    }

    private static final class VlcAdapter implements PlayerAdapter {
        private final WeakReference<Object> player;

        VlcAdapter(Object player) {
            this.player = new WeakReference<>(player);
        }

        @Override
        public long positionMs() {
            Object result = call("getTime");
            return result instanceof Long ? (Long) result : -1;
        }

        @Override
        public void pause() {
            call("pause");
        }

        @Override
        public void seekTo(long positionMs) {
            Object p = player.get();
            if (p == null) return;
            try {
                p.getClass().getMethod("setTime", long.class).invoke(p, positionMs);
            } catch (Throwable t) {
                Log.w(CastHook.TAG, "libVLC setTime failed", t);
            }
        }

        @Override
        public boolean isReleased() {
            if (player.get() == null) return true;
            Object result = call("isReleased");
            return result instanceof Boolean && (Boolean) result;
        }

        private Object call(String name) {
            Object p = player.get();
            if (p == null) return null;
            try {
                return p.getClass().getMethod(name).invoke(p);
            } catch (Throwable t) {
                Log.w(CastHook.TAG, "libVLC " + name + " failed", t);
                return null;
            }
        }
    }

    // endregion

    // region mpv: MPVLib, called with static methods

    /** Before every {@code MPVLib.command(String[])} call. */
    public static void onMpvCommand(String[] args) {
        try {
            if (args == null || args.length == 0) return;
            if ("loadfile".equals(args[0]) && args.length > 1 && args[1] != null && args[1].contains("://")) {
                Class<?> mpvLib = Class.forName(CastConfig.mpvLibClass());
                CastButton.onStream(Uri.parse(args[1]), new MpvAdapter(mpvLib));
            } else if ("stop".equals(args[0]) || "quit".equals(args[0])) {
                CastButton.onStreamEnded();
            }
        } catch (Throwable t) {
            Log.w(CastHook.TAG, "mpv hook failed", t);
        }
    }

    /** Before every {@code MPVLib.destroy()} call. */
    public static void onMpvDestroy() {
        CastButton.onStreamEnded();
    }

    private static final class MpvAdapter implements PlayerAdapter {
        private final Class<?> mpvLib;

        MpvAdapter(Class<?> mpvLib) {
            this.mpvLib = mpvLib;
        }

        @Override
        public long positionMs() {
            try {
                Object seconds = mpvLib.getMethod("getPropertyDouble", String.class).invoke(null, "time-pos");
                return seconds instanceof Number ? Math.round(((Number) seconds).doubleValue() * 1000) : -1;
            } catch (Throwable t) {
                Log.w(CastHook.TAG, "mpv time-pos failed", t);
                return -1;
            }
        }

        @Override
        public void pause() {
            try {
                Method set = find("setPropertyBoolean", String.class, boolean.class, Boolean.class);
                set.invoke(null, "pause", true);
            } catch (Throwable t) {
                Log.w(CastHook.TAG, "mpv pause failed", t);
            }
        }

        @Override
        public void seekTo(long positionMs) {
            try {
                mpvLib.getMethod("command", String[].class).invoke(null,
                        (Object) new String[]{"seek", String.valueOf(positionMs / 1000.0), "absolute"});
            } catch (Throwable t) {
                Log.w(CastHook.TAG, "mpv seek failed", t);
            }
        }

        @Override
        public boolean isReleased() {
            // MPVLib is static; the stop and destroy hooks end the stream.
            return false;
        }

        private Method find(String name, Class<?> first, Class<?>... secondOptions) throws NoSuchMethodException {
            for (Class<?> second : secondOptions) {
                try {
                    return mpvLib.getMethod(name, first, second);
                } catch (NoSuchMethodException ignored) {
                    // Try the next signature.
                }
            }
            throw new NoSuchMethodException(name);
        }
    }

    // endregion
}
