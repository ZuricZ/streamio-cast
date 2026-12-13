package app.streamiocast.extension;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.mediarouter.media.MediaRouteSelector;
import androidx.mediarouter.media.MediaRouter;

import com.google.android.gms.cast.CastMediaControlIntent;
import com.google.android.gms.cast.CastStatusCodes;
import com.google.android.gms.cast.MediaInfo;
import com.google.android.gms.cast.MediaLoadRequestData;
import com.google.android.gms.cast.MediaMetadata;
import com.google.android.gms.cast.MediaSeekOptions;
import com.google.android.gms.cast.MediaStatus;
import com.google.android.gms.cast.framework.CastContext;
import com.google.android.gms.cast.framework.CastSession;
import com.google.android.gms.cast.framework.SessionManager;
import com.google.android.gms.cast.framework.SessionManagerListener;
import com.google.android.gms.cast.framework.media.RemoteMediaClient;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * Started instead of an external player (see {@link CastHook}). Lets the user pick a Cast device,
 * loads the stream there and stays open as a small remote control. When it closes, it returns the
 * last position to Stremio like an external player does.
 * <p>
 * Uses only framework views and dialogs: the bundled libraries' layouts, drawables and styles are
 * not in the patched app.
 */
public class CastActivity extends Activity {
    private static final long SEEK_STEP_MS = 30_000;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Executor background = Executors.newSingleThreadExecutor();

    private Uri streamUri;
    private long startPositionMs;
    private Intent originalIntent;

    private CastContext castContext;
    private MediaRouter router;
    private MediaRouteSelector selector;
    private AlertDialog pickerDialog;
    private ArrayAdapter<String> pickerAdapter;
    private final List<MediaRouter.RouteInfo> pickerRoutes = new ArrayList<>();
    private boolean loadRequested;
    private RemoteMediaClient attachedClient;
    private long lastPositionMs;
    private long durationMs;

    private TextView titleView;
    private TextView statusView;
    private TextView timeView;
    private ProgressBar progressBar;
    private Button playPauseButton;

    private final MediaRouter.Callback routerCallback = new MediaRouter.Callback() {
        @Override
        public void onRouteAdded(MediaRouter r, MediaRouter.RouteInfo route) {
            refreshPicker();
        }

        @Override
        public void onRouteRemoved(MediaRouter r, MediaRouter.RouteInfo route) {
            refreshPicker();
        }

        @Override
        public void onRouteChanged(MediaRouter r, MediaRouter.RouteInfo route) {
            refreshPicker();
        }
    };

    private final SessionManagerListener<CastSession> sessionListener = new SessionManagerListener<CastSession>() {
        @Override
        public void onSessionStarting(CastSession session) {
            setStatus("Connecting…");
        }

        @Override
        public void onSessionStarted(CastSession session, String sessionId) {
            Log.i(CastHook.TAG, "Session started, receiver " + appIdOf(session));
            loadOn(session);
        }

        @Override
        public void onSessionStartFailed(CastSession session, int error) {
            Log.w(CastHook.TAG, "Session start failed: " + CastStatusCodes.getStatusCodeString(error));
            showError("Could not start casting (" + CastStatusCodes.getStatusCodeString(error) + ").");
        }

        @Override
        public void onSessionResumed(CastSession session, boolean wasSuspended) {
            loadOn(session);
        }

        @Override
        public void onSessionResumeFailed(CastSession session, int error) {
            showPicker();
        }

        @Override
        public void onSessionEnded(CastSession session, int error) {
            setStatus("Casting stopped.");
        }

        @Override
        public void onSessionEnding(CastSession session) {
        }

        @Override
        public void onSessionResuming(CastSession session, String sessionId) {
        }

        @Override
        public void onSessionSuspended(CastSession session, int reason) {
            setStatus("Connection lost, reconnecting…");
        }
    };

