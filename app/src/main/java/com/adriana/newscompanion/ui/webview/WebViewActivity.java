package com.adriana.newscompanion.ui.webview;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.support.v4.media.MediaBrowserCompat;
import android.support.v4.media.MediaMetadataCompat;
import android.support.v4.media.session.MediaControllerCompat;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;
import android.text.TextUtils;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MenuItem;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.Observer;
import androidx.lifecycle.ViewModelProvider;

import io.reactivex.rxjava3.disposables.CompositeDisposable;
import io.reactivex.rxjava3.disposables.Disposable;

import com.adriana.newscompanion.R;
import com.adriana.newscompanion.data.playlist.Playlist;
import com.adriana.newscompanion.data.playlist.PlaylistRepository;
import com.adriana.newscompanion.data.sharedpreferences.SharedPreferencesRepository;
import com.adriana.newscompanion.model.EntryInfo;
import com.adriana.newscompanion.model.PlaybackStateModel;
import com.adriana.newscompanion.service.tts.TtsExtractor;
import com.adriana.newscompanion.service.tts.TtsPlayer;
import com.adriana.newscompanion.service.tts.TtsPlaylist;
import com.adriana.newscompanion.service.tts.TtsService;
import com.adriana.newscompanion.databinding.ActivityWebviewBinding;
import com.adriana.newscompanion.service.util.TextUtil;
import com.adriana.newscompanion.ui.feed.ReloadDialog;
import com.adriana.newscompanion.data.entry.Entry;
import com.adriana.newscompanion.data.entry.EntryRepository;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.google.android.material.snackbar.Snackbar;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import javax.inject.Inject;

import dagger.hilt.android.AndroidEntryPoint;
import com.adriana.newscompanion.data.repository.TranslationRepository;

@AndroidEntryPoint
public class WebViewActivity extends AppCompatActivity implements WebViewListener {
    private final static String TAG = "WebViewActivity";
    private LiveData<Entry> autoTranslationObserver;
    private Observer<Entry> checkAutoTranslated;
    private ActivityWebviewBinding binding;
    private WebViewViewModel webViewViewModel;
    private WebView webView;
    private LinearProgressIndicator loading;
    private MenuItem browserButton;
    private MenuItem offlineButton;
    private MenuItem reloadButton;
    private MenuItem bookmarkButton;
    private MenuItem translationButton;
    private MenuItem highlightTextButton;
    private MenuItem backgroundMusicButton;
    private MenuItem summarizeButton;
    private String currentLink;
    private long currentId;
    private int currentPlaylistIndex = -1;
    private static final java.util.concurrent.atomic.AtomicInteger playbackRequestCounter = new java.util.concurrent.atomic.AtomicInteger(0);
    private void logPlayReq(int reqId, String stage, long entryId) {
        Log.e("PLAY_REQ_TRACE", "PLAY_REQ #" + reqId
                + " stage=" + stage
                + " entry=" + entryId
                + " currentId=" + currentId
                + " currentPlaylistIndex=" + currentPlaylistIndex
                + " thread=" + Thread.currentThread().getName()
                + " ts=" + System.currentTimeMillis());
    }
    private long feedId;
    private String html;
    private String content;
    private String bookmark;
    private boolean isPlaying;
    private boolean isReadingMode;
    private boolean showOfflineButton;
    private boolean clearHistory;
    private boolean isInitialLoad = true;
    private boolean isSummaryView = false;
    private boolean summaryAutoShown = false;
    private String originalHtmlForSummary; // To store content when showing a summary

    private MenuItem toggleTranslationButton;
    private boolean isTranslatedView = false;
    private MaterialToolbar toolbar;

    private String targetLanguage;
    private String translationMethod;
    private TextUtil textUtil;
    private CompositeDisposable compositeDisposable;
    private LiveData<Entry> liveEntryObserver;
    private Snackbar aiSnackbar;
    private String currentAiSnackbarMessage = "";

    private MenuItem switchPlayModeButton;
    private LinearLayout functionButtonsReadingMode;

    private MenuItem switchReadModeButton;
    private MaterialButton playPauseButton;
    private MaterialButton skipNextButton;
    private MaterialButton skipPreviousButton;
    private MaterialButton fastForwardButton;
    private MaterialButton rewindButton;
    private LinearLayout functionButtons;
    private MediaBrowserHelper mMediaBrowserHelper;
    private Set<Long> translatedArticleIds = new HashSet<>();
    private Snackbar translationSnackbar;
    private Snackbar summarySnackbar;
    private com.google.android.material.button.MaterialButton retrySummaryButton;
    private volatile int lastPlayReqId = -1;

    @Inject
    TtsPlayer ttsPlayer;

    @Inject
    TtsPlaylist ttsPlaylist;

    @Inject
    TtsExtractor ttsExtractor;

    @Inject
    SharedPreferencesRepository sharedPreferencesRepository;

    @Inject
    EntryRepository entryRepository;

    @Inject
    TranslationRepository translationRepository;
    @Inject
    PlaylistRepository playlistRepository;

    private boolean isLoadingFromNewIntent = false;
    private long[] currentPlaylistCache;
    private boolean isWaitingForExtraction = false;
    private long pendingPlaybackEntryId = -1;
    private int pendingPlaybackReqId = -1;
    private boolean aiJustCompleted = false;

