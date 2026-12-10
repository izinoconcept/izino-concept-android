package com.sunmaria.app358;

import android.app.Activity;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.gms.ads.AdListener;
import com.google.android.gms.ads.AdRequest;
import com.google.android.gms.ads.AdSize;
import com.google.android.gms.ads.AdView;
import com.google.android.gms.ads.FullScreenContentCallback;
import com.google.android.gms.ads.LoadAdError;
import com.google.android.gms.ads.MobileAds;
import com.google.android.gms.ads.ResponseInfo;
import com.google.android.gms.ads.interstitial.InterstitialAd;
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback;
import com.startapp.sdk.ads.banner.Banner;
import com.startapp.sdk.ads.banner.BannerListener;
import com.startapp.sdk.adsbase.Ad;
import com.startapp.sdk.adsbase.StartAppAd;
import com.startapp.sdk.adsbase.adlisteners.AdEventListener;

/**
 * Ads for I.ZINO CONCEPT.
 *
 *  AdMob banner       -> its own slot (R.id.banner_container). Collapses when AdMob has no ad (no blank strip).
 *  Start.io banner    -> its own slot (R.id.startapp_banner_container), independent of AdMob.
 *  AdMob interstitial -> full screen, max one per BuildConfig.INTERSTITIAL_INTERVAL_MS, on page finish.
 *  Start.io interstitial -> separate switch below (currently OFF).
 *
 *  Every ad request that fails ("no fill") is retried with a growing delay (1, 2, 4, 8, 16, 30 minutes)
 *  instead of on every page load, because repeated failed requests lower the match rate.
 *  Start.io itself is started by its own provider from the manifest App ID (no init call here).
 */
public class AdManager {
    private static final String TAG = "AdManager";
    private static final long FIRST_AD_DELAY_MS = 20000L;
    private static final long BACKOFF_BASE_MS = 60000L;        // 1 minute
    private static final long BACKOFF_MAX_MS = 30 * 60000L;    // 30 minutes

    // ================================================================== SWITCHES
    /**
     * Start.io full-screen (interstitial) ads. Independent of the Start.io banner below.
     *   0 = OFF
     *   1 = backup only: used only when AdMob has no interstitial ready (rarely shows when AdMob fills)
     *   2 = alternate with AdMob: AdMob, Start.io, AdMob, ...   <- current
     * NOTE: this format once served a fake-virus video ad. If that returns, set to 0 and report it to Start.io.
     */
    private static final int STARTAPP_INTERSTITIAL_MODE = 2;  // 2 = alternate with AdMob

    /**
     * Start.io banner:
     *   0 = off
     *   1 = only when the AdMob banner has no ad
     *   2 = always, in its own slot below the AdMob banner
     */
    private static final int STARTAPP_BANNER_MODE = 1;  // 1 = backup only when AdMob has no fill

    /** Type of Start.io full-screen ad to request when mode above is 1 or 2. */
    private static final StartAppAd.AdMode STARTAPP_AD_MODE = StartAppAd.AdMode.FULLPAGE;

    /** TESTING ONLY (use with a DEBUG build): AdMob off, only Start.io banner + interstitial. Must be false for release. */
    private static final boolean STARTAPP_ONLY_TEST = false;

    /** TEMPORARY: pop-up naming the network just before each full-screen ad. */
    private static final boolean SHOW_NETWORK_TOAST = false;

    /** TEMPORARY DIAGNOSTIC: short pop-ups with ad load results/errors, also in RELEASE builds. Set to false when done. */
    private static final boolean SHOW_AD_ERRORS = false;  // set true only while debugging ad fill issues
    // ====================================================================

    private static final boolean ENABLE_STARTAPP = STARTAPP_INTERSTITIAL_MODE > 0 || STARTAPP_ONLY_TEST;

    private final Activity activity;
    private ViewGroup admobContainer;
    private ViewGroup startAppContainer;

    // AdMob banner
    private AdView bannerView;
    private boolean admobBannerLoaded;
    private int admobBannerFailures;
    private final Runnable admobBannerRetry = this::retryAdmobBanner;

