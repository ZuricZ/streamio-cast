package app.streamiocast.extension;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.FrameLayout;

import java.lang.ref.WeakReference;

/**
 * A cast button over Stremio's player. It shows while a player library reports a stream (see
 * {@link PlayerHook}), for a few seconds after each touch, like the player's own controls. A tap
 * pauses the player and opens {@link CastActivity} at the player's position; when that closes, the
 * player is moved to where casting stopped.
 * <p>
 * The button sits in an overlay above the activity's content. The overlay passes every touch on to
 * the player: it only notices them.
 */
public final class CastButton {
    private static final long SHOW_MS = 4000;
    private static final long POLL_MS = 1000;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static boolean registered;
    private static WeakReference<Activity> resumed = new WeakReference<>(null);

    private static Uri streamUri;
    private static PlayerAdapter player;
    /** The activity that was on screen when the stream started: the player's. */
    private static WeakReference<Activity> playerActivity = new WeakReference<>(null);
    private static Overlay overlay;
    private static final Runnable POLL = CastButton::poll;

    private CastButton() {
    }

    /** From the start of the app's Application.onCreate. */
    public static void onApplicationCreate(Application application) {
        try {
            CastHook.onCreateIntent(application);
            if (registered) return;
            registered = true;
            application.registerActivityLifecycleCallbacks(new Callbacks());
        } catch (Throwable t) {
            Log.e(CastHook.TAG, "Cast button setup failed", t);
        }
    }

    static void onStream(Uri uri, PlayerAdapter adapter) {
        MAIN.post(() -> {
            Log.i(CastHook.TAG, "Player stream " + uri);
            streamUri = uri;
            player = adapter;
            playerActivity = new WeakReference<>(resumed.get());
            attach(resumed.get());
        });
    }

    /** @param owner The player object that stopped, or null for any. */
    static void onStreamEnded(Object owner) {
        MAIN.post(() -> {
            if (player != null && owner != null && !player.owns(owner)) return;
            endStream();
        });
    }

    private static void endStream() {
        streamUri = null;
        player = null;
        playerActivity = new WeakReference<>(null);
        detach();
    }

    /** From {@link CastActivity} when it was opened by the button and closes. */
    static void onCastClosed(long positionMs, boolean stillCasting) {
        MAIN.post(() -> {
            PlayerAdapter p = player;
            if (p == null || p.isReleased() || positionMs <= 0) return;
            // While the Chromecast plays, the phone stays paused at the cast position; otherwise it
            // plays on from where casting stopped.
            p.seekTo(positionMs);
            if (stillCasting) p.pause();
            else p.play();
        });
    }

