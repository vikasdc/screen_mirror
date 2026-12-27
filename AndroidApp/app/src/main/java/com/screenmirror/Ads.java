package com.screenmirror;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.startapp.sdk.ads.banner.BannerFormat;
import com.startapp.sdk.ads.banner.BannerRequest;
import com.startapp.sdk.adsbase.Ad;
import com.startapp.sdk.adsbase.StartAppAd;
import com.startapp.sdk.adsbase.StartAppSDK;
import com.startapp.sdk.adsbase.adlisteners.AdEventListener;

import java.util.ArrayList;
import java.util.List;

/** All Start.io calls. Nothing here reaches the SDK before the user makes a consent choice. */
final class Ads {

    private static final String PRIVACY_URL = "https://getaircast.netlify.app/aircast/privacy.html";
    private static final long INTERSTITIAL_GAP_MS = 10 * 60 * 1000L;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final List<Runnable> waiting = new ArrayList<>();
    private static boolean started;
    private static boolean ready;
    private static StartAppAd interstitial;
    private static boolean interstitialPending;
    private static long lastInterstitialAt = -INTERSTITIAL_GAP_MS;

    private Ads() {}

    static boolean isEnabled() {
        return !BuildConfig.STARTIO_APP_ID.isEmpty();
    }

    private static boolean canRequest(Context context) {
        return isEnabled() && new AppPreferences(context).hasAdConsentChoice();
    }

    private static void whenReady(Context context, Runnable action) {
        if (ready) {
            action.run();
            return;
        }
        waiting.add(action);
        if (started) return;
        started = true;
        Context app = context.getApplicationContext();
        // Set before start-up so the SDK's first request already respects it.
        applyConsent(app);
        StartAppSDK.setTestAdsEnabled(BuildConfig.TEST_ADS);
        StartAppSDK.initParams(app, BuildConfig.STARTIO_APP_ID)
                .setCallback(() -> MAIN.post(() -> {
                    // Again, in case the choice changed during start-up.
                    applyConsent(app);
                    ready = true;
                    for (Runnable queued : waiting) queued.run();
                    waiting.clear();
                }))
                .init();
    }

    private static void applyConsent(Context app) {
        AppPreferences prefs = new AppPreferences(app);
        boolean granted = prefs.isAdConsentGranted();
        StartAppSDK.setUserConsent(app, "pas", prefs.getAdConsentTime(), granted);
        StartAppSDK.getExtras(app).edit()
                .putString("IABUSPrivacy_String", granted ? "1YNN" : "1YYN")
                .apply();
    }

    static void showConsentDialog(Activity activity, Runnable onChoice) {
        View view = activity.getLayoutInflater().inflate(R.layout.dialog_consent, null);
        AlertDialog dialog = new MaterialAlertDialogBuilder(activity)
                .setView(view)
                .setCancelable(new AppPreferences(activity).hasAdConsentChoice())
                .create();
        view.findViewById(R.id.consentAccept).setOnClickListener(v -> choose(activity, dialog, true, onChoice));
        view.findViewById(R.id.consentDecline).setOnClickListener(v -> choose(activity, dialog, false, onChoice));
        view.findViewById(R.id.consentPolicy).setOnClickListener(v -> {
            try {
                activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(PRIVACY_URL)));
            } catch (Exception ignored) {
                // No browser installed.
            }
        });
        dialog.show();
    }

    private static void choose(Activity activity, AlertDialog dialog, boolean granted, Runnable onChoice) {
        new AppPreferences(activity).setAdConsent(granted);
        if (started) applyConsent(activity.getApplicationContext());
        dialog.dismiss();
        onChoice.run();
    }

    static void loadBanner(Activity activity, FrameLayout slot) {
        if (!canRequest(activity)) return;
        whenReady(activity, () -> new BannerRequest(activity.getApplicationContext())
                .setAdFormat(BannerFormat.BANNER)
                .load((creator, error) -> MAIN.post(() -> {
                    if (creator == null || activity.isDestroyed()) return;
                    View banner = creator.create(activity, null);
                    slot.removeAllViews();
                    slot.addView(banner, new FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.WRAP_CONTENT,
                            FrameLayout.LayoutParams.WRAP_CONTENT,
                            Gravity.CENTER));
                })));
    }

    static void preloadInterstitial(Context context) {
        if (!canRequest(context)) return;
        Context app = context.getApplicationContext();
        whenReady(app, () -> {
            if (interstitial != null) return;
            interstitial = new StartAppAd(app);
            interstitial.loadAd(new AdEventListener() {
                @Override
                public void onReceiveAd(@NonNull Ad ad) {}

                @Override
                public void onFailedToReceiveAd(@Nullable Ad ad) {
                    // Cleared so the next visit to the cast screen tries again.
                    interstitial = null;
                }
            });
        });
    }

    /** Queues one full-screen ad for the return to the home screen after a cast has ended. */
    static void onCastFinished() {
        interstitialPending = true;
    }

    static void showPendingInterstitial(Activity activity) {
        if (!interstitialPending) return;
        interstitialPending = false;
        if (interstitial == null || !canRequest(activity)) return;
        if (SystemClock.elapsedRealtime() - lastInterstitialAt < INTERSTITIAL_GAP_MS) return;
        if (interstitial.isReady() && interstitial.showAd()) {
            lastInterstitialAt = SystemClock.elapsedRealtime();
        }
        interstitial = null;
    }
}