    // Start.io banner
    private Banner startAppBanner;
    private int startBannerFailures;
    private final Runnable startBannerRetry = this::showStartAppBanner;

    // AdMob interstitial
    private InterstitialAd admobInterstitial;
    private boolean admobLoading;
    private int admobInterstitialFailures;
    private long admobInterstitialNextTry;

    // Start.io interstitial
    private StartAppAd startAppAd;
    private boolean startAppReady;
    private boolean startAppLoading;
    private int startInterstitialFailures;
    private long startInterstitialNextTry;
    private boolean startAppTurn = false; // used by interstitial mode 2

    private long lastShown;

    public AdManager(Activity activity) {
        this.activity = activity;
        // First interstitial becomes eligible after FIRST_AD_DELAY_MS, then every INTERSTITIAL_INTERVAL_MS
        long head = Math.max(0L, BuildConfig.INTERSTITIAL_INTERVAL_MS - FIRST_AD_DELAY_MS);
        lastShown = SystemClock.elapsedRealtime() - head;
    }

    /** Old entry point: both banners share one container. */
    public void init(ViewGroup admobSlot) {
        init(admobSlot, null);
    }

    public void init(ViewGroup admobSlot, @Nullable ViewGroup startAppSlot) {
        this.admobContainer = admobSlot;
        this.startAppContainer = startAppSlot != null ? startAppSlot : admobSlot;
        MobileAds.initialize(activity, status -> { });

        if (STARTAPP_ONLY_TEST) {
            showStartAppBanner();
        } else {
            loadBanner();
            loadAdmobInterstitial();
            if (STARTAPP_BANNER_MODE == 2) showStartAppBanner();
        }
        if (ENABLE_STARTAPP) loadStartApp();
    }

    // ---------------------------------------------------------------- helpers
    private static long backoffMs(int failures) {
        if (failures <= 0) return 0L;
        long ms = BACKOFF_BASE_MS << Math.min(failures - 1, 5);
        return Math.min(ms, BACKOFF_MAX_MS);
    }

    /** Which ad source filled the request, e.g. io.start.mediation.admob.StartIoAdapter means Start.io via AdMob. */
    private static String sourceOf(@Nullable ResponseInfo info) {
        String name = info == null ? null : info.getMediationAdapterClassName();
        return name == null ? "unknown" : name;
    }

    private void toast(String msg) {
        if (BuildConfig.DEBUG || SHOW_AD_ERRORS) {
            Toast.makeText(activity, msg, Toast.LENGTH_LONG).show();
        }
    }

    private void report(String what, @Nullable LoadAdError error) {
        String msg = what + " failed" + (error == null ? "" : ": code=" + error.getCode() + " " + error.getMessage());
        Log.w(TAG, msg);
        toast(msg);
    }

    private boolean activityGone() {
        return activity.isFinishing() || activity.isDestroyed();
    }

    // ---------------------------------------------------------------- AdMob banner
    private void loadBanner() {
        admobContainer.post(() -> {
            DisplayMetrics dm = activity.getResources().getDisplayMetrics();
            float widthPx = admobContainer.getWidth() > 0 ? admobContainer.getWidth() : dm.widthPixels;
            int widthDp = (int) (widthPx / dm.density);
            bannerView = new AdView(activity);
            bannerView.setAdUnitId(BuildConfig.ADMOB_BANNER_ID);
            bannerView.setAdSize(AdSize.getCurrentOrientationAnchoredAdaptiveBannerAdSize(activity, widthDp));
            bannerView.setAdListener(new AdListener() {
                @Override
                public void onAdLoaded() {
                    admobBannerLoaded = true;
                    admobBannerFailures = 0;
                    admobContainer.removeCallbacks(admobBannerRetry);
                    bannerView.setVisibility(View.VISIBLE);
                    toast("AdMob banner loaded via " + sourceOf(bannerView.getResponseInfo()));
                    if (STARTAPP_BANNER_MODE == 1) hideStartAppBanner();
                }

                @Override
                public void onAdFailedToLoad(@NonNull LoadAdError error) {
                    admobBannerLoaded = false;
                    admobBannerFailures++;
                    report("AdMob banner", error);
                    bannerView.setVisibility(View.GONE); // no blank strip when AdMob has no ad
                    if (STARTAPP_BANNER_MODE == 1) showStartAppBanner();
                    scheduleAdmobBannerRetry();
                }
            });
            admobContainer.addView(bannerView, 0);
            bannerView.loadAd(new AdRequest.Builder().build());
        });
    }