    private void setPlaybackControlsEnabled(boolean enabled) {
        functionButtons.setAlpha(enabled ? 1.0f : 0.4f);
        skipPreviousButton.setEnabled(enabled);
        rewindButton.setEnabled(enabled);
        playPauseButton.setEnabled(enabled);
        fastForwardButton.setEnabled(enabled);
        skipNextButton.setEnabled(enabled);
    }
    
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);

        long newEntryId = intent.getLongExtra("entry_id", -1);
        String newEntryTitle = intent.getStringExtra("entry_title");
        boolean isFromSkipAction = intent.getBooleanExtra("from_skip", false);
        int reqId = intent.getIntExtra("play_req_id", -1); // -1 if this onNewIntent did NOT originate from loadArticleForPlayback

        logPlayReq(reqId, "onNewIntent:ENTER", newEntryId);

        isLoadingFromNewIntent = true;

        setIntent(intent);

        long[] newPlaylist = getPlaylistFromIntent(intent);

        if (!isFromSkipAction) {
            if (ttsPlayer != null && ttsPlayer.isSpeaking()) {
                ttsPlayer.stopTtsPlayback();
            }

            if (!isReadingMode && mMediaBrowserHelper != null) {
                mMediaBrowserHelper.getTransportControls().stop();
                mMediaBrowserHelper.onStop();
            }
        }

        if (webView != null) {
            webView.clearHistory();
            webView.loadUrl("about:blank");
        }

        isInitialLoad = true;
        summaryAutoShown = false;
        clearHistory = true;

        if (!isReadingMode && newPlaylist != null) {
            List<Long> list = new ArrayList<>();
            for (long id : newPlaylist) list.add(id);
            ttsPlaylist.setPlaylist(list, intent.getLongExtra("entry_id", -1));
        }

        lastPlayReqId = reqId;
        logPlayReq(reqId, "onNewIntent:BEFORE_loadEntryContent", newEntryId);
        loadEntryContent();
        logPlayReq(reqId, "onNewIntent:AFTER_loadEntryContent", newEntryId);

        if (!isReadingMode && !isFromSkipAction) {
            mMediaBrowserHelper = new MediaBrowserConnection(this);
            mMediaBrowserHelper.registerCallback(new MediaBrowserListener());
            mMediaBrowserHelper.onStart();
        }

        webView.postDelayed(() -> {
            isLoadingFromNewIntent = false;
        }, 1000);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                if (webView.canGoBack()) {
                    browserButton.setVisible(true);
                    webView.goBack();
                } else {
                    finish();
                }
                return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    private final MediaControllerCompat.Callback mediaControllerCallback =
            new MediaControllerCompat.Callback() {
                @Override
                public void onPlaybackStateChanged(@NonNull PlaybackStateCompat state) {
                    Log.e("UI_TRACE", "🎵 mediaControllerCallback.onPlaybackStateChanged fired: state=" + 
                        (state == null ? "null" : state.getState()));
                    super.onPlaybackStateChanged(state);
                    isPlaying = state.getState() == PlaybackStateCompat.STATE_PLAYING;
                    updatePlayPauseButtonIcon(isPlaying);
                    Log.d(TAG, "Playback state changed: " + state.getState());
                }

                @Override
                public void onSessionEvent(String event, Bundle extras) {
                    // Session events (next/previous article) are handled exclusively
                    // by MediaBrowserListener.onSessionEvent to prevent duplicate calls.
                    Log.e("UI_TRACE", "mediaControllerCallback.onSessionEvent — delegated to MediaBrowserListener | event=" + event);
                    super.onSessionEvent(event, extras);
                }
            };

    private void showTranslationLanguageDialog(Context context) {
        AlertDialog.Builder builder = new AlertDialog.Builder(context);
        builder.setTitle("Default Translation Language");

        CharSequence[] entries = getResources().getStringArray(R.array.defaultTranslationLanguage);
        CharSequence[] entryValues = getResources().getStringArray(R.array.defaultTranslationLanguage_values);

        builder.setItems(entries, (dialog, which) -> {
            makeSnackbar("Translating to " + entries[which]);
            String selectedValue = entryValues[which].toString();
            sharedPreferencesRepository.setDefaultTranslationLanguageReactive(selectedValue);

            // Invalidate immediately
            new Thread(() -> {
                entryRepository.invalidateAllTranslationsSync();
                ttsExtractor.processTranslationQueue();
            }).start();

            Snackbar.make(findViewById(R.id.webView_view),
                    "Language changed. Reprocessing...",
                    Snackbar.LENGTH_LONG).show();
            targetLanguage = selectedValue;
            handleOtherToolbarItems(R.id.translate);
            dialog.dismiss();
        });

        builder.show();
    }

    private void initializeTranslationObservers() {
        webViewViewModel.isTranslating().observe(this, isTranslating -> {
            if (isTranslating) {
                translationSnackbar = Snackbar.make(findViewById(R.id.webView_view), "Translating... please wait", Snackbar.LENGTH_INDEFINITE);

                translationSnackbar.setAction("Cancel", v -> {
                    webViewViewModel.cancelTranslation();
                });

                translationSnackbar.show();

                loading.setVisibility(View.VISIBLE);
                loading.setIndeterminate(true);

            } else {
                if (translationSnackbar != null && translationSnackbar.isShown()) {
                    translationSnackbar.dismiss();
                }

                loading.setIndeterminate(false);
                loading.setVisibility(View.GONE);
            }
        });

        webViewViewModel.getTranslationResult().observe(this, result -> {
            if (result == null) return;

            makeSnackbar("Translation successful!");
            isTranslatedView = true;
            sharedPreferencesRepository.setIsTranslatedView(currentId, true);
            if (!isSummaryView) {
                toggleTranslationButton.setVisible(true);
                toggleTranslationButton.setTitle("Show Original");
            }

            if (getSupportActionBar() != null) {
                getSupportActionBar().setTitle(result.finalTitle);
            }
            if (isTranslatedView && !isSummaryView) {
                loadHtmlIntoWebView(result.finalHtml, result.finalTitle);
            } else {
                Log.e("UI_GUARD", "🚫 Ignored translation result (user not in translated view)");
            }

            String targetLang = sharedPreferencesRepository.getDefaultTranslationLanguage();
            String plainTextContent = textUtil.extractHtmlContent(result.finalHtml, "--####--");
            String fullContentForTts = result.finalTitle + "--####--" + plainTextContent;

            if (!fullContentForTts.trim().isEmpty()) {
                Log.d(TAG, "Manual translation finished. Updating TTS with language: " + targetLang);

                if (ttsPlayer.isSpeaking()) {
                    ttsPlayer.stopTtsPlayback();
                }

                boolean extractSuccess = ttsPlayer.extract(currentId, feedId, fullContentForTts, targetLang);

                if (extractSuccess) {
                    ttsPlayer.setupTts();
                    Log.d(TAG, "TTS reinitialized with translated content in language: " + targetLang);
                }
            }
        });

        webViewViewModel.getTranslationError().observe(this, error -> {
            if (error != null && !error.isEmpty()) {
                new AlertDialog.Builder(this)
                        .setTitle("Translation Error")
                        .setMessage(error)
                        .setPositiveButton(android.R.string.ok, null)
                        .show();
            }
        });

        webViewViewModel.getSnackbarMessage().observe(this, message -> {
            if (message != null && !message.isEmpty()) {
                makeSnackbar(message);
                webViewViewModel.clearSnackbar();
            }
        });
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ttsExtractor.setCallback(WebViewActivity.this);
        ttsExtractor.prioritize();
        android.webkit.CookieManager cm = android.webkit.CookieManager.getInstance();

        String test = cm.getCookie("https://www.malaysiakini.com");

        Log.e("COOKIE_TEST", "Before load → " + test);

        webViewViewModel = new ViewModelProvider((androidx.lifecycle.ViewModelStoreOwner) this).get(WebViewViewModel.class);
        initializeTranslationObservers();
        initializeSummarizationObservers();

        isReadingMode = getIntent().getBooleanExtra("read", false);

        if (ttsPlayer.isPlaying() && isReadingMode) {
            ttsPlayer.stop();
        }

        initializeUI();

        targetLanguage = sharedPreferencesRepository.getDefaultTranslationLanguage();
        translationMethod = sharedPreferencesRepository.getTranslationMethod();
        compositeDisposable = new CompositeDisposable();
        textUtil = new TextUtil(sharedPreferencesRepository, translationRepository);

        long[] currentPlaylist = getPlaylistFromIntent(getIntent());

        initializeToolbarListeners();
        initializeWebViewSettings();

        if (isReadingMode) {
            switchReadMode(currentPlaylist);
        } else {
            switchPlayMode(currentPlaylist);
        }

        // Handle LOGIN mode launched from session-expired banner
        String activityMode = getIntent().getStringExtra("mode");
        if ("LOGIN".equals(activityMode)) {
            long loginFeedId = getIntent().getLongExtra("feed_id", -1);
            String loginUrl = getIntent().getStringExtra("login_url");
            setupLoginMode(loginFeedId, loginUrl != null ? loginUrl : "about:blank");
            return; // don't call loadEntryContent in login mode
        }
        
        loadEntryContent();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int keyCode = event.getKeyCode();

        if (event.getAction() == KeyEvent.ACTION_DOWN &&
                (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                        keyCode == KeyEvent.KEYCODE_MEDIA_PLAY ||
                        keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE ||
                        keyCode == KeyEvent.KEYCODE_MEDIA_NEXT ||
                        keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS)) {

            MediaSessionCompat mediaSession = TtsService.getMediaSession();
            if (mediaSession != null && mediaSession.isActive()) {
                MediaControllerCompat controller = mediaSession.getController();
                controller.dispatchMediaButtonEvent(event);
                return true;
            }
        }

        return super.dispatchKeyEvent(event);
    }

    private void initializeUI() {
        binding = ActivityWebviewBinding.inflate(getLayoutInflater());
        Log.e("SCREEN_DEBUG", "🔥🔥🔥 WEBVIEW ACTIVITY IS OPENED");
        setContentView(binding.getRoot());

        webView = binding.webview;
        loading = binding.loading;
        functionButtons = binding.functionButtons;
        functionButtonsReadingMode = binding.functionButtonsReading;

        playPauseButton = binding.playPauseButton;
        skipNextButton = binding.skipNextButton;
        retrySummaryButton = binding.retrySummaryButton;
        skipPreviousButton = binding.skipPreviousButton;
        fastForwardButton = binding.fastForwardButton;
        rewindButton = binding.rewindButton;

        toolbar = binding.toolbar;
        browserButton = toolbar.getMenu().findItem(R.id.openInBrowser);
        offlineButton = toolbar.getMenu().findItem(R.id.exitBrowser);
        reloadButton = toolbar.getMenu().findItem(R.id.reload);
        bookmarkButton = toolbar.getMenu().findItem(R.id.bookmark);
        translationButton = toolbar.getMenu().findItem(R.id.translate);
        toggleTranslationButton = toolbar.getMenu().findItem(R.id.toggleTranslation);
        highlightTextButton = toolbar.getMenu().findItem(R.id.highlightText);
        backgroundMusicButton = toolbar.getMenu().findItem(R.id.toggleBackgroundMusic);
        switchReadModeButton = toolbar.getMenu().findItem(R.id.switchReadMode);
        switchPlayModeButton = toolbar.getMenu().findItem(R.id.switchPlayMode);
        summarizeButton = toolbar.getMenu().findItem(R.id.summarize);

        toggleTranslationButton.setVisible(false);

        highlightTextButton.setTitle(sharedPreferencesRepository.getHighlightText()
                ? R.string.highlight_text_turn_off : R.string.highlight_text_turn_on);
        backgroundMusicButton.setTitle(sharedPreferencesRepository.getBackgroundMusic()
                ? R.string.background_music_turn_off : R.string.background_music_turn_on);
    }

    private void loadHtmlIntoWebView(String html) {
        EntryInfo entryInfo = webViewViewModel.getEntryInfoWithEffectiveFlags(currentId);

        String titleToDisplay;

        if (entryInfo != null) {
            titleToDisplay = entryInfo.getEntryTitle();
        } else {
            titleToDisplay = "Title not available";
        }

        loadHtmlIntoWebView(html, titleToDisplay);
    }

    private void updateToggleTranslationVisibility() {
        EntryInfo entryInfo = webViewViewModel.getEntryInfoWithEffectiveFlags(currentId);
        if (entryInfo == null || isSummaryView) {
            toggleTranslationButton.setVisible(false);
            return;
        }

        String currentLang = sharedPreferencesRepository.getDefaultTranslationLanguage();

        boolean translationExists =
                entryInfo.getTranslated() != null &&
                        !entryInfo.getTranslated().trim().isEmpty() &&
                        entryInfo.getTargetTranslationLanguage() != null &&
                        entryInfo.getTargetTranslationLanguage().equals(currentLang);

        toggleTranslationButton.setVisible(translationExists);

        if (translationExists) {
            toggleTranslationButton.setTitle(isTranslatedView ? "Show Original" : "Show Translation");
        }
    }

    private void initializePlaybackModes() {
        Log.w(TAG, "initializePlaybackModes() called - this should not happen!");
    }

    private void loadEntryContent() {
        int reqId = lastPlayReqId; // captured from onNewIntent, or -1 if not part of a play request chain
        if (isSummaryView) {
            isTranslatedView = false;
        }
        String htmlToLoad = "";
        String titleToDisplay = "";
        String contentForTts = "";
        String langForTts = "en"; // safe default
        boolean inBrowserMode = false;
        long entryId = getIntent().getLongExtra("entry_id", -1);
        if (entryId == -1) { makeSnackbar("Error: No article ID provided."); finish(); return; }

        logPlayReq(reqId, "loadEntryContent:ENTER (before currentId mutation)", entryId);

        currentId = entryId;
        sharedPreferencesRepository.setCurrentReadingEntryId(currentId);

        logPlayReq(reqId, "loadEntryContent:AFTER_currentId_SET", entryId);
        // Only resync from the playlist's own index lookup if our cached index is stale
        // or doesn't actually point at the entry we're about to load. This avoids
        // clobbering a value that handleNextArticle()/handlePreviousArticle() just set
        // correctly via the authoritative ttsPlaylist.getCurrentIndex().
        if (currentPlaylistIndex < 0 || ttsPlaylist.get(currentPlaylistIndex) != currentId) {
            currentPlaylistIndex = ttsPlaylist.indexOf(currentId);
        }

        EntryInfo entryInfo = webViewViewModel.getEntryInfoWithEffectiveFlags(currentId);
        if (entryInfo == null) { makeSnackbar("Error: Could not load article data."); finish(); return; }
        String rawContent = entryInfo.getContent();
        boolean contentMissing = rawContent == null || rawContent.trim().isEmpty();
        boolean contentFailed = "FAILED".equals(rawContent);

        if (contentFailed) {
            // FAILED = permanent failure → open browser
            Log.e("SAFE_GUARD", "⚠️ Extraction FAILED → opening browser");
            currentId = entryId;
            currentLink = entryInfo.getEntryLink();
            feedId = entryInfo.getFeedId();
            bookmark = entryInfo.getBookmark() != null ? entryInfo.getBookmark() : "N";
            content = null;
            webView.loadUrl(entryInfo.getEntryLink());
            browserButton.setVisible(false);
            offlineButton.setVisible(false);
            return;
        }

        if (contentMissing) {
            isWaitingForExtraction = true;
            currentId = entryId;
            currentLink = entryInfo.getEntryLink();
            feedId = entryInfo.getFeedId();
            bookmark = entryInfo.getBookmark() != null ? entryInfo.getBookmark() : "N";

            // Show article in browser immediately — no empty screen
            webView.loadUrl(entryInfo.getEntryLink());

            // Show loading bar on top of the browser while extraction runs
            loading.bringToFront();
            loading.setVisibility(View.VISIBLE);
            loading.setIndeterminate(true);
            setPlaybackControlsEnabled(false);

            if (getSupportActionBar() != null) {
                getSupportActionBar().setTitle(entryInfo.getEntryTitle());
            }

            // Register callback — fires when extraction finishes, then reloads with extracted content
            ttsExtractor.setCallback(WebViewActivity.this);
            ttsExtractor.prioritizeEntry(entryId);
            return;
        }

        currentLink = entryInfo.getEntryLink();
        feedId = entryInfo.getFeedId();
        bookmark = entryInfo.getBookmark();
        final long idToMark = currentId;
        io.reactivex.rxjava3.schedulers.Schedulers.io().scheduleDirect(() ->
                entryRepository.updateDate(new java.util.Date(), idToMark)
        );

        if (!isReadingMode) {
            ttsPlaylist.updatePlayingId(currentId);
        }

        String originalHtml = entryRepository.getOriginalHtmlById(currentId);
        if ((originalHtml == null || originalHtml.trim().isEmpty())
                && (entryInfo.getContent() == null || entryInfo.getContent().trim().isEmpty())) {

            webView.loadUrl(currentLink);

            if (getSupportActionBar() != null) {
                getSupportActionBar().setTitle(entryInfo.getEntryTitle());
            }

            browserButton.setVisible(false);
            offlineButton.setVisible(false);
            toggleTranslationButton.setVisible(false);
            summarizeButton.setVisible(false);
            translationButton.setVisible(false);

            return;
        }

        boolean autoTranslateOn = sharedPreferencesRepository.getAutoTranslate();
        String currentLang = sharedPreferencesRepository.getDefaultTranslationLanguage();

        boolean langAlreadyMatches = false;
        if (entryInfo.getFeedLanguage() != null && !entryInfo.getFeedLanguage().trim().isEmpty()
                && !entryInfo.getFeedLanguage().equalsIgnoreCase("und")
                && currentLang != null) {
            String feedLangBase = entryInfo.getFeedLanguage().contains("-")
                    ? entryInfo.getFeedLanguage().split("-")[0].toLowerCase()
                    : entryInfo.getFeedLanguage().toLowerCase();
            String targetLangBase = currentLang.contains("-")
                    ? currentLang.split("-")[0].toLowerCase()
                    : currentLang.toLowerCase();
            langAlreadyMatches = feedLangBase.equals(targetLangBase);
        }

        EntryInfo freshCheck = webViewViewModel.getEntryInfoWithEffectiveFlags(currentId);
        if (freshCheck != null) entryInfo = freshCheck;
        boolean translationExists =
                entryInfo.getTranslated() != null &&
                        !entryInfo.getTranslated().trim().isEmpty();
        boolean langMatches =
                entryInfo.getTargetTranslationLanguage() != null &&
                        entryInfo.getTargetTranslationLanguage().equals(currentLang);
        boolean summaryExists = entryInfo.getSummary() != null && !entryInfo.getSummary().trim().isEmpty();

        if (isInitialLoad) {

            if (sharedPreferencesRepository.isSummarizationEnabled() && summaryExists) {
                isSummaryView = true;   // ✅ show summary first
                isTranslatedView = false;
            } else {
                isSummaryView = false;
                if (translationExists) {
                    isTranslatedView = true;
                } else {
                    isTranslatedView = false;
                }
            }

            isInitialLoad = false;
        }

        sharedPreferencesRepository.setIsTranslatedView(currentId, isTranslatedView);

        String summaryText = entryInfo.getSummary();
        if (isSummaryView && (summaryText == null || summaryText.trim().isEmpty())) {
            isSummaryView = false; // summary not actually ready yet
        }
        if (isSummaryView) {

            String translatedTitle = entryInfo.getTranslatedTitle();

            String baseTitle = (translatedTitle != null && !translatedTitle.isEmpty())
                    ? translatedTitle
                    : entryInfo.getEntryTitle();

            titleToDisplay = getString(R.string.summary_prefix) + ": " + baseTitle;
            applyLocalizedSummaryTitle();

            // Check if summary failed — show retry button instead of error text
            boolean summaryFailed = summaryText != null && summaryText.startsWith("Error:");
            if (summaryFailed) {
                retrySummaryButton.setVisibility(View.VISIBLE);
                retrySummaryButton.setOnClickListener(v -> {
                    retrySummaryButton.setVisibility(View.GONE);
                    new Thread(() -> {
                        entryRepository.updateSummary("", currentId);
                        entryRepository.markAsAiSummarized(currentId, false);
                        runOnUiThread(() -> ttsExtractor.runAiPipelineNow());
                    }).start();
                    Toast.makeText(this, "Retrying summary...", Toast.LENGTH_SHORT).show();
                });
                htmlToLoad = "<p style='color:gray;text-align:center;margin-top:40px;'>"
                        + "Summary not available. Tap Retry below.</p>";
            } else {
                retrySummaryButton.setVisibility(View.GONE);
                String[] paragraphs = summaryText.split("\\\\n\\\\n|\n\n");
                StringBuilder htmlSummary = new StringBuilder();
                for (String p : paragraphs) {
                    String cleaned = p.trim().replace("\n", " ");
                    if (!cleaned.isEmpty()) htmlSummary.append("<p>").append(cleaned).append("</p>");
                }
                htmlToLoad = htmlSummary.toString();
                Log.e("HTML_DEBUG", "===== SUMMARY HTML =====");
                Log.e("HTML_DEBUG", htmlSummary.toString());
            }
            String processedSummary = summaryText != null
                    ? summaryText.replace("\n\n", " --####-- ").replace("\n", " ") : "";
            contentForTts = baseTitle + " --####-- " + processedSummary;

            // Summary is always generated in the target language regardless of translate toggle
            langForTts = sharedPreferencesRepository.getDefaultTranslationLanguage() != null
                    && !sharedPreferencesRepository.getDefaultTranslationLanguage().isEmpty()
                    ? sharedPreferencesRepository.getDefaultTranslationLanguage()
                    : entryInfo.getFeedLanguage();

            Log.e("FEED_AI_AUDIT", "WEBVIEW BLOCK1 entryId=" + currentId
                    + " effectiveSummarize=" + entryInfo.isEffectiveSummarizeEnabled()
                    + " effectiveTranslate=" + entryInfo.isEffectiveTranslateEnabled()
                    + " isAiSummarized=" + entryInfo.isAiSummarized());
            boolean needsSummarize = entryInfo.isEffectiveSummarizeEnabled() && !entryInfo.isAiSummarized();
            boolean needsClean = sharedPreferencesRepository.isAiCleaningEnabled() && !entryInfo.isAiCleaned();
            boolean needsTranslate = entryInfo.isEffectiveTranslateEnabled() && entryInfo.getTranslated() == null && !langAlreadyMatches;
            if (needsSummarize || needsClean || needsTranslate) {
                loading.setVisibility(View.GONE); // no loading bar — use snackbar instead
                String msg = needsSummarize ? "Generating summary..." : needsClean ? "Cleaning article..." : "Translating...";
                showAiSnackbar(msg);
                ttsExtractor.setCallback(WebViewActivity.this);
                ttsExtractor.processCurrentAndNext(currentId);
            } else {
                dismissAiSnackbar();
                loading.setIndeterminate(false);
                loading.setVisibility(View.GONE);
                // toggleTranslationButton must never appear on the summary page.
                // updateToggleTranslationVisibility() at the end of loadEntryContent() hides it correctly.
                toggleTranslationButton.setVisible(false);
            }

            summarizeButton.setTitle("Show Full Article");
            browserButton.setVisible(false);
        } else {
            if (isTranslatedView && translationExists && langMatches) {
                Log.e("FINAL_CHECK", entryInfo.getTranslated());
                Log.e("DEBUG_TRANSLATION_RAW", "===== TRANSLATED RAW =====");
                Log.e("DEBUG_TRANSLATION_RAW", entryInfo.getTranslated());

                Log.e("DEBUG_CLEAN_HTML", "===== CLEAN HTML =====");
                Log.e("DEBUG_CLEAN_HTML", entryInfo.getHtml());

                Log.e("DEBUG_ORIGINAL_HTML", "===== ORIGINAL HTML =====");
                Log.e("DEBUG_ORIGINAL_HTML", originalHtml);

                String translatedText = entryInfo.getTranslated();

                if (translatedText != null && !translatedText.isEmpty()) {
                    htmlToLoad = translatedText;
                    titleToDisplay = entryInfo.getTranslatedTitle();
                } else {
                    // 🔥 HARD FALLBACK → NEVER MIX
                    isTranslatedView = false;

                    htmlToLoad = entryInfo.getHtml() != null
                            ? entryInfo.getHtml()
                            : originalHtml;

                    titleToDisplay = entryInfo.getEntryTitle();
                }

                if (translatedText != null && !translatedText.isEmpty()) {
                    langForTts = sharedPreferencesRepository.getDefaultTranslationLanguage();
                } else {
                    htmlToLoad = "<p>No translated content available</p>";
                }

                contentForTts = titleToDisplay + " --####-- " + extractParagraphsForTts(translatedText);
            } else {
                // 🔥 PRIORITY 1: CLEANED HTML
                if (entryInfo.isAiCleaned() && entryInfo.getHtml() != null && !entryInfo.getHtml().trim().isEmpty()) {
                    htmlToLoad = entryInfo.getHtml();
                }

                // 🔥 PRIORITY 2: ORIGINAL HTML
                else if (originalHtml != null && !originalHtml.trim().isEmpty()) {
                    htmlToLoad = originalHtml;
                }

                // 🔥 LAST FALLBACK
                else {
                    htmlToLoad = "<p>" + entryInfo.getContent() + "</p>";
                }

                Log.e("HTML_DEBUG", "===== ORIGINAL HTML =====");
                Log.e("HTML_DEBUG", htmlToLoad);
                titleToDisplay = entryInfo.getEntryTitle();
                String ttsSource = (entryInfo.isAiCleaned() && entryInfo.getHtml() != null
                        && !entryInfo.getHtml().trim().isEmpty())
                        ? textUtil.extractHtmlContent(entryInfo.getHtml(), " --####-- ")
                        : entryInfo.getContent();
                contentForTts = entryInfo.getEntryTitle() + " --####-- " + ttsSource;
                langForTts = entryInfo.getFeedLanguage();
            }
            summarizeButton.setTitle("Show Summary");
// Show browser button only if in reader mode; show offline button if in browser mode
            inBrowserMode = sharedPreferencesRepository.getWebViewMode(currentId);
            browserButton.setVisible(!inBrowserMode);
            offlineButton.setVisible(inBrowserMode);
        }
        Log.e("FEED_AI_AUDIT", "WEBVIEW BLOCK2 entryId=" + currentId
                + " effectiveSummarize=" + entryInfo.isEffectiveSummarizeEnabled()
                + " effectiveTranslate=" + entryInfo.isEffectiveTranslateEnabled()
                + " isAiSummarized=" + entryInfo.isAiSummarized());
        boolean needsSummarize2 = entryInfo.isEffectiveSummarizeEnabled() && !entryInfo.isAiSummarized();
        boolean needsClean2 = sharedPreferencesRepository.isAiCleaningEnabled() && !entryInfo.isAiCleaned();
        boolean needsTranslate2 = entryInfo.isEffectiveTranslateEnabled() && entryInfo.getTranslated() == null && !langAlreadyMatches;
        if (needsSummarize2 || needsClean2 || needsTranslate2) {
            loading.setVisibility(View.GONE);
            String msg2 = needsSummarize2 ? "Generating summary..." : needsClean2 ? "Cleaning article..." : "Translating...";
            showAiSnackbar(msg2);
            ttsExtractor.setCallback(WebViewActivity.this);
            ttsExtractor.processCurrentAndNext(currentId);
        } else {
            dismissAiSnackbar();
        }


        if (isSummaryView) {
            Log.e("DEBUG_SOURCE", "👉 SHOWING: SUMMARY");
        }
        else if (isTranslatedView && translationExists) {
            Log.e("DEBUG_SOURCE", "👉 SHOWING: TRANSLATED");

            if (entryInfo.isAiCleaned()) {
                Log.e("DEBUG_SOURCE", "⚠️ EXPECTED: TRANSLATED FROM CLEANED");
            } else {
                Log.e("DEBUG_SOURCE", "⚠️ EXPECTED: TRANSLATED FROM ORIGINAL");
            }
        }
        else {
            if (entryInfo.isAiCleaned() && entryInfo.getHtml() != null) {
                Log.e("DEBUG_SOURCE", "👉 SHOWING: CLEANED HTML");
            } else if (originalHtml != null) {
                Log.e("DEBUG_SOURCE", "👉 SHOWING: ORIGINAL HTML");
            } else {
                Log.e("DEBUG_SOURCE", "👉 SHOWING: FALLBACK CONTENT");
            }
        }

        if (inBrowserMode) {
            webView.loadUrl(currentLink);
        } else {
            loadHtmlIntoWebView(htmlToLoad, titleToDisplay);
        }

        if (getSupportActionBar() != null) {
            getSupportActionBar().setTitle(titleToDisplay);
        }

        boolean summaryReady = entryInfo.getSummary() != null && !entryInfo.getSummary().trim().isEmpty();
        // Only show "Show Summary" when summary actually exists in DB
        summarizeButton.setVisible(sharedPreferencesRepository.isSummarizationEnabled() && summaryReady);

        translationButton.setVisible(!autoTranslateOn && !isSummaryView);

        updateToggleTranslationVisibility();

        if (bookmark == null || bookmark.equals("N")) {
            bookmarkButton.setIcon(ContextCompat.getDrawable(this, R.drawable.ic_bookmark_outline));
        } else {
            bookmarkButton.setIcon(ContextCompat.getDrawable(this, R.drawable.ic_bookmark_filled));
        }

        if (contentForTts != null && !contentForTts.trim().isEmpty()) {
            sharedPreferencesRepository.setCurrentTtsContent(contentForTts);
        } else {
            Log.e("SAFE_GUARD", "❌ Skip TTS: no content");
        }
        sharedPreferencesRepository.setCurrentTtsLang(langForTts);

        sharedPreferencesRepository.setCurrentReadingEntryId(currentId);
        if (!isSummaryView) {
            syncLoadingWithTts();
        }

        if (!isReadingMode) {
            functionButtons.setVisibility(View.VISIBLE);
            setPlaybackControlsEnabled(!isWaitingForExtraction);
            //functionButtons.setAlpha(1.0f);
        }
    }

    private void initializeSummarizationObservers() {
        webViewViewModel.isSummarizing().observe(this, isSummarizing -> {
            if (isSummarizing) {
                summarySnackbar = Snackbar.make(findViewById(R.id.webView_view), "Generating summary...", Snackbar.LENGTH_INDEFINITE);

                summarySnackbar.setAction(R.string.cancel, v -> {
                    webViewViewModel.cancelSummarization();
                });

                summarySnackbar.show();

                loading.setVisibility(View.VISIBLE);
                loading.setIndeterminate(true);

            } else {
                if (summarySnackbar != null && summarySnackbar.isShown()) {
                    summarySnackbar.dismiss();
                }

                loading.setIndeterminate(false);
                loading.setVisibility(View.GONE);
            }
        });

        webViewViewModel.getSummaryResult().observe(this, summary -> {
            if (summary != null && !summary.isEmpty()) {
                if (!isSummaryView) {
                    originalHtmlForSummary = entryRepository.getOriginalHtmlById(currentId);
                }

                EntryInfo originalEntryInfo = webViewViewModel.getEntryInfoById(currentId);

                boolean autoTranslateOn = sharedPreferencesRepository.getAutoTranslate();

                String[] paragraphs = summary.split("\\n\\n");
                StringBuilder htmlSummary = new StringBuilder();
                for (String p : paragraphs) {
                    if (!p.trim().isEmpty()) {
                        htmlSummary.append("<p>").append(p).append("</p>");
                    }
                }

                isSummaryView = true;
                loadEntryContent();
                summarizeButton.setTitle("Show Full Article");
                toggleTranslationButton.setVisible(false);
                browserButton.setVisible(false);
            }
        });
    }

    private boolean handleSummarizeClick() {
        if (isSummaryView) {
            isSummaryView = false;

            isTranslatedView = false;
            sharedPreferencesRepository.setIsTranslatedView(currentId, false);

            loadEntryContent();
            if (!isReadingMode && mMediaBrowserHelper != null && mMediaBrowserHelper.getTransportControls() != null) {
                mMediaBrowserHelper.getTransportControls().sendCustomAction("contentChangedSummary", null);
            }
        } else {
            EntryInfo info = webViewViewModel.getEntryInfoById(currentId);
            if (info != null && info.getSummary() != null && !info.getSummary().trim().isEmpty()) {
                isSummaryView = true;
                loadEntryContent();
                if (!isReadingMode && mMediaBrowserHelper != null && mMediaBrowserHelper.getTransportControls() != null) {
                    mMediaBrowserHelper.getTransportControls().sendCustomAction("contentChangedSummary", null);
                }
            } else {
                String targetLang = sharedPreferencesRepository.getAutoTranslate()
                        ? sharedPreferencesRepository.getDefaultTranslationLanguage()
                        : null;
                webViewViewModel.summarizeArticle(currentId, targetLang);
            }
        }
        return true;
    }

    private void updateToggleStateAndWebView(String originalHtml, String translatedHtml) {
        boolean hasOriginal = originalHtml != null && !originalHtml.trim().isEmpty();
        boolean hasTranslated = translatedHtml != null && !translatedHtml.trim().isEmpty();

        toggleTranslationButton.setVisible(!isSummaryView && hasOriginal && hasTranslated);
        toggleTranslationButton.setTitle(isTranslatedView ? "Show Original" : "Show Translation");

        String htmlToLoad = isTranslatedView ? translatedHtml : originalHtml;

        String titleToDisplay = (getSupportActionBar() != null && getSupportActionBar().getTitle() != null)
                ? getSupportActionBar().getTitle().toString()
                : "";

        if (htmlToLoad != null && !htmlToLoad.trim().isEmpty()) {
            loadHtmlIntoWebView(htmlToLoad, titleToDisplay);
        } else {
            Log.w(TAG, "Skipped loading empty html in updateToggleStateAndWebView()");
        }
    }

    private void observeAutoTranslation() {
        // Remove any previous observer before registering a new one.
        // This prevents accumulation when navigating between articles.
        if (autoTranslationObserver != null && checkAutoTranslated != null) {
            autoTranslationObserver.removeObserver(checkAutoTranslated);
        }

        autoTranslationObserver = webViewViewModel.getEntryEntityById(currentId);
        checkAutoTranslated = entry -> {
            if (entry != null && entry.getTranslated() != null) {

                String originalHtmlFromDb = entryRepository.getOriginalHtmlById(currentId);
                if (originalHtmlFromDb != null) {
                    webViewViewModel.updateOriginalHtml(originalHtmlFromDb, currentId);
                    Log.d(TAG, "Original HTML restored from DB.");
                }

                String translatedHtmlFromDb = entry.getTranslated();
                if (translatedHtmlFromDb != null && isTranslatedView && !isSummaryView) {
                    webViewViewModel.updateHtml(translatedHtmlFromDb, currentId);
                } else {
                    Log.e("UI_GUARD", "🚫 Skipped updateHtml (not in translated view)");
                }

                toggleTranslationButton.setTitle(isTranslatedView ? "Show Original" : "Show Translation");

                Log.d(TAG, "AutoTranslation - Final Original:\n" + webViewViewModel.getOriginalHtmlById(currentId));
                Log.d(TAG, "AutoTranslation - Final Translated:\n" + webViewViewModel.getHtmlById(currentId));

                webViewViewModel.triggerEntryRefresh(currentId);

                // Remove self after first valid delivery — one-shot observer
                if (autoTranslationObserver != null) {
                    autoTranslationObserver.removeObserver(checkAutoTranslated);
                }
            }
        };
        // Use lifecycle-aware observe instead of observeForever.
        // The activity's lifecycle owner automatically removes this observer on onDestroy,
        // providing a safety net even if removeObserver above is not reached.
        autoTranslationObserver.observe(this, checkAutoTranslated);
    }

    private void loadHtmlIntoWebView(String html, String title) {
        Document doc = Jsoup.parse(html);
        doc.head().append(webViewViewModel.getStyle());

        EntryInfo entryInfo = webViewViewModel.getEntryInfoById(currentId);

        Log.e("FINAL_RENDER", "TITLE = " + title);
        Log.e("FINAL_RENDER", "isTranslatedView = " + isTranslatedView);
        Log.e("FINAL_RENDER", "HTML snippet = " + html.substring(0, Math.min(100, html.length())));
        if (entryInfo != null && !doc.html().contains("class=\"entry-header\"")) {
            doc.selectFirst("body").prepend(
                    webViewViewModel.getHtml(
                            title,
                            entryInfo.getFeedTitle(),
                            entryInfo.getEntryPublishedDate(),
                            entryInfo.getFeedImageUrl()
                    )
            );
        }

        webView.loadDataWithBaseURL(currentLink, doc.html(), "text/html", "UTF-8", null);

        webView.postDelayed(() -> {
            int scrollX = sharedPreferencesRepository.getScrollX(currentId);
            int scrollY = sharedPreferencesRepository.getScrollY(currentId);
            webView.scrollTo(scrollX, scrollY);
        }, 300);

        syncLoadingWithTts();
    }

    private boolean handleOtherToolbarItems(int itemId) {
        switch (itemId) {

            case R.id.summarize:
                return handleSummarizeClick();

            case R.id.translate:
                webViewViewModel.translateArticle(currentId);
                return true;

            case R.id.zoomIn:
                adjustTextZoom(true);
                return true;

            case R.id.zoomOut:
                adjustTextZoom(false);
                return true;

            case R.id.bookmark:
                toggleBookmark();
                return true;

            case R.id.share:
                shareCurrentLink();
                return true;

            case R.id.openInBrowser:
                if (sharedPreferencesRepository.getWebViewMode(currentId)) {
                    Log.e("MODE_DEBUG", "Already in browser mode → ignore click");
                    return true;
                }
                browserButton.setVisible(false);
                offlineButton.setVisible(true);
                sharedPreferencesRepository.setWebViewMode(currentId, true);
                webView.stopLoading();
                webView.loadUrl(currentLink);
                hideFakeLoading();
                return true;

            case R.id.exitBrowser:
                if (!sharedPreferencesRepository.getWebViewMode(currentId)) {
                    Log.e("MODE_DEBUG", "Already in offline mode → ignore click");
                    return true;
                }
                sharedPreferencesRepository.setWebViewMode(currentId, false);
                loadEntryContent();
                offlineButton.setVisible(false);
                browserButton.setVisible(true);
                hideFakeLoading();
                return true;

            case R.id.reload:
                ReloadDialog dialog = new ReloadDialog(this, feedId, R.string.reload_confirmation, R.string.reload_message);
                dialog.show(getSupportFragmentManager(), ReloadDialog.TAG);
                return true;

            case R.id.toggleBackgroundMusic:
                toggleBackgroundMusic();
                return true;

            case R.id.openTtsSetting:
                startActivity(new Intent("com.android.settings.TTS_SETTINGS"));
                return true;

            case R.id.toggleTranslation:
                isTranslatedView = !isTranslatedView;
                sharedPreferencesRepository.setIsTranslatedView(currentId, isTranslatedView);
                // Stop TTS and save current sentence index before switching
                if (!isReadingMode && ttsPlayer != null) {
                    ttsPlayer.stopTtsPlayback();
                    int currentSentence = ttsPlayer.getCurrentSentenceIndex();
                    sharedPreferencesRepository.setCurrentTtsSentencePosition(currentSentence);
                }
                loadEntryContent();
                if (!isReadingMode && mMediaBrowserHelper != null && mMediaBrowserHelper.getTransportControls() != null) {
                    mMediaBrowserHelper.getTransportControls().sendCustomAction("contentChangedTranslation", null);
                }
                return true;

            default:
                return false;
        }
    }

    private String rebuildHtml(EntryInfo entryInfo) {
        String html = webViewViewModel.getHtmlById(entryInfo.getEntryId());

        Document doc = Jsoup.parse(html);
        doc.head().append(webViewViewModel.getStyle());

        Objects.requireNonNull(doc.selectFirst("body")).prepend(
                webViewViewModel.getHtml(
                        entryInfo.getEntryTitle(),
                        entryInfo.getFeedTitle(),
                        entryInfo.getEntryPublishedDate(),
                        entryInfo.getFeedImageUrl()
                )
        );

        return doc.html();
    }

    private void adjustTextZoom(boolean zoomIn) {
        int currentZoom = webView.getSettings().getTextZoom();
        int newZoom = zoomIn ? currentZoom + 10 : currentZoom - 10;
        webView.getSettings().setTextZoom(newZoom);
        sharedPreferencesRepository.setTextZoom(newZoom);
    }

    private void toggleBookmark() {
        if (bookmark == null || bookmark.equals("N")) {
            bookmarkButton.setIcon(R.drawable.ic_bookmark_filled);
            webViewViewModel.updateBookmark("Y", currentId);
            bookmark = "Y";
            makeSnackbar("Bookmark Complete");
        } else {
            bookmarkButton.setIcon(R.drawable.ic_bookmark_outline);
            webViewViewModel.updateBookmark("N", currentId);
            bookmark = "N";
            makeSnackbar("Bookmark Removed");
        }
    }

    private void shareCurrentLink() {
        Intent sendIntent = new Intent();
        sendIntent.setAction(Intent.ACTION_SEND);
        sendIntent.putExtra(Intent.EXTRA_TEXT, currentLink);
        sendIntent.setType("text/plain");

        Intent shareIntent = Intent.createChooser(sendIntent, null);
        startActivity(shareIntent);
    }

    private void toggleBackgroundMusic() {
        boolean backgroundMusic = sharedPreferencesRepository.getBackgroundMusic();
        sharedPreferencesRepository.setBackgroundMusic(!backgroundMusic);
        if (backgroundMusic) {
            ttsPlayer.stopMediaPlayer();
            backgroundMusicButton.setTitle(R.string.background_music_turn_on);
            makeSnackbar("Background music is turned off");
        } else {
            ttsPlayer.setupMediaPlayer(false);
            backgroundMusicButton.setTitle(R.string.background_music_turn_off);
            makeSnackbar("Background music is turned on");
        }
    }

    private void initializeToolbarListeners() {
        toolbar.setNavigationOnClickListener(view -> onBackPressed());

        toolbar.setOnMenuItemClickListener(item -> {
            int itemId = item.getItemId();
            if (itemId == R.id.translate) {
                View translateView = toolbar.findViewById(itemId);
                if (translateView != null) {
                    translateView.setOnLongClickListener(v -> {
                        showTranslationLanguageDialog(translateView.getContext());
                        return true;
                    });
                }
            }

            if (itemId == R.id.switchPlayMode) {
                isReadingMode = false;
                functionButtonsReadingMode.setVisibility(View.INVISIBLE);
                switchPlayModeButton.setVisible(false);
                ttsExtractor.setCallback((WebViewListener) null);
                
                // Get current playlist from cache or Intent
                long[] playlist = currentPlaylistCache;
                if (playlist == null) {
                    playlist = getIntent().getLongArrayExtra("playlist_ids");
                }
                
                switchPlayMode(playlist);
                mMediaBrowserHelper.onStart();
                functionButtons.setVisibility(View.VISIBLE);
                functionButtons.setAlpha(1.0f);
                return true;

            } else if (itemId == R.id.switchReadMode) {
                isReadingMode = true;
                functionButtons.setVisibility(View.INVISIBLE);
                switchReadModeButton.setVisible(false);
                ttsPlayer.setWebViewCallback(null);
                mMediaBrowserHelper.getTransportControls().stop();
                mMediaBrowserHelper.onStop();
                webView.clearMatches();

                long[] playlist = currentPlaylistCache;
                if (playlist == null) {
                    playlist = getIntent().getLongArrayExtra("playlist_ids");
                }
                
                switchReadMode(playlist);
                return true;

            } else if (itemId == R.id.highlightText) {
                boolean isHighlight = sharedPreferencesRepository.getHighlightText();
                sharedPreferencesRepository.setHighlightText(!isHighlight);
                if (isHighlight) {
                    webView.clearMatches();
                    highlightTextButton.setTitle(R.string.highlight_text_turn_on);
                    Snackbar.make(findViewById(R.id.webView_view), "Highlight is turned off", Snackbar.LENGTH_SHORT).show();
                } else {
                    highlightTextButton.setTitle(R.string.highlight_text_turn_off);
                    Snackbar.make(findViewById(R.id.webView_view), "Highlight is turned on", Snackbar.LENGTH_SHORT).show();
                }
                return true;
            }

            return handleOtherToolbarItems(itemId);
        });
    }

    private void initializeWebViewSettings() {
        webView.getSettings().setJavaScriptEnabled(true);
        webView.getSettings().setDomStorageEnabled(true);
        // Enable pinch-to-zoom
        webView.getSettings().setSupportZoom(true);
        webView.getSettings().setBuiltInZoomControls(true);

        int textZoom = sharedPreferencesRepository.getTextZoom();
        if (textZoom != 0) {
            webView.getSettings().setTextZoom(textZoom);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            boolean isNight = sharedPreferencesRepository.getNight();
            webView.getSettings().setForceDark(isNight
                    ? WebSettings.FORCE_DARK_ON
                    : WebSettings.FORCE_DARK_OFF);
        }

        android.webkit.CookieManager cookieManager = android.webkit.CookieManager.getInstance();
        cookieManager.setAcceptCookie(true);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            cookieManager.setAcceptThirdPartyCookies(webView, true);
        }

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                super.onProgressChanged(view, newProgress);

                int ttsProgress = ttsPlayer.getCurrentExtractProgress();

                int combinedProgress = Math.min(newProgress, ttsProgress);

                loading.bringToFront();
                loading.setVisibility(View.VISIBLE);
                loading.setProgress(combinedProgress);
                if (combinedProgress >= 95 && (!ttsPlayer.isPreparing() || ttsPlayer.ttsIsNull())) {
                    loading.setVisibility(View.GONE);
                }
            }
            @Override
            public void onReceivedTitle(WebView view, String title) {
                Log.d(TAG, "WebChromeClient: onReceivedTitle called with '" + title + "'. IGNORING IT.");
            }
        });
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                Log.e("CLIENT_DEBUG", "🔥 BASIC CLIENT WORKS → " + url);
            }
        });
    }

    @Override
    public void showFakeLoading() {
        runOnUiThread(() -> {
            Log.d(TAG, "TTS is preparing, showing fake loading indicator.");
            loading.setProgress(0);
            loading.bringToFront();
            loading.setVisibility(View.VISIBLE);
        });
    }

    @Override
    public void hideFakeLoading() {
        runOnUiThread(() -> {
            Log.d(TAG, "TTS is ready, hiding fake loading indicator.");
            loading.setVisibility(View.GONE);
        });
    }

    @Override
    public void updateLoadingProgress(int progress) {
        runOnUiThread(() -> {
            if (loading.getVisibility() != View.VISIBLE) {
                loading.bringToFront();
                loading.setVisibility(View.VISIBLE);
            }
            loading.setProgress(progress);

            if (progress >= 100 && !ttsPlayer.isPreparing()) {
                loading.setVisibility(View.GONE);
            }
        });
    }

    public void syncLoadingWithTts() {
        runOnUiThread(() -> {
            int ttsProgress = ttsPlayer.getCurrentExtractProgress();
            int webProgress = webView.getProgress();
            int combinedProgress = Math.min(ttsProgress, webProgress);

            if (combinedProgress >= 100 && !ttsPlayer.isPreparing()) {
                loading.setProgress(100);
                loading.setVisibility(View.GONE);
                Log.d(TAG, "[syncLoadingWithTts] Forcibly hid loading.");
            } else {
                loading.setProgress(combinedProgress);
                loading.bringToFront();
                loading.setVisibility(View.VISIBLE);
                Log.d(TAG, "[syncLoadingWithTts] Still loading... progress = " + combinedProgress);
            }
        });
    }

    private long[] getPlaylistFromIntent(Intent intent) {
        if (intent != null && intent.hasExtra("playlist_ids")) {
            long[] playlistArray = intent.getLongArrayExtra("playlist_ids");
            if (playlistArray != null && playlistArray.length > 0) {
                currentPlaylistCache = playlistArray;

                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < playlistArray.length; i++) {
                    sb.append(playlistArray[i]);
                    if (i < playlistArray.length - 1) {
                        sb.append(",");
                    }
                }
                String newPlaylistString = sb.toString();

                String currentPlaylist = playlistRepository.getLatestPlaylist();
                if (currentPlaylist == null || !currentPlaylist.equals(newPlaylistString)) {
                    Playlist playlist = new Playlist(new Date(), newPlaylistString);
                    playlistRepository.insert(playlist);
                } else {
                    Log.d(TAG, "ℹ️ Playlist unchanged, keeping existing");
                }

                return playlistArray;
            }
        }
        return null;
    }

    /**
     * Builds complete playback state from current UI state.
     * This is the SINGLE SOURCE OF TRUTH for what should be played.
     * Service will use this data exactly as provided.
     */
    private PlaybackStateModel buildPlaybackState(int reqId) {
        logPlayReq(reqId, "buildPlaybackState:ENTER", currentId);

        PlaybackStateModel state = new PlaybackStateModel();

        // Get playlist
        long[] playlistArray = getPlaylistFromIntent(getIntent());
        if (playlistArray == null || playlistArray.length == 0) {
            playlistArray = createSimpleFallbackPlaylist(currentId);
        }

        state.entryIds = new ArrayList<>();
        for (long id : playlistArray) {
            state.entryIds.add(id);
        }

        // Find current index
        state.currentIndex = state.entryIds.indexOf(currentId);
        if (state.currentIndex == -1) {
            state.currentIndex = 0;
        }

        state.currentEntryId = currentId;

        logPlayReq(reqId, "buildPlaybackState:SNAPSHOT_TAKEN currentEntryId=" + state.currentEntryId, currentId);

        // Determine mode and content
        EntryInfo entryInfo = webViewViewModel.getEntryInfoById(currentId);
        if (entryInfo == null) {
            Log.e(TAG, "buildPlaybackState: EntryInfo is null for ID " + currentId);
            return null;
        }
        
        state.entryTitle = entryInfo.getEntryTitle();
        state.feedTitle = entryInfo.getFeedTitle();

        Log.e("LANG_TRACE", "buildPlaybackState | getFeedLanguage=" + entryInfo.getFeedLanguage()
                + " | state.language=" + state.language
                + " | isTranslatedView=" + isTranslatedView
                + " | isSummaryView=" + isSummaryView);
        
        // Build content based on current view mode
        if (isSummaryView) {
            state.mode = PlaybackStateModel.PlaybackMode.SUMMARY;
            String summaryText = entryInfo.getSummary();
            if (summaryText == null || summaryText.trim().isEmpty()) {
                Log.e(TAG, "buildPlaybackState: Summary is empty");
                return null;
            }

            String translatedTitle = entryInfo.getTranslatedTitle();

            String baseTitle = (translatedTitle != null && !translatedTitle.isEmpty())
                    ? translatedTitle
                    : entryInfo.getEntryTitle();
            String titleWithPrefix = getString(R.string.summary_prefix) + ": " + baseTitle;
            String processedSummary = summaryText.replace("\n\n", " --####-- ");
            state.textToRead = titleWithPrefix + " --####-- " + processedSummary;

            String summaryLang = sharedPreferencesRepository.getAutoTranslate()
                    ? sharedPreferencesRepository.getDefaultTranslationLanguage()
                    : entryInfo.getFeedLanguage();
            state.language = (summaryLang != null && !summaryLang.isEmpty()) ? summaryLang : "en";
                
        } else if (isTranslatedView && entryInfo.getTranslated() != null && !entryInfo.getTranslated().trim().isEmpty()) {
            state.mode = PlaybackStateModel.PlaybackMode.TRANSLATED;
            String translatedText = entryInfo.getTranslated();
            state.textToRead = entryInfo.getTranslatedTitle() + " --####-- " + extractParagraphsForTts(translatedText);
            state.language = sharedPreferencesRepository.getDefaultTranslationLanguage();
            
        } else {
            state.mode = PlaybackStateModel.PlaybackMode.FULL;
            String content = entryInfo.getContent();
            if (content == null || content.trim().isEmpty() || "FAILED".equals(content)) {
                Log.e(TAG, "buildPlaybackState: Content is null, empty, or FAILED — cannot play");
                return null;
            }
            state.textToRead = entryInfo.getEntryTitle() + " --####-- " + content;
            String feedLang = entryInfo.getFeedLanguage();
            String detectedLang = textUtil.identifyLanguageRx(
                    content.substring(0, Math.min(500, content.length()))
            ).blockingGet();
            if (detectedLang != null && !detectedLang.equals("und") && !detectedLang.isEmpty()) {
                state.language = detectedLang;
            } else if (feedLang != null && !feedLang.isEmpty()) {
                state.language = feedLang;
            } else {
                state.language = "en";
            }
        }
        
        // Ensure language is set
        if (state.language == null || state.language.isEmpty()) {
            state.language = "en";
        }
        return state;
    }

    private void switchReadMode(long[] playlistIdsFromIntent) {
        functionButtonsReadingMode.setVisibility(View.VISIBLE);

        List<Long> playlistIds = new ArrayList<>();
        if (playlistIdsFromIntent != null && playlistIdsFromIntent.length > 0) {
            for (long id : playlistIdsFromIntent) {
                playlistIds.add(id);
            }
        } else {
            String playlistIdString = playlistRepository.getLatestPlaylist();
            if (playlistIdString != null && !playlistIdString.isEmpty()) {
                String[] ids = playlistIdString.split(",");
                for (String idStr : ids) {
                    if (!idStr.isEmpty()) {
                        try {
                            playlistIds.add(Long.parseLong(idStr));
                        } catch (NumberFormatException e) {
                            Log.e(TAG, "Failed to parse ID from playlist string: " + idStr, e);
                        }
                    }
                }
            }
        }
        ttsPlaylist.setPlaylist(playlistIds, currentId);

        Log.e("CLIENT_DEBUG", "SETTING ReadingWebClient");
        webView.setWebViewClient(new ReadingWebClient());

        binding.nextArticleButton.setOnClickListener(view -> {
            if (ttsPlaylist.skipNext()) {
                currentPlaylistIndex = ttsPlaylist.getCurrentIndex();  // ← keep in sync
                setupReadingWebView();
            } else {
                Snackbar.make(findViewById(R.id.webView_view), "This is the last article", Snackbar.LENGTH_SHORT).show();
            }
        });

        binding.previousArticleButton.setOnClickListener(view -> {
            if (ttsPlaylist.skipPrevious()) {
                currentPlaylistIndex = ttsPlaylist.getCurrentIndex();  // ← keep in sync
                setupReadingWebView();
            } else {
                Snackbar.make(findViewById(R.id.webView_view), "This is the first article", Snackbar.LENGTH_SHORT).show();
            }
        });

        setupReadingWebView();

        ttsPlayer.setupMediaPlayer(false);

        switchPlayModeButton.setVisible(true);
    }

    private void handleNextArticle() {
        if (!ttsPlaylist.skipNext()) {
            makeSnackbar("This is the last article");
            return;
        }
        currentPlaylistIndex = ttsPlaylist.getCurrentIndex();
        long nextEntryId = ttsPlaylist.getPlayingId();
        ttsExtractor.processCurrentAndNext(nextEntryId);
        loadArticleForPlayback(nextEntryId);
    }

    private void handlePreviousArticle() {
        if (!ttsPlaylist.skipPrevious()) {
            makeSnackbar("This is the first article");
            return;
        }
        currentPlaylistIndex = ttsPlaylist.getCurrentIndex();
        long prevEntryId = ttsPlaylist.getPlayingId();
        ttsExtractor.processCurrentAndNext(prevEntryId);
        loadArticleForPlayback(prevEntryId);
    }

    private void navigateToEntry(long entryId, int reqId) {
        logPlayReq(reqId, "navigateToEntry:ENTER", entryId);
        Intent intent = new Intent(this, WebViewActivity.class);
        intent.putExtra("entry_id", entryId);
        intent.putExtra("from_skip", true);
        intent.putExtra("play_req_id", reqId);

        onNewIntent(intent);
        logPlayReq(reqId, "navigateToEntry:RETURNED_FROM_onNewIntent", entryId);
    }

    private void loadArticleForPlayback(long entryId) {
        final int reqId = playbackRequestCounter.incrementAndGet();
        logPlayReq(reqId, "loadArticleForPlayback:ENTER", entryId);

        runOnUiThread(() -> {
            logPlayReq(reqId, "loadArticleForPlayback:runOnUiThread", entryId);
            navigateToEntry(entryId, reqId);

            webView.post(() -> {
                logPlayReq(reqId, "webView.post:FIRED", entryId);
                attemptPlayback(entryId, reqId, 0);
            });

            logPlayReq(reqId, "webView.post:QUEUED", entryId);
        });
    }

    /**
     * Attempts to build playback state and start playback for entryId.
     * If the article hasn't finished extracting yet (buildPlaybackState returns null),
     * this no longer dies silently — it shows a loading indicator and retries once
     * extraction completes, via the existing pendingPlaybackEntryId/finishedSetup
     * signal, instead of leaving a dangling request that an unrelated UI action
     * (like the play/pause button) might stumble into much later with stale intent.
     */
    private void attemptPlayback(long entryId, int reqId, int retryCount) {
        PlaybackStateModel model = buildPlaybackState(reqId);
        if (model == null) {
            logPlayReq(reqId, "buildPlaybackState:NULL_ABORT retryCount=" + retryCount, entryId);

            if (retryCount == 0) {
                // Article likely still extracting. Mark it as the pending playback
                // target so finishedSetup() can resume this exact request once
                // content becomes available — instead of silently dropping it.
                pendingPlaybackEntryId = entryId;
                pendingPlaybackReqId = reqId;
                makeSnackbar("Preparing article...");
            } else {
                // Already retried once via finishedSetup() and still failed —
                // genuinely not playable (e.g. extraction permanently failed).
                pendingPlaybackEntryId = -1;
                pendingPlaybackReqId = -1;
                makeSnackbar("Could not play this article.");
            }
            return;
        }

        pendingPlaybackEntryId = -1;
        pendingPlaybackReqId = -1;

        Bundle extras = new Bundle();
        extras.putParcelable("playback_state", model);

        MediaControllerCompat controller = mMediaBrowserHelper.getMediaController();
        if (controller != null) {
            logPlayReq(reqId, "playFromMediaId:CALLED", entryId);
            controller.getTransportControls()
                    .playFromMediaId(String.valueOf(entryId), extras);
        } else {
            Log.e("UI_TRACE", "❌ MediaController is null");
            logPlayReq(reqId, "playFromMediaId:CONTROLLER_NULL", entryId);
        }
    }

    private long[] createSimpleFallbackPlaylist(long currentEntryId) {
        List<Long> fallbackList = new ArrayList<>();
        fallbackList.add(currentEntryId);

        for (int i = 1; i <= 2; i++) {
            long nextId = currentEntryId + i;
            if (entryRepository.checkIdExist(nextId)) {
                fallbackList.add(nextId);
            }
        }
        
        long[] result = new long[fallbackList.size()];
        for (int i = 0; i < fallbackList.size(); i++) {
            result[i] = fallbackList.get(i);
        }
        return result;
    }

    private void switchPlayMode(long[] playlistIdsFromIntent) {
        Log.e("CLIENT_DEBUG", "SETTING WebClient");
        webView.setWebViewClient(new WebClient());
        
        List<Long> playlistIds = new ArrayList<>();
        if (playlistIdsFromIntent != null && playlistIdsFromIntent.length > 0) {
            for (long id : playlistIdsFromIntent) {
                playlistIds.add(id);
            }
        } else {
            String playlistIdString = playlistRepository.getLatestPlaylist();
            
            if (playlistIdString != null && !playlistIdString.isEmpty()) {
                String[] ids = playlistIdString.split(",");
                for (String idStr : ids) {
                    if (!idStr.isEmpty()) {
                        try {
                            playlistIds.add(Long.parseLong(idStr));
                        } catch (NumberFormatException e) {
                            Log.e(TAG, "Failed to parse ID from playlist string: " + idStr, e);
                        }
                    }
                }
            }
        }

        if (!playlistIds.isEmpty()) {
            // currentId is not yet initialized at this point in onCreate() — it is only
            // set later by loadEntryContent(). Read the real entry id directly from the
            // intent so TtsPlaylist's starting index reflects the article the user
            // actually opened, not a fallback to index 0.
            long initialEntryId = getIntent().getLongExtra("entry_id", -1);
            ttsPlaylist.setPlaylist(playlistIds, initialEntryId);
        }
        
        setupMediaPlaybackButtons();

        mMediaBrowserHelper = new MediaBrowserConnection(this);
        mMediaBrowserHelper.registerCallback(new MediaBrowserListener());

        switchReadModeButton.setVisible(true);
    }

    private void setupMediaPlaybackButtons() {
        
        playPauseButton.setOnClickListener(view -> {

            long playEntryId = currentId;
            if (playEntryId == 0) {
                playEntryId = getIntent().getLongExtra("entry_id", -1);
            }
            
            if (playEntryId <= 0) {
                makeSnackbar("Error: Invalid article ID");
                return;
            }
            
            MediaControllerCompat controller = mMediaBrowserHelper.getMediaController();
            if (controller == null) {
                return;
            }

            PlaybackStateCompat playbackState = controller.getPlaybackState();
            boolean isPlaying = playbackState != null && playbackState.getState() == PlaybackStateCompat.STATE_PLAYING;
            Log.d(TAG, "   Current playback state: " + (isPlaying ? "PLAYING" : "PAUSED/STOPPED"));

            if (isPlaying) {
                Log.d(TAG, "   Action: PAUSE");
                controller.getTransportControls().pause();
            } else {
                Log.d(TAG, "   Action: PLAY - Building complete playback state");
                
                // Build complete playback state from UI
                PlaybackStateModel playbackModel = buildPlaybackState(-1);
                if (playbackModel == null) {
                    Log.e(TAG, "Failed to build playback state");
                    makeSnackbar("Error: Could not prepare playback");
                    return;
                }
                
                Bundle extras = new Bundle();
                extras.putParcelable("playback_state", playbackModel);
                
                controller.getTransportControls().playFromMediaId(String.valueOf(currentId), extras);
            }
        });

        skipNextButton.setOnClickListener(view -> {
            mMediaBrowserHelper.getTransportControls().skipToNext();
        });
        
        skipPreviousButton.setOnClickListener(view -> {
            mMediaBrowserHelper.getTransportControls().skipToPrevious();
        });
        
        fastForwardButton.setOnClickListener(view -> {
            mMediaBrowserHelper.getTransportControls().fastForward();
        });
        
        rewindButton.setOnClickListener(view -> {
            mMediaBrowserHelper.getTransportControls().rewind();
        });
    }

    private void setupReadingWebView() {
        loading.setVisibility(View.VISIBLE);
        loading.setProgress(0);
        bookmarkButton.setVisible(false);
        loading.setProgress(0);
        translationButton.setVisible(false);
        showOfflineButton = false;

        MediaMetadataCompat metadata = ttsPlaylist.getCurrentMetadata();

        content = metadata.getString("content");
        bookmark = metadata.getString("bookmark");
        currentLink = metadata.getString("link");
        currentId = Long.parseLong(metadata.getString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID));
        ttsExtractor.processCurrentAndNext(currentId);
        updateToggleTranslationVisibility();
        feedId = metadata.getLong("feedId");

        if (bookmark == null || bookmark.equals("N")) {
            bookmarkButton.setIcon(R.drawable.ic_bookmark_outline);
        } else {
            bookmarkButton.setIcon(R.drawable.ic_bookmark_filled);
        }

        boolean isWebViewMode = sharedPreferencesRepository.getWebViewMode(currentId);

        if (isWebViewMode) {
            webView.loadUrl(currentLink);
            Log.d(TAG, "Restoring web view mode: " + currentLink);
            browserButton.setVisible(false);
            offlineButton.setVisible(true);
            showOfflineButton = false;
        } else {
            String entryTitle = metadata.getString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE);
            String feedTitle = metadata.getString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE);
            long date = metadata.getLong("date");
            Date publishDate = new Date(date);
            String feedImageUrl = metadata.getString("feedImageUrl");

            isTranslatedView = sharedPreferencesRepository.getIsTranslatedView(currentId);
            String htmlToLoad = isTranslatedView
                    ? webViewViewModel.getHtmlById(currentId)
                    : webViewViewModel.getOriginalHtmlById(currentId);

            if (htmlToLoad == null) {
                htmlToLoad = metadata.getString("html");
            }

            if (htmlToLoad != null) {
                loadHtmlIntoWebView(htmlToLoad);
            }

            offlineButton.setVisible(false);
            reloadButton.setVisible(true);
            bookmarkButton.setVisible(true);
            translationButton.setVisible(true);
            browserButton.setVisible(true);
            highlightTextButton.setVisible(true);
        }
    }

    @Override
    public void highlightText(String searchText) {
        if (!isReadingMode && sharedPreferencesRepository.getHighlightText()) {
            String text = searchText.trim();
            Log.d("HIGHLIGHT_DEBUG", "Raw searchText from TTS: \'" + searchText + "\'");

            text = text.replaceAll("\\s+", " ");

            if (webViewViewModel.endsWithBreak(text)) {
                text = text.substring(0, text.length() - 1);
            }

            Log.d("HIGHLIGHT_DEBUG", "Normalized text to search: \'" + text + "\'");
            final String finalText = text.trim();

            if (!finalText.isEmpty()) {
                ContextCompat.getMainExecutor(getApplicationContext()).execute(() -> {
                    if (isSummaryView) {
                        String[] paragraphs = finalText.split("--####--");
                        for (String paragraph : paragraphs) {
                            String trimmedPara = paragraph.trim();
                            if (!trimmedPara.isEmpty()) {
                                Log.d("HIGHLIGHT_DEBUG", "Searching paragraph: \'" + trimmedPara + "\'");
                                webView.findAllAsync(trimmedPara);
                            }
                        }
                    } else {
                        Log.d("HIGHLIGHT_DEBUG", "Executing WebView.findAllAsync for: \'" + finalText + "\'");
                        webView.findAllAsync(finalText);
                    }
                });
            }
        }
    }

    @Override
    public void finishedSetup() {
        ContextCompat.getMainExecutor(getApplicationContext()).execute(() -> {
            if (!isReadingMode) {
                functionButtons.setVisibility(View.VISIBLE);
                functionButtons.setAlpha(1.0f);
            }
            reloadButton.setVisible(true);
            bookmarkButton.setVisible(true);
            translationButton.setVisible(!isSummaryView && !sharedPreferencesRepository.getAutoTranslate());
            highlightTextButton.setVisible(true);

            EntryInfo fresh = webViewViewModel.getEntryInfoWithEffectiveFlags(currentId);
            if (fresh == null) return;

            // --- CASE 1: Waiting for extraction ---
            if (isWaitingForExtraction) {
                boolean extractionFailed = "FAILED".equals(fresh.getContent());
                boolean extracted = fresh.getContent() != null
                        && !fresh.getContent().trim().isEmpty()
                        && !extractionFailed;

                if (extracted) {
                    isWaitingForExtraction = false;
                    loading.setIndeterminate(false);
                    setPlaybackControlsEnabled(true);
                    loading.setVisibility(View.GONE);
                    loadEntryContent();

                    // Extraction just completed — check for a pending playback retry
                    // RIGHT HERE, before returning. The old code returned immediately
                    // after loadEntryContent(), which meant this branch could never
                    // reach the retry check below, leaving pendingPlaybackEntryId
                    // stuck forever (audio silently stopping) until some unrelated,
                    // much-later finishedSetup() call picked it up out of context.
                    if (pendingPlaybackEntryId == currentId && pendingPlaybackEntryId != -1) {
                        long retryEntryId = pendingPlaybackEntryId;
                        int retryReqId = pendingPlaybackReqId;
                        pendingPlaybackEntryId = -1;
                        pendingPlaybackReqId = -1;
                        webView.post(() -> attemptPlayback(retryEntryId, retryReqId, 1));
                    }
                } else if (extractionFailed) {
                    isWaitingForExtraction = false;
                    loading.setIndeterminate(false);
                    loading.setVisibility(View.GONE);
                    ttsExtractor.setCallback((WebViewListener) null);
                    makeSnackbar("Article could not be loaded. Opening in browser.");
                    Log.e("SAFE_GUARD", "⚠️ Extraction FAILED permanently — stopping retry loop");

                    // If we were waiting to retry playback for this exact entry and it
                    // permanently failed, clear the pending state instead of leaving it
                    // dangling for a future unrelated finishedSetup() call to misfire on.
                    if (pendingPlaybackEntryId == currentId) {
                        pendingPlaybackEntryId = -1;
                        pendingPlaybackReqId = -1;
                    }
                } else {
                    loading.bringToFront();
                    loading.setVisibility(View.VISIBLE);
                    loading.setIndeterminate(true);
                    ttsExtractor.setCallback(WebViewActivity.this);
                }
                return;
            }

            // Defensive cleanup: if pendingPlaybackEntryId somehow no longer matches
            // currentId by the time we get here (user navigated away before extraction
            // finished), it must never fire later for the wrong article.
            if (pendingPlaybackEntryId != -1 && pendingPlaybackEntryId != currentId) {
                Log.w(TAG, "Discarding stale pendingPlaybackEntryId=" + pendingPlaybackEntryId
                        + " (currentId is now " + currentId + ")");
                pendingPlaybackEntryId = -1;
                pendingPlaybackReqId = -1;
            }

            if (pendingPlaybackEntryId == currentId && pendingPlaybackEntryId != -1) {
                long retryEntryId = pendingPlaybackEntryId;
                int retryReqId = pendingPlaybackReqId;
                pendingPlaybackEntryId = -1;
                pendingPlaybackReqId = -1;
                webView.post(() -> attemptPlayback(retryEntryId, retryReqId, 1));
            }

            boolean summaryOn = fresh.isEffectiveSummarizeEnabled();
            boolean translateOn = fresh.isEffectiveTranslateEnabled();
            boolean cleanOn = sharedPreferencesRepository.isAiCleaningEnabled();

            boolean summaryDone = !summaryOn || (fresh.getSummary() != null && !fresh.getSummary().isEmpty());
            boolean cleanDone = !cleanOn || fresh.isAiCleaned();
            boolean translateDone = !translateOn || (fresh.getTranslated() != null && !fresh.getTranslated().isEmpty());

            // Title is considered done when: translation is off, OR the feed language matches
            // the target (no translation needed), OR a translatedTitle already exists in DB.
            String feedLang = fresh.getFeedLanguage() != null ? fresh.getFeedLanguage() : "";
            String targetLang = sharedPreferencesRepository.getDefaultTranslationLanguage();
            boolean titleTranslationNeeded = summaryOn
                    && sharedPreferencesRepository.getAutoTranslate()
                    && !targetLang.equalsIgnoreCase(feedLang);
            boolean titleDone = !titleTranslationNeeded
                    || (fresh.getTranslatedTitle() != null && !fresh.getTranslatedTitle().isEmpty());

            if (summaryOn && summaryDone && titleDone && !isSummaryView && !summaryAutoShown && aiJustCompleted) {
                isSummaryView = true;
                summaryAutoShown = true;
                aiJustCompleted = false;
                runOnUiThread(() -> {
                    if (!cleanDone) {
                        showAiSnackbar("Cleaning article...");
                    } else if (!translateDone) {
                        showAiSnackbar("Translating...");
                    } else {
                        dismissAiSnackbar();
                    }
                    loadEntryContent();
                    summarizeButton.setTitle("Show Full Article");
                });
                ttsExtractor.setCallback(WebViewActivity.this); // keep callback for clean/translate
                return;
            }

            boolean allAiDone = summaryDone && cleanDone && translateDone;

            if (allAiDone) {
                loading.setIndeterminate(false);
                loading.setVisibility(View.GONE);
                dismissAiSnackbar();

                // ADD: refresh summarize button now that AI is done
                EntryInfo refreshed = webViewViewModel.getEntryInfoById(currentId);
                if (refreshed != null) {
                    boolean summaryNowReady = refreshed.getSummary() != null
                            && !refreshed.getSummary().trim().isEmpty();
                    summarizeButton.setVisible(
                            sharedPreferencesRepository.isSummarizationEnabled() && summaryNowReady);
                }
            } else {
                // AFTER:
                EntryInfo f = webViewViewModel.getEntryInfoWithEffectiveFlags(currentId);
                if (f != null) {
                    boolean ns = f.isEffectiveSummarizeEnabled() && !f.isAiSummarized();
                    boolean nc = sharedPreferencesRepository.isAiCleaningEnabled() && !f.isAiCleaned();
                    boolean nt = f.isEffectiveTranslateEnabled() && f.getTranslated() == null;
                    if (ns || nc || nt) {
                        // This article still needs work — update snackbar
                        String msg = (!isSummaryView && ns) ? "Generating summary..."
                                : nc ? "Cleaning article..."
                                : "Translating...";
                        showAiSnackbar(msg);
                    }
                    // If none of the flags are true for THIS article, another article was processed
                    // Don't show "Processing..." — just keep waiting silently
                }
                ttsExtractor.setCallback(WebViewActivity.this);
                return;
            }


            // --- Auto-navigate based on which features are on ---
            // Priority: Summary > Cleaning > Translation
            // --- Auto-navigate based on which features are on ---
            // Priority: Summary > Cleaning > Translation
            ttsExtractor.setCallback((WebViewListener) null);

            // Only auto-navigate ONCE when AI completes (not from TTS events)
            if (!aiJustCompleted) return;
            aiJustCompleted = false;

            PlaybackStateModel activeModelGuard2 = TtsService.getLastPlaybackStateModel();
            boolean ttsActiveHere = activeModelGuard2 != null
                    && activeModelGuard2.currentEntryId == currentId
                    && TtsService.getMediaSession() != null
                    && TtsService.getMediaSession().isActive();

            if (summaryOn && summaryDone && titleDone && !isSummaryView && !summaryAutoShown
                    && (!ttsActiveHere || activeModelGuard2.mode == PlaybackStateModel.PlaybackMode.SUMMARY)) {
                isSummaryView = true;
                summaryAutoShown = true;
                loadEntryContent();
                summarizeButton.setTitle("Show Full Article");
                return;
            }

            if (!summaryOn && cleanOn && cleanDone && !isSummaryView
                    && (!ttsActiveHere || activeModelGuard2.mode != PlaybackStateModel.PlaybackMode.SUMMARY)) {
                loadEntryContent();
                return;
            }

            if (!summaryOn && !cleanOn && translateOn && translateDone
                    && (!ttsActiveHere || activeModelGuard2.mode == PlaybackStateModel.PlaybackMode.TRANSLATED)) {
                isTranslatedView = true;
                sharedPreferencesRepository.setIsTranslatedView(currentId, true);
                loadEntryContent();
                return;
            }

            // Translation done as secondary task — just update toggle button
            if (translateOn && translateDone && !isSummaryView) {
                toggleTranslationButton.setVisible(true);
                toggleTranslationButton.setTitle("Show Translation");
            }
        });
    }

    private String getLanguageForCurrentView(long entryId, boolean isTranslated, String defaultLang) {
        if (isTranslated) {
            return sharedPreferencesRepository.getDefaultTranslationLanguage();
        }

        EntryInfo info = webViewViewModel.getEntryInfoById(entryId);
        String lang = (info != null && info.getFeedLanguage() != null && !info.getFeedLanguage().trim().isEmpty())
                ? info.getFeedLanguage()
                : defaultLang;

        Log.d(TAG, "getLanguageForCurrentView: Using lang=" + lang + " for isTranslated=" + isTranslated);
        return lang;
    }

    @Override
    public void makeSnackbar(String message) {
        Snackbar.make(findViewById(R.id.webView_view), message, Snackbar.LENGTH_SHORT).show();
    }

    @Override
    public void reload() {
        if (currentId <= 0) {
            Log.w(TAG, "reload() aborted: invalid currentId");
            return;
        }

        Log.d(TAG, "Reload triggered for entryId: " + currentId);

        webViewViewModel.retryAiOnly(currentId);
        ttsExtractor.runAiPipelineNow();  // immediately re-run the pipeline
        webViewViewModel.clearLiveEntryCache(currentId);
        if (getIntent().getBooleanExtra("forceOriginal", false)) {
            sharedPreferencesRepository.setIsTranslatedView(currentId, false);
        }

        if (!isReadingMode) {
            mMediaBrowserHelper.getTransportControls().stop();
        }

        finish();
        overridePendingTransition(0, 0);
        startActivity(getIntent());
        overridePendingTransition(0, 0);
    }

    @Override
    public void askForReload(long feedId) {
        ReloadDialog dialog = new ReloadDialog(this, feedId, R.string.reload_confirmation, R.string.reload_suggestion_message);
        dialog.show(getSupportFragmentManager(), ReloadDialog.TAG);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();

        if (autoTranslationObserver != null && checkAutoTranslated != null) {
            autoTranslationObserver.removeObserver(checkAutoTranslated);
        }

        // Destroy the WebView to release its native memory and rendering process.
        // Without this, the native heap grows with each article navigation.
        if (webView != null) {
            webView.stopLoading();
            webView.clearHistory();
            webView.removeAllViews();
            webView.destroy();
            webView = null;
        }

        if (isReadingMode) {
            switchPlayModeButton.setVisible(false);
            functionButtonsReadingMode.setVisibility(View.INVISIBLE);
        } else {
            functionButtons.setVisibility(View.INVISIBLE);
            switchReadModeButton.setVisible(false);
        }
        reloadButton.setVisible(false);
        bookmarkButton.setVisible(false);
        translationButton.setVisible(false);
        highlightTextButton.setVisible(false);
        compositeDisposable.dispose();
        textUtil.onDestroy();
    }

    @Override
    public void onStart() {
        super.onStart();
        if (!isReadingMode) {
            mMediaBrowserHelper.onStart();

            MediaControllerCompat mediaController = mMediaBrowserHelper.getMediaController();
            if (mediaController != null) {
                MediaControllerCompat.setMediaController(this, mediaController);
            }
        }
    }

    @Override
    public void onStop() {
        // Always null both callbacks unconditionally — the activity is stopping
        // regardless of which mode is active, and both singletons are @Singleton
        // that outlive this activity instance.
        ttsExtractor.setCallback((WebViewListener) null);
        ttsPlayer.setWebViewCallback(null);

        if (!isReadingMode) {
            mMediaBrowserHelper.onStop();
        }
        super.onStop();
    }

    @Override
    protected void onPause() {
        Log.e("LIFECYCLE_HIGHLIGHT", "onPause | isSpeaking=" + ttsPlayer.isSpeaking()
                + " | sentenceCounter=" + ttsPlayer.getCurrentSentenceIndex()
                + " | isReadingMode=" + isReadingMode);
        ttsPlayer.setWebViewConnected(false);
        ttsPlayer.setUiControlPlayback(false);

        if (webView != null && currentId != 0) {
            sharedPreferencesRepository.setScrollX(currentId, webView.getScrollX());
            sharedPreferencesRepository.setScrollY(currentId, webView.getScrollY());
            sharedPreferencesRepository.setIsTranslatedView(currentId, isTranslatedView);
        }

        MediaControllerCompat mediaController = mMediaBrowserHelper.getMediaController();
        if (mediaController != null) {
            mediaController.unregisterCallback(mediaControllerCallback);
            Log.d(TAG, "MediaController callback unregistered");
        }

        super.onPause();
    }

    @Override
    protected void onResume() {
        Log.e("LIFECYCLE_HIGHLIGHT", "onResume | isSpeaking=" + ttsPlayer.isSpeaking()
                + " | sentenceCounter=" + ttsPlayer.getCurrentSentenceIndex());
        super.onResume();
        ttsPlayer.setWebViewConnected(true);

        // Re-register the webView callback so highlight works after activity resume.
        // onStop() nulls this; onChildrenLoaded only fires on MediaBrowser connection,
        // not on every resume. We re-register here unconditionally so highlighting
        // is never lost after a pause/resume cycle.
        ttsPlayer.setWebViewCallback(this);
        ttsExtractor.setCallback(this);

        updatePlayPauseButtonIcon(ttsPlayer.isSpeaking() && !ttsPlayer.isPausedManually());

        Log.d(TAG, "onResume: isSpeaking=" + ttsPlayer.isSpeaking()
                + ", isPausedManually=" + ttsPlayer.isPausedManually());

        if (!isReadingMode) {
            mMediaBrowserHelper.onStart();
        }
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        Log.d(TAG, "onConfigurationChanged: orientation changed, activity not recreated.");
    }

    private void setupLoginMode(long feedId, String loginUrl) {
        // Hide all normal playback UI — this is a login-only session
        if (functionButtons != null) functionButtons.setVisibility(View.GONE);
        if (functionButtonsReadingMode != null) functionButtonsReadingMode.setVisibility(View.GONE);

        // Show a clear title so user knows what this screen is for
        if (getSupportActionBar() != null) {
            getSupportActionBar().setTitle("Log in to continue");
        }

        // Use a dedicated WebViewClient that watches for post-login signals
        webView.setWebViewClient(new WebViewClient() {

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (url == null || url.startsWith("about:")) return;

                // Signal 1: URL-based detection — navigated away from any /login path
                boolean urlWasLoginPage =
                        loginUrl.contains("login") ||
                                loginUrl.contains("signin");
                boolean currentUrlIsNotLoginPage =
                        !url.contains("login") &&
                                !url.contains("signin") &&
                                !url.contains("sign-in");

                if (urlWasLoginPage && currentUrlIsNotLoginPage) {
                    // We've moved away from the login page — very likely authenticated now
                    // Confirm with a JS check for a logout link
                    view.evaluateJavascript(
                            "(function() { var b = document.body ? document.body.innerHTML.toLowerCase() : ''; " +
                                    "return (b.indexOf('logout') >= 0 || b.indexOf('log out') >= 0 || " +
                                    "b.indexOf('sign out') >= 0 || b.indexOf('my account') >= 0 || " +
                                    "b.indexOf('profile') >= 0) ? 'yes' : 'no'; })()",
                            result -> {
                                if ("\"yes\"".equals(result)) {
                                    onLoginSuccess(feedId);
                                }
                            }
                    );
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                view.loadUrl(url);
                return true;
            }
        });

        webView.loadUrl(loginUrl);
    }

    private void onLoginSuccess(long feedId) {
        // Flush cookies so OkHttp can read them immediately
        CookieManager.getInstance().flush();

        // Save the fresh cookie to SharedPreferences for export/import continuity
        android.webkit.CookieManager cm = android.webkit.CookieManager.getInstance();
        try {
            java.net.URL feedUrl = new java.net.URL(getIntent().getStringExtra("login_url"));
            String domain = feedUrl.getProtocol() + "://" + feedUrl.getHost();
            String freshCookie = cm.getCookie(domain);
            if (freshCookie != null) {
                sharedPreferencesRepository.setSavedCookie(domain, freshCookie);
            }
        } catch (Exception ignored) {}

        // Update DB — marks session VALID, which unblocks TtsExtractor
        webViewViewModel.markFeedSessionValid(feedId);

        // Show success feedback
        Snackbar.make(binding.getRoot(),
                "Login successful! Extraction will resume.",
                Snackbar.LENGTH_SHORT).show();

        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            // Clear content of the current article so it re-extracts with authenticated cookies.
            // Without this, the pre-login partial page content (paywall text) stays in DB.
            if (currentId > 0) {
                new Thread(() -> {
                    entryRepository.updateContent(null, currentId);
                    entryRepository.updateOriginalHtml(null, currentId);
                }).start();
            }
            ttsExtractor.extractAllEntries();
            finish();
        }, 1500);
    }
