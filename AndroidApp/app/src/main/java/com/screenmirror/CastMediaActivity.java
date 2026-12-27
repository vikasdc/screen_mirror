package com.screenmirror;

import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.PickVisualMediaRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.mediarouter.app.MediaRouteButton;

import com.google.android.gms.cast.CastDevice;
import com.google.android.gms.cast.MediaInfo;
import com.google.android.gms.cast.MediaLoadRequestData;
import com.google.android.gms.cast.MediaMetadata;
import com.google.android.gms.cast.MediaStatus;
import com.google.android.gms.cast.framework.CastButtonFactory;
import com.google.android.gms.cast.framework.CastContext;
import com.google.android.gms.cast.framework.CastSession;
import com.google.android.gms.cast.framework.SessionManagerListener;
import com.google.android.gms.cast.framework.media.RemoteMediaClient;

import java.io.IOException;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Lets the user pick photos and videos and shows them on a Google Cast device. */
public class CastMediaActivity extends AppCompatActivity {

    private static final String TAG = "CastMedia";
    private static final int MAX_ITEMS = 50;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final List<Uri> items = new ArrayList<>();
    private int position;
    private boolean castStarted;

    private MediaServer server;
    private CastContext castContext;
    private CastSession session;
    private RemoteMediaClient client;

    private MediaRouteButton routeButton;
    private ImageView preview;
    private TextView status;
    private TextView counter;
    private View controls;
    private View connect;
    private View playPause;

    private final ActivityResultLauncher<PickVisualMediaRequest> picker = registerForActivityResult(
            new ActivityResultContracts.PickMultipleVisualMedia(MAX_ITEMS), this::onPicked);

    private final RemoteMediaClient.Callback mediaCallback = new RemoteMediaClient.Callback() {
        @Override
        public void onStatusUpdated() {
            if (client != null && client.getPlayerState() == MediaStatus.PLAYER_STATE_IDLE
                    && client.getIdleReason() == MediaStatus.IDLE_REASON_FINISHED
                    && position < items.size() - 1) {
                move(1);
            }
        }
    };