    private void scheduleAdmobBannerRetry() {
        if (admobContainer == null) return;
        admobContainer.removeCallbacks(admobBannerRetry);
        admobContainer.postDelayed(admobBannerRetry, backoffMs(admobBannerFailures));
    }

    private void retryAdmobBanner() {
        if (activityGone() || bannerView == null || admobBannerLoaded) return;
        bannerView.setVisibility(View.VISIBLE);
        bannerView.loadAd(new AdRequest.Builder().build());
    }

    // ---------------------------------------------------------------- Start.io banner (own slot)
    private void showStartAppBanner() {
        if (STARTAPP_BANNER_MODE == 0 && !STARTAPP_ONLY_TEST) return;
        if (startAppBanner != null || startAppContainer == null) return;
        if (activityGone()) return;
        try {
            startAppBanner = new Banner(activity, new BannerListener() {
                @Override
                public void onReceiveAd(View banner) {
                    startBannerFailures = 0;
                    Log.i(TAG, "Start.io banner received an ad");
                    toast("Start.io banner: ad received");
                }

                @Override
                public void onFailedToReceiveAd(View banner) {
                    Log.w(TAG, "Start.io banner: no ad");
                    toast("Start.io banner: no ad (failed)");
                    startBannerFailures++;
                    hideStartAppBanner();            // no empty slot
                    if (startAppContainer != null && !activityGone()) {
                        startAppContainer.removeCallbacks(startBannerRetry);
                        startAppContainer.postDelayed(startBannerRetry, backoffMs(startBannerFailures));
                    }
                }

                @Override
                public void onImpression(View banner) {
                    Log.i(TAG, "Start.io banner impression");
                }

                @Override
                public void onClick(View banner) {
                    Log.i(TAG, "Start.io banner clicked");
                }
            });
            ViewGroup.LayoutParams lp;
            if (startAppContainer instanceof FrameLayout) {
                lp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM);
            } else {
                lp = new ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            }
            startAppContainer.addView(startAppBanner, lp);
            startAppContainer.setVisibility(View.VISIBLE);
            Log.i(TAG, "Start.io banner added");
            toast("Start.io banner requested");
        } catch (Throwable t) {
            Log.w(TAG, "Start.io banner failed", t);
            startAppBanner = null;
        }
    }

    private void hideStartAppBanner() {
        if (startAppBanner != null && startAppContainer != null) {
            startAppContainer.removeView(startAppBanner);
            startAppBanner = null;
        }
    }

    // ---------------------------------------------------------------- AdMob interstitial
    private void loadAdmobInterstitial() {
        if (admobLoading || admobInterstitial != null) return;
        if (SystemClock.elapsedRealtime() < admobInterstitialNextTry) return; // backing off after "no fill"
        admobLoading = true;
        InterstitialAd.load(activity, BuildConfig.ADMOB_INTERSTITIAL_ID, new AdRequest.Builder().build(),
                new InterstitialAdLoadCallback() {
                    @Override
                    public void onAdLoaded(@NonNull InterstitialAd ad) {
                        admobInterstitial = ad;
                        admobLoading = false;
                        admobInterstitialFailures = 0;
                        admobInterstitialNextTry = 0L;
                        Log.i(TAG, "AdMob interstitial loaded");
                        toast("AdMob interstitial loaded via " + sourceOf(ad.getResponseInfo()));
                    }

                    @Override
                    public void onAdFailedToLoad(@NonNull LoadAdError error) {
                        admobInterstitial = null;
                        admobLoading = false;
                        admobInterstitialFailures++;
                        admobInterstitialNextTry = SystemClock.elapsedRealtime() + backoffMs(admobInterstitialFailures);
                        report("AdMob interstitial", error);
                    }
                });
    }

    // ---------------------------------------------------------------- Start.io interstitial
    private void loadStartApp() {
        if (startAppLoading || startAppReady) return;
        if (SystemClock.elapsedRealtime() < startInterstitialNextTry) return;
        startAppLoading = true;
        final StartAppAd ad = new StartAppAd(activity);
        ad.loadAd(STARTAPP_AD_MODE, new AdEventListener() {
            @Override
            public void onReceiveAd(@NonNull Ad received) {
                startAppAd = ad;
                startAppReady = true;
                startAppLoading = false;
                startInterstitialFailures = 0;
                startInterstitialNextTry = 0L;
                Log.i(TAG, "Start.io interstitial loaded");
                toast("Start.io interstitial loaded");
            }

            @Override
            public void onFailedToReceiveAd(@Nullable Ad failed) {
                startAppAd = null;
                startAppReady = false;
                startAppLoading = false;
                startInterstitialFailures++;
                startInterstitialNextTry = SystemClock.elapsedRealtime() + backoffMs(startInterstitialFailures);
                Log.w(TAG, "Start.io interstitial failed to load");
                toast("Start.io interstitial failed to load");
            }
        });
    }

    private void label(String network) {
        if (SHOW_NETWORK_TOAST) {
            Toast.makeText(activity, "Ad network: " + network, Toast.LENGTH_LONG).show();
        }
    }

    /** Call after a page finishes loading. Shows at most one interstitial per interval. */
    public void maybeShowInterstitial() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastShown < BuildConfig.INTERSTITIAL_INTERVAL_MS) return;
        if (activityGone()) return;

        boolean admobReady = !STARTAPP_ONLY_TEST && admobInterstitial != null;
        boolean startReady = ENABLE_STARTAPP && startAppReady && startAppAd != null;

        boolean useStartApp;
        if (STARTAPP_ONLY_TEST) {
            useStartApp = startReady;
        } else if (STARTAPP_INTERSTITIAL_MODE == 2) {
            useStartApp = startReady && (startAppTurn || !admobReady);
        } else {
            useStartApp = startReady && !admobReady; // mode 1: backup only (mode 0: startReady is always false)
        }

        if (useStartApp) {
            StartAppAd ad = startAppAd;
            startAppAd = null;
            startAppReady = false;
            lastShown = now;
            startAppTurn = false;
            try {
                Log.i(TAG, "SHOWING Start.io interstitial");
                label("Start.io");
                ad.showAd();
            } catch (Throwable t) {
                Log.w(TAG, "Start.io show failed", t);
            }
            loadStartApp();
        } else if (admobReady) {
            InterstitialAd ad = admobInterstitial;
            admobInterstitial = null;
            lastShown = now;
            startAppTurn = true;
            ad.setFullScreenContentCallback(new FullScreenContentCallback() {
                @Override
                public void onAdDismissedFullScreenContent() {
                    loadAdmobInterstitial();
                }
            });
            Log.i(TAG, "SHOWING AdMob interstitial");
            label("AdMob");
            ad.show(activity);
        } else {
            // Nothing ready yet: try to load for next time (respects the back-off after "no fill")
            if (!STARTAPP_ONLY_TEST) loadAdmobInterstitial();
            if (ENABLE_STARTAPP) loadStartApp();
        }
    }

    public void pause() { if (bannerView != null) bannerView.pause(); }
    public void resume() { if (bannerView != null) bannerView.resume(); }

    public void destroy() {
        if (admobContainer != null) admobContainer.removeCallbacks(admobBannerRetry);
        if (startAppContainer != null) startAppContainer.removeCallbacks(startBannerRetry);
        if (bannerView != null) bannerView.destroy();
    }
}