// ── END SESSION LOGIN MODE ──────────────────────────────────────────────

    private class WebClient extends WebViewClient {

        @Override
        public void onPageStarted(WebView view, String url, Bitmap favicon) {
            super.onPageStarted(view, url, favicon);
            Log.d(TAG, "WebClient: onPageStarted - loadingWebView visible.");
            webViewViewModel.setLoadingState(true);
            if (clearHistory) {
                clearHistory = false;
                webView.clearHistory();
            }
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            super.onPageFinished(view, url);
            String after = CookieManager.getInstance().getCookie(url);
            Log.e("COOKIE_TEST", "After load → " + after);

            if (url == null || url.startsWith("data:")) {
                return;
            }

            String cookie = android.webkit.CookieManager
                    .getInstance()
                    .getCookie(url);

            Log.e("COOKIE_FLOW", "URL = " + url);
            Log.e("COOKIE_FLOW", "COOKIE RAW = " + cookie);

            if (cookie != null) {
                Uri uri = Uri.parse(url);
                String host = uri.getHost();

                if (host == null) {
                    return;
                }

                String domain = uri.getScheme() + "://" + host;

                sharedPreferencesRepository.setSavedCookie(domain, cookie);
                CookieManager cookieManager = CookieManager.getInstance();

                cookieManager.setAcceptCookie(true);

                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
                    cookieManager.setAcceptThirdPartyCookies(view, true);
                }

                String cookieNow = cookieManager.getCookie(url);

                if (cookieNow != null) {
                    cookieManager.setCookie(url, cookieNow);
                    Log.e("COOKIE_FORCE_SAVE", "Re-applied cookie = " + cookieNow);
                }

                cookieManager.flush();
            }

            String titleFromIntent = getIntent().getStringExtra("entry_title");

            String titleToDisplay = titleFromIntent;
            if (titleToDisplay == null || titleToDisplay.isEmpty()) {
                EntryInfo entryInfo = webViewViewModel.getEntryInfoById(currentId);
                if (entryInfo != null) {
                    titleToDisplay = entryInfo.getEntryTitle();
                }
            }

            if (getSupportActionBar() != null && titleToDisplay != null) {
                Log.d(TAG, "onPageFinished (WebClient): Setting final toolbar title to: '" + titleToDisplay + "'");
                getSupportActionBar().setTitle(titleToDisplay);
            }
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, String url) {
            Log.e("CLIENT_DEBUG", "WebClient shouldOverrideUrlLoading HIT → " + url);
            view.loadUrl(url);
            return true;
        }

        @Override
        public void onPageCommitVisible(WebView view, String url) {
            super.onPageCommitVisible(view, url);
            Log.d(TAG, "WebClient: onPageCommitVisible - loadingWebView hidden.");
            if (!isWaitingForExtraction) {
                webViewViewModel.setLoadingState(false);
            }
            if (content != null) {
                // REMOVED: ttsPlaylist.updatePlayingId(currentId) — this was a UI-rendering
                // callback (page finished painting) mutating shared playback state, which can
                // race against and overwrite the correct value set by loadEntryContent()'s own
                // navigation-driven call. TtsPlaylist.currentIndex is now updated exclusively
                // by deliberate navigation events (loadEntryContent, handleNextArticle,
                // handlePreviousArticle, skip button listeners) — never by render completion.
                //
                // "autoPlay" has no handler in TtsService.onCustomAction() (confirmed: falls
                // through to the unhandled default case), so removing it changes no behavior.
                functionButtons.setVisibility(View.VISIBLE);
                functionButtons.setAlpha(1.0f);
                reloadButton.setVisible(true);
                bookmarkButton.setVisible(true);
                highlightTextButton.setVisible(true);
            } else {
                if (currentId != ttsPlaylist.getPlayingId()) {
                    ttsPlaylist.updatePlayingId(currentId);
                }
            }
        }
    }

    private class ReadingWebClient extends WebViewClient {

        @Override
        public void onPageStarted(WebView view, String url, Bitmap favicon) {
            super.onPageStarted(view, url, favicon);
            Log.d(TAG, "ReadingWebClient: onPageStarted - loadingWebView visible.");
            webViewViewModel.setLoadingState(true);
            ttsExtractor.setCallback(WebViewActivity.this);
            if (clearHistory) {
                clearHistory = false;
                webView.clearHistory();
            }
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            Log.e("CLIENT_DEBUG", "ReadingWebClient used");
            super.onPageFinished(view, url);

            String titleFromIntent = getIntent().getStringExtra("entry_title");

            String titleToDisplay = titleFromIntent;
            if (titleToDisplay == null || titleToDisplay.isEmpty()) {
                EntryInfo entryInfo = webViewViewModel.getEntryInfoById(currentId);
                if (entryInfo != null) {
                    titleToDisplay = entryInfo.getEntryTitle();
                }
            }

            if (getSupportActionBar() != null && titleToDisplay != null) {
                Log.d(TAG, "onPageFinished (ReadingWebClient): Setting final toolbar title to: '" + titleToDisplay + "'");
                getSupportActionBar().setTitle(titleToDisplay);
            }
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, String url) {
            Log.e("CLIENT_DEBUG", "ReadingWebClient shouldOverrideUrlLoading HIT → " + url);
            view.loadUrl(url);
            return true;
        }

        @Override
        public void onPageCommitVisible(WebView view, String url) {
            super.onPageCommitVisible(view, url);
            loading.setVisibility(View.INVISIBLE);
            Log.d(TAG, "ReadingWebClient: onPageCommitVisible - loadingWebView hidden.");
            if (!isWaitingForExtraction) {
                webViewViewModel.setLoadingState(false);
            }
        }
    }

    private class MediaBrowserConnection extends MediaBrowserHelper {
        private boolean isPreparationRequested = false;

        private MediaBrowserConnection(Context context) {
            super(context, TtsService.class);
        }

        @Override
        protected void onChildrenLoaded(@NonNull String parentId, @NonNull List<MediaBrowserCompat.MediaItem> children) {
            Log.e("LIFECYCLE_HIGHLIGHT", "onChildrenLoaded fired | entryId="
                    + getIntent().getLongExtra("entry_id", -1)
                    + " | ttsPlayer.isSpeaking=" + ttsPlayer.isSpeaking()
                    + " | sentenceCounter=" + ttsPlayer.getCurrentSentenceIndex());
            super.onChildrenLoaded(parentId, children);

            final MediaControllerCompat mediaController = getMediaController();
            if (mediaController == null) {
                Log.e("LIFECYCLE_DEBUG", "onChildrenLoaded: MediaController is NULL!");
                return;
            }

            ttsPlayer.setWebViewCallback(WebViewActivity.this);
            ttsPlayer.setWebViewConnected(true);

            // Re-apply the current sentence highlight after resume.
            // Delayed via webView.post() so it runs after the WebView finishes
            // re-compositing — findAllAsync called immediately on resume is silently dropped.
            if (ttsPlayer.isSpeaking() && !ttsPlayer.isPausedManually()) {
                List<String> sentences = ttsPlayer.getSentences();
                int idx = ttsPlayer.getCurrentSentenceIndex();
                if (!sentences.isEmpty() && idx >= 0 && idx < sentences.size()) {
                    final String sentenceToHighlight = sentences.get(idx);
                    webView.post(() -> highlightText(sentenceToHighlight));
                }
            }

            if (isPreparationRequested) {
                return;
            }
            isPreparationRequested = true;

            String entryIdString = String.valueOf(getIntent().getLongExtra("entry_id", -1));
            if (!"-1".equals(entryIdString)) {
                // ONLY prepare metadata - DO NOT auto-play
                mediaController.getTransportControls().prepareFromMediaId(entryIdString, null);

                // Store playlist for later use when user clicks play button
                Log.d(TAG, "Session prepared for entry: " + entryIdString + ". Waiting for user to click play.");
            } else {
                Log.e("LIFECYCLE_DEBUG", "Client connected but entryId is invalid.");
            }
        }
    }

    private class MediaBrowserListener extends MediaControllerCompat.Callback {
        @Override
        public void onPlaybackStateChanged(PlaybackStateCompat state) {
            super.onPlaybackStateChanged(state);
            if (state == null) return;

            isPlaying = state.getState() == PlaybackStateCompat.STATE_PLAYING;
            updatePlayPauseButtonIcon(isPlaying);

            // Enable buttons when in a playable state
            if (state.getState() == PlaybackStateCompat.STATE_PLAYING ||
                    state.getState() == PlaybackStateCompat.STATE_PAUSED) {
                playPauseButton.setEnabled(true);
                functionButtons.setAlpha(1.0f);
                Log.d(TAG, "Playback state: " + state.getState() + ", buttons fully enabled");
            }

            // Reset to play icon when stopped
            if (state.getState() == PlaybackStateCompat.STATE_STOPPED) {
                playPauseButton.setIconResource(R.drawable.ic_play);
                playPauseButton.setEnabled(true);
                functionButtons.setAlpha(1.0f);
                Log.d(TAG, "Playback stopped, UI reset");
            }
        }
        
        @Override
        public void onExtrasChanged(Bundle extras) {
            super.onExtrasChanged(extras);
            if (extras != null) {
                String errorMessage = extras.getString("ERROR_MESSAGE");
                if (errorMessage != null) {
                    makeSnackbar(errorMessage);
                    Log.d(TAG, "Error message received from service: " + errorMessage);
                }
            }
        }

        @Override
        public void onSessionEvent(String event, Bundle extras) {
            Log.e("BT_TRACE", "onSessionEvent received | event=" + event
                    + " | mediaControllerCallback registered=" + (mediaControllerCallback != null));

            super.onSessionEvent(event, extras);

            if ("request_next_article".equals(event)) {
                handleNextArticle();
            } else if ("request_previous_article".equals(event)) {
                handlePreviousArticle();
            }
        }

        public void onMetadataChanged(MediaMetadataCompat metadata) {
            if (metadata == null) return;

            long metadataEntryId = Long.parseLong(metadata.getString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID));
            long intentEntryId = getIntent().getLongExtra("entry_id", -1);

            if (metadataEntryId != intentEntryId) return;
            if (isLoadingFromNewIntent) return;

            PlaybackStateModel activeModelMeta = TtsService.getLastPlaybackStateModel();
            boolean ttsActiveOnThisEntryMeta = activeModelMeta != null
                    && activeModelMeta.currentEntryId == currentId
                    && TtsService.getMediaSession() != null
                    && TtsService.getMediaSession().isActive();

            if (isSummaryView || (ttsActiveOnThisEntryMeta && activeModelMeta.mode == PlaybackStateModel.PlaybackMode.SUMMARY)) {
                runOnUiThread(() -> loading.setVisibility(View.GONE)); // Hide it for summary
                updateToggleTranslationVisibility();
                return;
            }

            String titleFromIntent = getIntent().getStringExtra("entry_title");
            if (titleFromIntent != null && !titleFromIntent.isEmpty() && getSupportActionBar() != null) {
                getSupportActionBar().setTitle(titleFromIntent);
            }

            clearHistory = true;
            runOnUiThread(() -> {
                loading.setVisibility(View.VISIBLE);
                loading.setProgress(10);
            });
            functionButtons.setVisibility(View.VISIBLE);
            reloadButton.setVisible(false);
            bookmarkButton.setVisible(false);
            highlightTextButton.setVisible(false);
            showOfflineButton = false;

            content = metadata.getString("content");
            bookmark = metadata.getString("bookmark");
            currentLink = metadata.getString("link");
            feedId = metadata.getLong("feedId");

            if (bookmark == null || bookmark.equals("N")) {
                bookmarkButton.setIcon(R.drawable.ic_bookmark_outline);
            } else {
                bookmarkButton.setIcon(R.drawable.ic_bookmark_filled);
            }

            if (ttsActiveOnThisEntryMeta) {
                isTranslatedView = activeModelMeta.mode == PlaybackStateModel.PlaybackMode.TRANSLATED;
            } else {
                isTranslatedView = sharedPreferencesRepository.getIsTranslatedView(currentId);
            }

            EntryInfo entryInfo = webViewViewModel.getEntryInfoById(currentId);
            boolean translationExists = entryInfo != null && entryInfo.getTranslated() != null && !entryInfo.getTranslated().trim().isEmpty();

            String htmlToLoad;
            if (isTranslatedView && translationExists) {
                htmlToLoad = webViewViewModel.getHtmlById(currentId);
            } else {
                htmlToLoad = webViewViewModel.getOriginalHtmlById(currentId);
            }

            if (htmlToLoad == null) {
                htmlToLoad = metadata.getString("html");
            }

            boolean isWebViewMode = sharedPreferencesRepository.getWebViewMode(currentId);

            if (isWebViewMode) {
                webView.loadUrl(currentLink);
                browserButton.setVisible(false);
                offlineButton.setVisible(true);
                showOfflineButton = false;
            } else if (htmlToLoad != null) {
                loadHtmlIntoWebView(htmlToLoad);
                browserButton.setVisible(true);
                offlineButton.setVisible(false);
                showOfflineButton = false;
            } else {
                webView.loadUrl(currentLink);
                browserButton.setVisible(false);
                showOfflineButton = true;
            }

            updateToggleTranslationVisibility();

            if (ttsPlayer.isWebViewConnected()) {
                ttsPlayer.setUiControlPlayback(true);
            }
        }

        @Override
        public void onSessionDestroyed() {
            super.onSessionDestroyed();
        }
    }

    private void updatePlayPauseButtonIcon(boolean playing) {
        int iconRes = playing ? R.drawable.ic_pause : R.drawable.ic_play;
        playPauseButton.setIcon(ContextCompat.getDrawable(this, iconRes));
    }

    private void applyLocalizedSummaryTitle() {
        // Re-fetch fresh from DB — the snapshot passed into loadEntryContent() may be stale
        // because TtsExtractor writes translatedTitle asynchronously
        EntryInfo freshInfo = webViewViewModel.getEntryInfoById(currentId);
        if (freshInfo == null) return;

        boolean autoTranslateOn = sharedPreferencesRepository.getAutoTranslate();
        String targetLang = sharedPreferencesRepository.getDefaultTranslationLanguage();

        String articleTitle = (autoTranslateOn
                && freshInfo.getTranslatedTitle() != null
                && !freshInfo.getTranslatedTitle().isEmpty())
                ? freshInfo.getTranslatedTitle()
                : freshInfo.getEntryTitle();

        if (!autoTranslateOn || targetLang == null || targetLang.isEmpty()) {
            if (getSupportActionBar() != null) {
                getSupportActionBar().setTitle(getString(R.string.summary_prefix) + ": " + articleTitle);
            }
            return;
        }

        String feedLang = freshInfo.getFeedLanguage() != null ? freshInfo.getFeedLanguage() : "en";

        if (getSupportActionBar() != null) {
            getSupportActionBar().setTitle(getString(R.string.summary_prefix) + ": " + articleTitle);
        }
    }
    public void setAiJustCompleted(boolean value) {
        aiJustCompleted = value;
    }
    private void showAiSnackbar(String message) {
        if (message == null || message.isEmpty()) {
            dismissAiSnackbar();
            return;
        }
        // Don't flicker — if same message already showing, do nothing
        if (aiSnackbar != null && aiSnackbar.isShown()) {
            if (currentAiSnackbarMessage.equals(message)) return; // same message — don't flicker
            aiSnackbar.dismiss();
        }
        currentAiSnackbarMessage = message;
        aiSnackbar = Snackbar.make(findViewById(R.id.buttonsContainer), message, Snackbar.LENGTH_INDEFINITE);
        aiSnackbar.setAnchorView(R.id.buttonsContainer);
        aiSnackbar.setAction("Cancel", v -> {
            dismissAiSnackbar();
            ttsExtractor.setCallback((WebViewListener) null);
        });
        aiSnackbar.show();
        // Also show loading bar
        loading.setVisibility(View.VISIBLE);
        loading.setIndeterminate(true);
    }

    private void dismissAiSnackbar() {
        if (aiSnackbar != null && aiSnackbar.isShown()) aiSnackbar.dismiss();
        aiSnackbar = null;
        currentAiSnackbarMessage = "";
        loading.setIndeterminate(false);
        loading.setVisibility(View.GONE);
    }

    // In WebViewActivity.java — implement the new callback:
    @Override
    public void onAiRateLimitHit(boolean isDaily) {
        dismissAiSnackbar();
        loading.setVisibility(View.GONE);
        String msg = isDaily
                ? "Daily AI limit reached. Add your own Groq API key in Settings to continue."
                : "AI rate limit hit. Will retry in 60 seconds.";
        Snackbar snackbar = Snackbar.make(findViewById(R.id.webView_view), msg,
                isDaily ? Snackbar.LENGTH_INDEFINITE : Snackbar.LENGTH_LONG);
        if (isDaily) {
            snackbar.setAction("Go to Settings", v -> {
                ttsExtractor.resetRateLimit(); // allow retry after user enters new key
                finish();
            });
        }
        snackbar.show();
    }

    private String extractParagraphsForTts(String html) {
        org.jsoup.nodes.Document doc = org.jsoup.Jsoup.parse(html);
        StringBuilder sb = new StringBuilder();
        for (org.jsoup.nodes.Element p : doc.select("p")) {
            String t = p.text().trim();
            if (!t.isEmpty()) {
                if (sb.length() > 0) sb.append(" --####-- ");
                sb.append(t);
            }
        }
        // fallback if no <p> tags found
        if (sb.length() == 0) sb.append(doc.text());
        return sb.toString();
    }
}