    private static void attach(Activity activity) {
        if (activity == null || streamUri == null || CastHook.isOwnActivity(activity)) return;
        // Stream reported while no activity was resumed: the next one is the player's.
        if (playerActivity.get() == null) playerActivity = new WeakReference<>(activity);
        if (playerActivity.get() != activity) return;
        if (overlay != null && overlay.activity == activity) {
            overlay.showFor(SHOW_MS);
            return;
        }
        detach();
        View content = activity.findViewById(android.R.id.content);
        if (!(content instanceof ViewGroup)) return;
        overlay = new Overlay(activity);
        ((ViewGroup) content).addView(overlay, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        overlay.showFor(SHOW_MS);
        MAIN.removeCallbacks(POLL);
        MAIN.postDelayed(POLL, POLL_MS);
    }

    private static void detach() {
        MAIN.removeCallbacks(POLL);
        if (overlay == null) return;
        ViewGroup parent = (ViewGroup) overlay.getParent();
        if (parent != null) parent.removeView(overlay);
        overlay.cancel();
        overlay = null;
    }

    /** Hides the button once the player is released. */
    private static void poll() {
        if (overlay == null) return;
        PlayerAdapter p = player;
        if (p == null || p.isReleased()) {
            endStream();
            return;
        }
        MAIN.postDelayed(POLL, POLL_MS);
    }

    private static void onClick(Activity activity) {
        Uri uri = streamUri;
        PlayerAdapter p = player;
        if (uri == null) return;
        long position = p == null ? -1 : p.positionMs();
        if (p != null) p.pause();
        Log.i(CastHook.TAG, "Cast button: " + uri + " at " + position + " ms");
        Intent intent = new Intent(activity, CastActivity.class)
                .setData(uri)
                .putExtra(CastHook.EXTRA_POSITION_MS, Math.max(0, position))
                .putExtra(CastHook.EXTRA_FROM_PLAYER, true);
        StremioPlayer.Subtitle subtitle = p == null ? null : p.subtitle();
        if (subtitle != null) {
            intent.putExtra(CastHook.EXTRA_SUBTITLE_URL, subtitle.url)
                    .putExtra(CastHook.EXTRA_SUBTITLE_LABEL, subtitle.label)
                    .putExtra(CastHook.EXTRA_SUBTITLE_LANGUAGE, subtitle.language)
                    .putExtra(CastHook.EXTRA_SUBTITLE_DELAY_MS, subtitle.delayMs);
        }
        activity.startActivity(intent);
    }

    private static final class Callbacks implements Application.ActivityLifecycleCallbacks {
        @Override
        public void onActivityResumed(Activity activity) {
            resumed = new WeakReference<>(activity);
            attach(activity);
        }

        @Override
        public void onActivityPaused(Activity activity) {
            if (resumed.get() == activity) resumed = new WeakReference<>(null);
        }

        @Override
        public void onActivityDestroyed(Activity activity) {
            if (overlay != null && overlay.activity == activity) detach();
        }

        @Override
        public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
        }

        @Override
        public void onActivityStarted(Activity activity) {
        }

        @Override
        public void onActivityStopped(Activity activity) {
        }

        @Override
        public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
        }
    }

    /** Full-size, passes all touches through; shows the button on each touch. */
    private static final class Overlay extends FrameLayout {
        final Activity activity;
        private final View button;
        private final Runnable hide = this::hideButton;

        Overlay(Activity activity) {
            super(activity);
            this.activity = activity;
            setClipToPadding(false);
            int size = dp(48);
            button = new CastIcon(activity);
            button.setContentDescription("Cast");
            GradientDrawable background = new GradientDrawable();
            background.setShape(GradientDrawable.OVAL);
            background.setColor(0x66000000);
            button.setBackground(background);
            int pad = dp(11);
            button.setPadding(pad, pad, pad, pad);
            button.setOnClickListener(v -> onClick(activity));
            button.setVisibility(GONE);
            LayoutParams params = new LayoutParams(size, size, Gravity.TOP | Gravity.END);
            params.topMargin = dp(16);
            params.rightMargin = dp(16);
            addView(button, params);
        }

        @Override
        public WindowInsets onApplyWindowInsets(WindowInsets insets) {
            // Keep the button clear of the status bar and cutouts when they are shown.
            LayoutParams params = (LayoutParams) button.getLayoutParams();
            params.topMargin = dp(16) + insets.getSystemWindowInsetTop();
            params.rightMargin = dp(16) + insets.getSystemWindowInsetRight();
            button.setLayoutParams(params);
            return insets;
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent event) {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) showFor(SHOW_MS);
            // Not handled unless it is on the button, so the touch goes on to the player.
            return super.dispatchTouchEvent(event);
        }

        void showFor(long ms) {
            button.setVisibility(VISIBLE);
            removeCallbacks(hide);
            postDelayed(hide, ms);
        }

        private void hideButton() {
            button.setVisibility(GONE);
        }

        void cancel() {
            removeCallbacks(hide);
        }

        private int dp(int value) {
            return Math.round(value * getResources().getDisplayMetrics().density);
        }
    }

    /** The Material cast glyph, drawn: a screen with a dot and two arcs in its lower left corner. */
    private static final class CastIcon extends View {
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();

        CastIcon(Context context) {
            super(context);
            stroke.setColor(Color.WHITE);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            fill.setColor(Color.WHITE);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float left = getPaddingLeft();
            float top = getPaddingTop();
            float size = Math.min(getWidth() - left - getPaddingRight(), getHeight() - top - getPaddingBottom());
            float u = size / 24f; // The glyph is 24 units wide.
            stroke.setStrokeWidth(2 * u);

            // Screen outline, open at the lower left where the arcs are.
            rect.set(left + 2 * u, top + 4 * u, left + 22 * u, top + 20 * u);
            canvas.drawLine(left + 2 * u, top + 9 * u, left + 2 * u, top + 5 * u, stroke);
            canvas.drawLine(left + 3 * u, top + 4 * u, left + 21 * u, top + 4 * u, stroke);
            canvas.drawLine(left + 22 * u, top + 5 * u, left + 22 * u, top + 19 * u, stroke);
            canvas.drawLine(left + 21 * u, top + 20 * u, left + 14 * u, top + 20 * u, stroke);

            // Two arcs around the lower left corner, and a dot in it.
            float cx = left + 2 * u;
            float cy = top + 20 * u;
            for (float r : new float[]{4 * u, 8 * u}) {
                rect.set(cx - r, cy - r, cx + r, cy + r);
                canvas.drawArc(rect, 270, 90, false, stroke);
            }
            canvas.drawCircle(cx + u, cy - u, 1.6f * u, fill);
        }
    }
}
