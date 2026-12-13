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
import android.widget.FrameLayout;
import android.widget.ListView;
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
import com.google.android.gms.cast.MediaTrack;
import com.google.android.gms.cast.framework.CastContext;
import com.google.android.gms.cast.framework.CastSession;
import com.google.android.gms.cast.framework.SessionManager;
import com.google.android.gms.cast.framework.SessionManagerListener;
import com.google.android.gms.cast.framework.media.RemoteMediaClient;

import org.json.JSONException;
import org.json.JSONObject;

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
    private static final long SUBTITLE_TRACK_ID = 1;
    private static final String MEDIA_NAMESPACE = "urn:x-cast:com.google.cast.media";
    private static final int REQUEST_PHONE_PLAYER = 1;

    /** Shared by all launches, so a launch does not leave a thread behind. */
    private static final Executor BACKGROUND = Executors.newSingleThreadExecutor();

    private final Handler main = new Handler(Looper.getMainLooper());

    private Uri streamUri;
    private long startPositionMs;
    private Intent originalIntent;
    /** Opened by the cast button over Stremio's player. */
    private boolean fromPlayer;
    /** Subtitle that Stremio's player showed, with a link; null for none. */
    private String subtitleUrl;
    private String subtitleLabel;
    private String subtitleLanguage;
    private long subtitleDelayMs;

    private CastContext castContext;
    private MediaRouter router;
    private MediaRouteSelector selector;
    private AlertDialog pickerDialog;
    private ArrayAdapter<String> pickerAdapter;
    private final List<MediaRouter.RouteInfo> pickerRoutes = new ArrayList<>();
    private AlertDialog errorDialog;

    /** Session the stream was loaded on, so a resumed or second device loads it once. */
    private String loadedSessionId;
    /** Route of the last session, to reconnect with the default receiver. */
    private String lastRouteId;
    /** Route to select once the current session has ended. */
    private String reselectRouteId;
    private boolean triedFallback;
    /** Whether the receiver's error for the current load was shown already. */
    private boolean playbackErrorShown;
    private RemoteMediaClient attachedClient;
    private long lastPositionMs;
    private long durationMs;

    private TextView titleView;
    private TextView statusView;
    private TextView timeView;
    private ProgressBar progressBar;
    private Button playPauseButton;
    private Button receiverButton;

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
            dismissPicker();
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
            // Remembered only when the device says it does not know the receiver app.
            boolean receiverMissing = error == CastStatusCodes.APPLICATION_NOT_FOUND;
            if (error != CastStatusCodes.CANCELED
                    && tryFallback(CastStatusCodes.getStatusCodeString(error), receiverMissing)) return;
            showError("Could not start casting (" + CastStatusCodes.getStatusCodeString(error) + ").");
        }

        @Override
        public void onSessionResuming(CastSession session, String sessionId) {
            dismissPicker();
            setStatus("Reconnecting…");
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
        public void onSessionEnding(CastSession session) {
        }

        @Override
        public void onSessionEnded(CastSession session, int error) {
            loadedSessionId = null;
            if (reselectRouteId != null) {
                main.removeCallbacks(reselectTimeout);
                String routeId = reselectRouteId;
                reselectRouteId = null;
                // Give MediaRouter a moment to unselect the old route.
                main.postDelayed(() -> selectRoute(routeId), 500);
                return;
            }
            setStatus("Casting stopped. Tap Devices to cast again.");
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

    /** Reconnects if the session does not report its end after a receiver change. */
    private final Runnable reselectTimeout = () -> {
        if (reselectRouteId == null) return;
        String routeId = reselectRouteId;
        reselectRouteId = null;
        selectRoute(routeId);
    };

    private final RemoteMediaClient.ProgressListener progressListener = (progressMs, totalMs) -> {
        // While loading, after an error or after the session ended, the position reads 0: keep the
        // last real one, which Stremio saves and a retry starts from.
        RemoteMediaClient client = attachedClient;
        int state = client == null ? MediaStatus.PLAYER_STATE_UNKNOWN : client.getPlayerState();
        boolean playing = state == MediaStatus.PLAYER_STATE_PLAYING || state == MediaStatus.PLAYER_STATE_PAUSED
                || state == MediaStatus.PLAYER_STATE_BUFFERING;
        if (!playing || totalMs <= 0) return;
        lastPositionMs = progressMs;
        durationMs = totalMs;
        updateProgress();
        updateResult();
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent intent = getIntent();
        streamUri = intent.getData();
        startPositionMs = intent.getLongExtra(CastHook.EXTRA_POSITION_MS, 0);
        lastPositionMs = startPositionMs;
        originalIntent = intent.getParcelableExtra(CastHook.EXTRA_ORIGINAL_INTENT);
        fromPlayer = intent.getBooleanExtra(CastHook.EXTRA_FROM_PLAYER, false);
        subtitleUrl = intent.getStringExtra(CastHook.EXTRA_SUBTITLE_URL);
        subtitleLabel = intent.getStringExtra(CastHook.EXTRA_SUBTITLE_LABEL);
        subtitleLanguage = intent.getStringExtra(CastHook.EXTRA_SUBTITLE_LANGUAGE);
        subtitleDelayMs = intent.getLongExtra(CastHook.EXTRA_SUBTITLE_DELAY_MS, 0);

        if (streamUri == null) {
            finish();
            return;
        }

        buildUi();
        updateReceiverButton();
        // However the activity closes (back, gesture, Close), Stremio gets the last position.
        updateResult();
        setStatus("Looking for Cast devices…");

        // Remapping walks a few thousand fields, so it runs off the main thread, before any
        // Cast or MediaRouter class reads its resources.
        BACKGROUND.execute(() -> {
            LibraryResources.remap(getApplicationContext());
            main.post(this::startCast);
        });
    }

    private boolean isGone() {
        return isFinishing() || isDestroyed();
    }

    private void startCast() {
        if (isGone()) return;
        try {
            // Not activity-scoped listeners: those are dropped in onStop, and the user may leave
            // the activity before CastContext is ready.
            CastContext.getSharedInstance(this, BACKGROUND)
                    .addOnSuccessListener(main::post, this::onCastContext)
                    .addOnFailureListener(main::post, e -> {
                        Log.e(CastHook.TAG, "CastContext failed", e);
                        showError("Casting is not available: Google Play services are missing or out of date.");
                    });
        } catch (Throwable t) {
            Log.e(CastHook.TAG, "CastContext failed", t);
            showError("Casting is not available: " + t);
        }
    }

    private void onCastContext(CastContext context) {
        if (isGone()) return;
        castContext = context;
        SessionManager sessions = context.getSessionManager();
        sessions.addSessionManagerListener(sessionListener, CastSession.class);
        CastSession current = sessions.getCurrentCastSession();
        boolean sessionActive = current != null && (current.isConnected() || current.isConnecting() || current.isResuming());
        // A fallback after a playback error was for that cast only.
        ReceiverChoice.newCast();
        if (!sessionActive) ReceiverChoice.apply(this, context);
        updateReceiverButton();
        if (current != null && current.isConnected()) {
            loadOn(current);
        } else if (current != null && (current.isConnecting() || current.isResuming())) {
            // The listener loads the stream once the session is up, or shows the picker.
            setStatus("Connecting…");
        } else {
            showPicker();
        }
    }

    // region Device picker

    private void showPicker() {
        if (isGone()) return;
        ensureRouter();
        router.addCallback(selector, routerCallback, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN);

        if (pickerDialog == null) {
            pickerAdapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, new ArrayList<>());
            FrameLayout content = new FrameLayout(this);
            ListView list = new ListView(this);
            list.setAdapter(pickerAdapter);
            TextView empty = new TextView(this);
            int pad = dp(24);
            empty.setPadding(pad, dp(12), pad, dp(12));
            empty.setText("Searching for Cast devices…\nThe phone and the Chromecast need to be on the same Wi-Fi.");
            content.addView(list);
            content.addView(empty);
            list.setEmptyView(empty);
            list.setOnItemClickListener((parent, view, which, id) -> onPickerItem(which));

            pickerDialog = new AlertDialog.Builder(this)
                    .setTitle("Cast to")
                    .setView(content)
                    .setNeutralButton("Play on this phone", (dialog, which) -> playOnPhone())
                    .setNegativeButton(android.R.string.cancel, (dialog, which) -> onPickerCancelled())
                    .setOnCancelListener(dialog -> onPickerCancelled())
                    .create();
        }
        refreshPicker();
        if (!pickerDialog.isShowing()) pickerDialog.show();
        setStatus("Pick a device.");
    }

    private void ensureRouter() {
        if (router == null) router = MediaRouter.getInstance(this);
        if (selector == null) {
            selector = new MediaRouteSelector.Builder()
                    .addControlCategory(CastMediaControlIntent.categoryForCast(ReceiverChoice.current(this)))
                    .build();
        }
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
        pickerAdapter.notifyDataSetChanged();
    }

    private void onPickerItem(int which) {
        if (which >= pickerRoutes.size()) return;
        MediaRouter.RouteInfo route = pickerRoutes.get(which);
        dismissPicker();
        lastRouteId = route.getId();
        CastSession current = castContext == null ? null : castContext.getSessionManager().getCurrentCastSession();
        if (route.isSelected() && current != null && current.isConnected()) {
            // Selecting the selected route again does nothing: use its session.
            loadOn(current);
            return;
        }
        selectRoute(route.getId());
    }

    private void selectRoute(String routeId) {
        if (isGone()) return;
        ensureRouter();
        for (MediaRouter.RouteInfo route : router.getRoutes()) {
            if (route.getId().equals(routeId)) {
                setStatus("Connecting to " + route.getName() + "…");
                if (route.isSelected()) {
                    // Selecting it again does nothing; unselect first, then select it.
                    router.unselect(MediaRouter.UNSELECT_REASON_STOPPED);
                    main.postDelayed(() -> {
                        if (!isGone()) router.selectRoute(route);
                    }, 500);
                } else {
                    // The Cast framework listens to MediaRouter and starts the session for it,
                    // ending the current one if there is one.
                    router.selectRoute(route);
                }
                return;
            }
        }
        showPicker();
    }

    /**
     * Stremio's receiver did not start or could not play: switch to Google's Default Media
     * Receiver, once. Returns whether it is retrying.
     */
    private boolean tryFallback(String reason, boolean remember) {
        if (triedFallback || castContext == null || !ReceiverChoice.canFallBack(this)) return false;
        triedFallback = true;
        Log.w(CastHook.TAG, "Stremio's receiver failed (" + reason + "), switching to the Default Media Receiver");
        ReceiverChoice.useFallback(this, remember);
        setStatus("Stremio's receiver did not work (" + reason + "). Trying Google's receiver…");

        ensureRouter();
        String routeId = lastRouteId != null ? lastRouteId : router.getSelectedRoute().getId();
        selector = null;
        loadedSessionId = null;
        CastSession session = castContext.getSessionManager().getCurrentCastSession();
        boolean hadSession = session != null && (session.isConnected() || session.isConnecting() || session.isResuming());
        // Set before the receiver changes: changing it ends the session, and onSessionEnded reconnects.
        if (hadSession) {
            reselectRouteId = routeId;
            main.postDelayed(reselectTimeout, 5000);
        }
        ReceiverChoice.apply(this, castContext);
        updateReceiverButton();
        if (hadSession) {
            castContext.getSessionManager().endCurrentSession(true);
        } else {
            main.postDelayed(() -> selectRoute(routeId), 500);
        }
        return true;
    }

    /** Cancelling the first picker closes the activity; later ones leave the current session. */
    private void onPickerCancelled() {
        stopDiscovery();
        if (!isCasting()) finishWithResult();
    }

    private void dismissPicker() {
        stopDiscovery();
        if (pickerDialog != null && pickerDialog.isShowing()) pickerDialog.dismiss();
    }

    private void stopDiscovery() {
        if (router != null) router.removeCallback(routerCallback);
    }

    private boolean isCasting() {
        if (castContext == null) return false;
        CastSession session = castContext.getSessionManager().getCurrentCastSession();
        return session != null && (session.isConnected() || session.isConnecting() || session.isResuming());
    }

    // endregion

    // region Loading and controls

    private void loadOn(CastSession session) {
        if (isGone()) return;
        dismissPicker();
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
        if (router != null && !router.getSelectedRoute().isDefaultOrBluetooth()) lastRouteId = router.getSelectedRoute().getId();

        String sessionId = session.getSessionId();
        if (sessionId != null && sessionId.equals(loadedSessionId)) return;

        String url = streamUri.toString();
        String lanIp = MediaUrls.lanIpv4(this);
        String castUrl = MediaUrls.rewriteLoopback(url, lanIp);
        if (lanIp == null && MediaUrls.isLoopback(url)) {
            showError("Connect the phone to Wi-Fi: the Chromecast cannot reach this stream otherwise.");
            return;
        }
        loadedSessionId = sessionId;
        playbackErrorShown = false;

        boolean stremioReceiver = !CastConfig.DEFAULT_MEDIA_RECEIVER.equals(appIdOf(session));
        // Stremio's receiver applies the delay itself (sendSubtitle); for Google's the server does.
        String subtitle = MediaUrls.subtitleUrl(subtitleUrl, lanIp, stremioReceiver ? 0 : subtitleDelayMs);

        MediaInfo current = client.getMediaInfo();
        if (current != null && castUrl.equals(current.getContentId())) {
            client.play();
            if (stremioReceiver) sendSubtitle(session, subtitle);
            setStatus("Playing.");
            return;
        }

        MediaMetadata metadata = new MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE);
        metadata.putString(MediaMetadata.KEY_TITLE, MediaUrls.titleFrom(streamUri));
        MediaInfo.Builder infoBuilder = new MediaInfo.Builder(castUrl)
                .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
                .setContentType(MediaUrls.guessContentType(castUrl))
                .setMetadata(metadata);
        MediaLoadRequestData.Builder requestBuilder = new MediaLoadRequestData.Builder()
                .setAutoplay(true)
                .setCurrentTime(lastPositionMs);
        // Google's receiver shows a standard text track. Stremio's reads subtitles from a message
        // after the load (sendSubtitle): for plain video it ignores the tracks of the load request.
        if (subtitle != null && !stremioReceiver) {
            MediaTrack track = new MediaTrack.Builder(SUBTITLE_TRACK_ID, MediaTrack.TYPE_TEXT)
                    .setSubtype(MediaTrack.SUBTYPE_SUBTITLES)
                    .setContentId(subtitle)
                    .setContentType("text/vtt")
                    .setName(subtitleLabel)
                    .setLanguage(subtitleLanguage)
                    .build();
            List<MediaTrack> tracks = new ArrayList<>();
            tracks.add(track);
            infoBuilder.setMediaTracks(tracks);
            requestBuilder.setActiveTrackIds(new long[]{SUBTITLE_TRACK_ID});
        }
        MediaLoadRequestData request = requestBuilder.setMediaInfo(infoBuilder.build()).build();

        Log.i(CastHook.TAG, "Loading " + castUrl + " at " + lastPositionMs + " ms");
        setStatus("Loading…");
        client.load(request).setResultCallback(result -> {
            if (result.getStatus().isSuccess()) {
                if (stremioReceiver) sendSubtitle(session, subtitle);
                setStatus("Playing.");
            } else {
                String reason = CastStatusCodes.getStatusCodeString(result.getStatus().getStatusCode());
                Log.w(CastHook.TAG, "Load failed: " + reason);
                loadedSessionId = null;
                if (tryFallback(reason, false)) return;
                showError("The Cast device could not load the stream (" + reason + ").");
            }
        });
    }

    /**
     * Stremio's receiver loads subtitles from a message on the media namespace, as Stremio 1.x sent
     * it: {@code {type: "TEXT", subtype: "SUBTITLES", trackContentId, offset}} (offset in ms).
     */
    private void sendSubtitle(CastSession session, String url) {
        try {
            if (url == null) {
                // The receiver keeps the last stream's subtitles. A message without a link clears
                // them when its offset equals the current one: the first sets offset 0, the second
                // clears.
                String clear = new JSONObject().put("type", "TEXT").put("subtype", "SUBTITLES").put("offset", 0).toString();
                session.sendMessage(MEDIA_NAMESPACE, clear);
                session.sendMessage(MEDIA_NAMESPACE, clear);
                return;
            }
            JSONObject message = new JSONObject()
                    .put("type", "TEXT")
                    .put("subtype", "SUBTITLES")
                    .put("trackContentId", url)
                    .put("offset", subtitleDelayMs);
            Log.i(CastHook.TAG, "Subtitles " + url + " with offset " + subtitleDelayMs + " ms");
            session.sendMessage(MEDIA_NAMESPACE, message.toString()).setResultCallback(status -> {
                if (!status.isSuccess()) Log.w(CastHook.TAG, "Subtitle message failed: " + status);
            });
        } catch (JSONException | RuntimeException e) {
            Log.w(CastHook.TAG, "Subtitle message failed", e);
        }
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
                    if (!playbackErrorShown) {
                        playbackErrorShown = true;
                        if (!tryFallback("playback error", false)) showError("The Cast device could not play the stream.");
                    }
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

    /** Opens the player Stremio would have opened and passes its result back to Stremio. */
    private void playOnPhone() {
        dismissPicker();
        if (castContext != null) castContext.getSessionManager().endCurrentSession(true);
        if (originalIntent == null) {
            // From the cast button: Stremio's player is behind this activity, at the position.
            finishWithResult();
            return;
        }
        try {
            startActivityForResult(originalIntent, REQUEST_PHONE_PLAYER);
            setStatus("Playing on this phone…");
        } catch (ActivityNotFoundException e) {
            Log.w(CastHook.TAG, "No external player", e);
            showError("No video player is installed on this phone.");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQUEST_PHONE_PLAYER) {
            setResult(resultCode, data);
            finish();
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    /** One error dialog at a time; a newer error replaces the text. */
    private void showError(String message) {
        if (isGone()) return;
        setStatus(message);
        if (errorDialog == null) {
            errorDialog = new AlertDialog.Builder(this)
                    .setTitle("Cast")
                    .setMessage(message)
                    .setPositiveButton("Play on this phone", (d, w) -> playOnPhone())
                    .setNeutralButton("Devices", (d, w) -> showPicker())
                    .setNegativeButton(android.R.string.cancel, null)
                    .create();
        } else {
            errorDialog.setMessage(message);
        }
        if (!errorDialog.isShowing()) errorDialog.show();
    }

    private void updateReceiverButton() {
        if (receiverButton != null) {
            receiverButton.setVisibility(ReceiverChoice.isRemembered(this) ? View.VISIBLE : View.GONE);
        }
    }

    private void setStatus(String text) {
        if (statusView != null) statusView.setText(text);
    }

    /** Sets the result like external players do, so Stremio can resume from the position. */
    private void updateResult() {
        Intent result = new Intent();
        result.putExtra("position", (int) lastPositionMs);
        if (durationMs > 0) result.putExtra("duration", (int) durationMs);
        setResult(RESULT_OK, result);
    }

    private void finishWithResult() {
        updateResult();
        finish();
    }

    @Override
    public void finish() {
        if (fromPlayer && !isFinishing()) CastButton.onCastClosed(lastPositionMs, isCasting());
        super.finish();
    }

    @Override
    protected void onDestroy() {
        stopDiscovery();
        main.removeCallbacksAndMessages(null);
        if (pickerDialog != null) pickerDialog.dismiss();
        if (errorDialog != null) errorDialog.dismiss();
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
        row2.addView(button("Devices", v -> showPicker()));
        row2.addView(button("Stop casting", v -> stopCasting()));
        row2.addView(button("Close", v -> finishWithResult()));
        root.addView(row2);

        // Shown while the default receiver is remembered, to try Stremio's again (for subtitles).
        receiverButton = button("Use Stremio's receiver again", v -> {
            ReceiverChoice.forget(this);
            if (castContext != null && !isCasting()) ReceiverChoice.apply(this, castContext);
            selector = null;
            setStatus("Stremio's receiver is used from the next connection.");
            updateReceiverButton();
        });
        root.addView(receiverButton);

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