    private final RemoteMediaClient.Callback mediaCallback = new RemoteMediaClient.Callback() {
        @Override
        public void onStatusUpdated() {
            updateControls();
        }
    };

    private final RemoteMediaClient.ProgressListener progressListener = (progressMs, totalMs) -> {
        lastPositionMs = progressMs;
        if (totalMs > 0) durationMs = totalMs;
        updateProgress();
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent intent = getIntent();
        streamUri = intent.getData();
        startPositionMs = intent.getLongExtra(CastHook.EXTRA_POSITION_MS, 0);
        lastPositionMs = startPositionMs;
        originalIntent = intent.getParcelableExtra(CastHook.EXTRA_ORIGINAL_INTENT);

        if (streamUri == null) {
            finish();
            return;
        }

        buildUi();
        setStatus("Looking for Cast devices…");

        // Remapping walks a few thousand fields, so it runs off the main thread, before any
        // Cast or MediaRouter class reads its resources.
        background.execute(() -> {
            LibraryResources.remap(getApplicationContext());
            main.post(this::startCast);
        });
    }

    private void startCast() {
        if (isFinishing()) return;
        try {
            CastContext.getSharedInstance(this, background)
                    .addOnSuccessListener(this, context -> {
                        castContext = context;
                        SessionManager sessions = context.getSessionManager();
                        sessions.addSessionManagerListener(sessionListener, CastSession.class);
                        CastSession current = sessions.getCurrentCastSession();
                        if (current != null && current.isConnected()) {
                            loadOn(current);
                        } else {
                            showPicker();
                        }
                    })
                    .addOnFailureListener(this, e -> {
                        Log.e(CastHook.TAG, "CastContext failed", e);
                        showError("Casting is not available: Google Play services are missing or out of date.");
                    });
        } catch (Throwable t) {
            Log.e(CastHook.TAG, "CastContext failed", t);
            showError("Casting is not available: " + t);
        }
    }

    // region Device picker

