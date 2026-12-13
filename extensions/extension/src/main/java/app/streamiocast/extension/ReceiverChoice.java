package app.streamiocast.extension;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Which receiver app to cast to: the patch option ({@link CastConfig#receiverId()}), or Google's
 * Default Media Receiver once Stremio's receiver has failed on this phone. Stremio's receiver is a
 * legacy v2 receiver that newer Chromecast firmware may no longer run.
 */
public final class ReceiverChoice {
    private static final String PREFS = "app.streamiocast.cast";
    private static final String KEY_FALLBACK = "use_default_receiver";

    /** Fallback for this process only, after a stream failed to play. */
    private static volatile boolean temporaryFallback;

    private ReceiverChoice() {
    }

    public static String current(Context context) {
        String configured = CastConfig.receiverId();
        if (CastConfig.STREMIO_RECEIVER.equals(configured) 
                && (temporaryFallback || prefs(context).getBoolean(KEY_FALLBACK, false))) {
            return CastConfig.DEFAULT_MEDIA_RECEIVER;
        }
        return configured;
    }

    /** Whether a failure with the current receiver can be retried with the default one. */
    public static boolean canFallBack(Context context) {
        return CastConfig.STREMIO_RECEIVER.equals(current(context));
    }

    /**
     * @param remember Whether to keep using the default receiver. Only when Stremio's receiver did
     *                 not start: a stream that fails to play may fail on any receiver.
     */
    public static void useFallback(Context context, boolean remember) {
        temporaryFallback = true;
        if (remember) prefs(context).edit().putBoolean(KEY_FALLBACK, true).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