    private final SessionManagerListener<CastSession> sessionListener = new SessionManagerListener<CastSession>() {
        @Override
        public void onSessionStarted(@NonNull CastSession s, @NonNull String id) {
            setSession(s);
            castCurrent();
        }

        @Override
        public void onSessionResumed(@NonNull CastSession s, boolean wasSuspended) {
            setSession(s);
        }

        @Override
        public void onSessionEnded(@NonNull CastSession s, int error) {
            setSession(null);
        }

        @Override
        public void onSessionStartFailed(@NonNull CastSession s, int error) {
            setSession(null);
        }

        @Override
        public void onSessionResumeFailed(@NonNull CastSession s, int error) {
            setSession(null);
        }

        @Override
        public void onSessionStarting(@NonNull CastSession s) {}

        @Override
        public void onSessionEnding(@NonNull CastSession s) {}

        @Override
        public void onSessionResuming(@NonNull CastSession s, @NonNull String id) {}

        @Override
        public void onSessionSuspended(@NonNull CastSession s, int reason) {}
    };

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_cast_media);
        Insets.apply(this);

        routeButton = findViewById(R.id.castRouteButton);
        preview = findViewById(R.id.castPreview);
        status = findViewById(R.id.castStatus);
        counter = findViewById(R.id.castCounter);
        controls = findViewById(R.id.castControls);
        connect = findViewById(R.id.castConnect);
        playPause = findViewById(R.id.castPlayPause);

        findViewById(R.id.castBack).setOnClickListener(v -> finish());
        findViewById(R.id.castChoose).setOnClickListener(v -> picker.launch(
                new PickVisualMediaRequest.Builder()
                        .setMediaType(ActivityResultContracts.PickVisualMedia.ImageAndVideo.INSTANCE)
                        .build()));
        connect.setOnClickListener(v -> routeButton.performClick());
        findViewById(R.id.castPrevious).setOnClickListener(v -> move(-1));
        findViewById(R.id.castNext).setOnClickListener(v -> move(1));
        playPause.setOnClickListener(v -> {
            if (client != null) client.togglePlayback();
        });
        findViewById(R.id.castStop).setOnClickListener(v -> {
            if (castContext != null) castContext.getSessionManager().endCurrentSession(true);
        });

        render();
        setUpCast();
        Ads.preloadInterstitial(this);
    }

    private void setUpCast() {
        try {
            CastContext.getSharedInstance(this, io)
                    .addOnSuccessListener(this, context -> {
                        castContext = context;
                        CastButtonFactory.setUpMediaRouteButton(getApplicationContext(), routeButton);
                        context.getSessionManager().addSessionManagerListener(sessionListener, CastSession.class);
                        setSession(context.getSessionManager().getCurrentCastSession());
                    })
                    .addOnFailureListener(this, e -> castUnavailable(e));
        } catch (RuntimeException e) {
            // Thrown on phones without Google Play services.
            castUnavailable(e);
        }
    }

    private void castUnavailable(Exception e) {
        Log.w(TAG, "Cast unavailable", e);
        routeButton.setVisibility(View.GONE);
        connect.setEnabled(false);
        status.setText(R.string.cast_media_unavailable);
    }

    private void onPicked(List<Uri> uris) {
        if (uris.isEmpty()) return;
        items.clear();
        items.addAll(uris);
        position = 0;
        render();
        castCurrent();
    }

    private void move(int step) {
        int next = position + step;
        if (next < 0 || next >= items.size()) return;
        position = next;
        render();
        castCurrent();
    }

    private void setSession(@Nullable CastSession newSession) {
        if (client != null) client.unregisterCallback(mediaCallback);
        session = newSession;
        client = newSession == null ? null : newSession.getRemoteMediaClient();
        if (client != null) client.registerCallback(mediaCallback);
        if (newSession == null) {
            io.execute(this::closeServer);
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        render();
    }

    private void render() {
        boolean connected = session != null;
        boolean hasItems = !items.isEmpty();
        CastDevice device = connected ? session.getCastDevice() : null;
        status.setText(device == null
                ? getString(R.string.cast_media_status_idle)
                : getString(R.string.cast_media_status_connected, device.getFriendlyName()));
        connect.setVisibility(connected ? View.GONE : View.VISIBLE);
        controls.setVisibility(hasItems ? View.VISIBLE : View.GONE);
        findViewById(R.id.castStop).setVisibility(connected ? View.VISIBLE : View.GONE);
        findViewById(R.id.castPrevious).setEnabled(position > 0);
        findViewById(R.id.castNext).setEnabled(position < items.size() - 1);
        if (!hasItems) return;

        Uri uri = items.get(position);
        boolean video = isVideo(uri);
        counter.setText(getString(R.string.cast_media_position, position + 1, items.size()));
        playPause.setVisibility(connected && video ? View.VISIBLE : View.GONE);
        if (uri.equals(preview.getTag())) return;
        preview.setTag(uri);
        preview.setImageDrawable(null);
        io.execute(() -> {
            try {
                Bitmap bitmap = video ? Photos.videoFrame(this, uri) : Photos.decode(getContentResolver(), uri);
                main.post(() -> {
                    if (uri.equals(preview.getTag())) preview.setImageBitmap(bitmap);
                });
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "No preview for " + uri, e);
            }
        });
    }

    private boolean isVideo(Uri uri) {
        String type = getContentResolver().getType(uri);
        return type != null && type.startsWith("video/");
    }

    private void castCurrent() {
        if (session == null || session.getCastDevice() == null || items.isEmpty()) return;
        Uri uri = items.get(position);
        InetAddress tv = session.getCastDevice().getInetAddress();
        io.execute(() -> {
            try {
                if (server == null) server = new MediaServer(getContentResolver(), tv);
                String url = server.share(uri);
                main.post(() -> load(uri, url));
            } catch (IOException e) {
                Log.w(TAG, "Could not serve " + uri, e);
                main.post(this::showCastError);
            }
        });
    }

    private void load(Uri uri, String url) {
        if (client == null || !uri.equals(items.get(position))) return;
        boolean video = isVideo(uri);
        String type = getContentResolver().getType(uri);
        MediaInfo media = new MediaInfo.Builder(url)
                .setStreamType(video ? MediaInfo.STREAM_TYPE_BUFFERED : MediaInfo.STREAM_TYPE_NONE)
                .setContentType(video || "image/gif".equals(type) ? type : "image/jpeg")
                .setMetadata(new MediaMetadata(video
                        ? MediaMetadata.MEDIA_TYPE_MOVIE : MediaMetadata.MEDIA_TYPE_PHOTO))
                .build();
        client.load(new MediaLoadRequestData.Builder().setMediaInfo(media).setAutoplay(true).build())
                .setResultCallback(result -> {
                    if (result.getStatus().isSuccess()) {
                        castStarted = true;
                    } else if (!isDestroyed() && uri.equals(items.get(position))) {
                        Log.w(TAG, "Load failed: " + result.getStatus());
                        showCastError();
                    }
                });
    }

    /** Runs on the io thread, which owns the server. */
    private void closeServer() {
        if (server != null) server.close();
        server = null;
    }

    private void showCastError() {
        if (!isDestroyed()) Toast.makeText(this, R.string.cast_media_error, Toast.LENGTH_LONG).show();
    }

    @Override
    public void finish() {
        if (castStarted) Ads.onCastFinished();
        super.finish();
    }

    @Override
    protected void onDestroy() {
        if (castContext != null) {
            castContext.getSessionManager().removeSessionManagerListener(sessionListener, CastSession.class);
            castContext.getSessionManager().endCurrentSession(true);
        }
        if (client != null) client.unregisterCallback(mediaCallback);
        io.execute(this::closeServer);
        io.shutdown();
        super.onDestroy();
    }
}