    private void showPicker() {
        if (isFinishing()) return;
        if (router == null) {
            router = MediaRouter.getInstance(this);
            selector = new MediaRouteSelector.Builder()
                    .addControlCategory(CastMediaControlIntent.categoryForCast(CastConfig.receiverId()))
                    .build();
        }
        router.addCallback(selector, routerCallback, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN);

        pickerAdapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, new ArrayList<>());
        pickerDialog = new AlertDialog.Builder(this)
                .setTitle("Cast to")
                .setAdapter(pickerAdapter, (dialog, which) -> onPickerItem(which))
                .setNegativeButton(android.R.string.cancel, (dialog, which) -> finishWithResult())
                .setOnCancelListener(dialog -> finishWithResult())
                .create();
        refreshPicker();
        pickerDialog.show();
        setStatus("Pick a device.");
    }

    private void refreshPicker() {
        if (pickerAdapter == null || router == null) return;
        pickerRoutes.clear();
        for (MediaRouter.RouteInfo route : router.getRoutes()) {
            if (route.isEnabled() && !route.isDefaultOrBluetooth() && route.matchesSelector(selector)) {
                pickerRoutes.add(route);
            }
        }
        pickerAdapter.clear();
        for (MediaRouter.RouteInfo route : pickerRoutes) {
            pickerAdapter.add(route.getName());
        }
        // Last entry: hand the stream to the external player Stremio would have opened.
        pickerAdapter.add(pickerRoutes.isEmpty() ? "Searching… (or play on this phone)" : "Play on this phone");
        pickerAdapter.notifyDataSetChanged();
    }

    private void onPickerItem(int which) {
        if (which < pickerRoutes.size()) {
            MediaRouter.RouteInfo route = pickerRoutes.get(which);
            setStatus("Connecting to " + route.getName() + "…");
            stopDiscovery();
            // The Cast framework listens to MediaRouter and starts the session for the selected route.
            router.selectRoute(route);
        } else {
            playOnPhone();
        }
    }

    private void stopDiscovery() {
        if (router != null) router.removeCallback(routerCallback);
    }

    // endregion

    // region Loading and controls

    private void loadOn(CastSession session) {
        RemoteMediaClient client = session.getRemoteMediaClient();
        if (client == null) {
            showError("The Cast device did not open a media channel.");
            return;
        }
        if (client != attachedClient) {
            if (attachedClient != null) {
                attachedClient.unregisterCallback(mediaCallback);
                attachedClient.removeProgressListener(progressListener);
            }
            client.registerCallback(mediaCallback);
            client.addProgressListener(progressListener, 1000);
            attachedClient = client;
        }
        titleView.setText(MediaUrls.titleFrom(streamUri) + " on " + deviceName(session));

        if (loadRequested) return;
        loadRequested = true;

        String url = streamUri.toString();
        String lanIp = MediaUrls.lanIpv4(this);
        String castUrl = MediaUrls.rewriteLoopback(url, lanIp);
        if (lanIp == null && MediaUrls.isLoopback(url)) {
            loadRequested = false;
            showError("Connect the phone to Wi-Fi: the Chromecast cannot reach this stream otherwise.");
            return;
        }

        MediaInfo current = client.getMediaInfo();
        if (current != null && castUrl.equals(current.getContentId())) {
            client.play();
            setStatus("Playing.");
            return;
        }

        MediaMetadata metadata = new MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE);
        metadata.putString(MediaMetadata.KEY_TITLE, MediaUrls.titleFrom(streamUri));
        MediaInfo info = new MediaInfo.Builder(castUrl)
                .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
                .setContentType(MediaUrls.guessContentType(castUrl))
                .setMetadata(metadata)
                .build();
        MediaLoadRequestData request = new MediaLoadRequestData.Builder()
                .setMediaInfo(info)
                .setAutoplay(true)
                .setCurrentTime(startPositionMs)
                .build();

        Log.i(CastHook.TAG, "Loading " + castUrl + " at " + startPositionMs + " ms");
        setStatus("Loading…");
        client.load(request).setResultCallback(result -> {
            if (result.getStatus().isSuccess()) {
                setStatus("Playing.");
            } else {
                String reason = CastStatusCodes.getStatusCodeString(result.getStatus().getStatusCode());
                Log.w(CastHook.TAG, "Load failed: " + reason);
                loadRequested = false;
                showError("The Cast device could not load the stream (" + reason + ").");
            }
        });
    }

    private RemoteMediaClient client() {
        if (castContext == null) return null;
        CastSession session = castContext.getSessionManager().getCurrentCastSession();
        return session == null ? null : session.getRemoteMediaClient();
    }

    private void updateControls() {
        RemoteMediaClient client = client();
        if (client == null) return;
        MediaStatus status = client.getMediaStatus();
        if (status == null) return;
        switch (status.getPlayerState()) {
            case MediaStatus.PLAYER_STATE_PLAYING:
                setStatus("Playing.");
                playPauseButton.setText("Pause");
                break;
            case MediaStatus.PLAYER_STATE_PAUSED:
                setStatus("Paused.");
                playPauseButton.setText("Play");
                break;
            case MediaStatus.PLAYER_STATE_BUFFERING:
            case MediaStatus.PLAYER_STATE_LOADING:
                setStatus("Buffering…");
                break;
            case MediaStatus.PLAYER_STATE_IDLE:
                if (status.getIdleReason() == MediaStatus.IDLE_REASON_ERROR) {
                    showError("The Cast device could not play the stream.");
                } else if (status.getIdleReason() == MediaStatus.IDLE_REASON_FINISHED) {
                    setStatus("Finished.");
                }
                break;
            default:
                break;
        }
    }

    private void updateProgress() {
        if (durationMs > 0) {
            progressBar.setMax((int) (durationMs / 1000));
            progressBar.setProgress((int) (lastPositionMs / 1000));
        }
        timeView.setText(format(lastPositionMs) + " / " + format(durationMs));
    }

    private void seekBy(long deltaMs) {
        RemoteMediaClient client = client();
        if (client == null) return;
        long target = Math.max(0, client.getApproximateStreamPosition() + deltaMs);
        client.seek(new MediaSeekOptions.Builder().setPosition(target).build());
    }

    private void togglePlayback() {
        RemoteMediaClient client = client();
        if (client != null) client.togglePlayback();
    }

    private void stopCasting() {
        if (castContext != null) castContext.getSessionManager().endCurrentSession(true);
        finishWithResult();
    }

    // endregion

    private void playOnPhone() {
        stopDiscovery();
        if (originalIntent != null) {
            try {
                startActivity(Intent.createChooser(originalIntent, null));
            } catch (ActivityNotFoundException e) {
                Log.w(CastHook.TAG, "No external player", e);
            }
        }
        finishWithResult();
    }

    private void showError(String message) {
        if (isFinishing()) return;
        setStatus(message);
        new AlertDialog.Builder(this)
                .setTitle("Cast")
                .setMessage(message)
                .setPositiveButton("Play on this phone", (d, w) -> playOnPhone())
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void setStatus(String text) {
        if (statusView != null) statusView.setText(text);
    }

    /** Returns the position like external players do, so Stremio can resume from it. */
    private void finishWithResult() {
        Intent result = new Intent();
        result.putExtra("position", (int) lastPositionMs);
        if (durationMs > 0) result.putExtra("duration", (int) durationMs);
        setResult(RESULT_OK, result);
        finish();
    }

    @Override
    public void onBackPressed() {
        finishWithResult();
    }

    @Override
    protected void onDestroy() {
        stopDiscovery();
        if (pickerDialog != null) pickerDialog.dismiss();
        if (attachedClient != null) {
            attachedClient.unregisterCallback(mediaCallback);
            attachedClient.removeProgressListener(progressListener);
        }
        if (castContext != null) {
            castContext.getSessionManager().removeSessionManagerListener(sessionListener, CastSession.class);
        }
        super.onDestroy();
    }

    // region UI

    private void buildUi() {
        int pad = dp(20);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        root.setGravity(Gravity.CENTER_HORIZONTAL);

        titleView = new TextView(this);
        titleView.setText(MediaUrls.titleFrom(streamUri));
        titleView.setTextSize(18);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(titleView);

        statusView = new TextView(this);
        statusView.setPadding(0, dp(8), 0, dp(8));
        root.addView(statusView);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        root.addView(progressBar, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        timeView = new TextView(this);
        timeView.setGravity(Gravity.END);
        root.addView(timeView, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        row.addView(button("−30s", v -> seekBy(-SEEK_STEP_MS)));
        playPauseButton = button("Pause", v -> togglePlayback());
        row.addView(playPauseButton);
        row.addView(button("+30s", v -> seekBy(SEEK_STEP_MS)));
        root.addView(row);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setGravity(Gravity.CENTER);
        row2.addView(button("Stop casting", v -> stopCasting()));
        row2.addView(button("Close", v -> finishWithResult()));
        root.addView(row2);

        setContentView(root);
    }

    private Button button(String text, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(text);
        button.setOnClickListener(listener);
        return button;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static String format(long ms) {
        long s = Math.max(0, ms / 1000);
        return s >= 3600
                ? String.format(java.util.Locale.ROOT, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
                : String.format(java.util.Locale.ROOT, "%d:%02d", s / 60, s % 60);
    }

    private static String appIdOf(CastSession session) {
        return session.getApplicationMetadata() == null ? "?" : session.getApplicationMetadata().getApplicationId();
    }

    private static String deviceName(CastSession session) {
        return session.getCastDevice() == null ? "Cast device" : session.getCastDevice().getFriendlyName();
    }

    // endregion
}
