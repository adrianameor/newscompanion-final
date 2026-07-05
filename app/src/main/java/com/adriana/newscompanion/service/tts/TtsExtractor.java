package com.adriana.newscompanion.service.tts;

import android.annotation.SuppressLint;
import android.content.Context;

import java.net.HttpURLConnection;

import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.JsonReader;
import android.util.JsonToken;
import android.util.Log;
import android.webkit.CookieManager;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.BufferedReader;
import java.io.InputStreamReader;

import androidx.core.content.ContextCompat;

import com.adriana.newscompanion.data.entry.Entry;
import com.adriana.newscompanion.data.entry.EntryRepository;
import com.adriana.newscompanion.data.feed.Feed;
import com.adriana.newscompanion.data.feed.FeedRepository;
import com.adriana.newscompanion.data.playlist.PlaylistRepository;
import com.adriana.newscompanion.data.repository.TranslationRepository;
import com.adriana.newscompanion.data.sharedpreferences.SharedPreferencesRepository;
import com.adriana.newscompanion.service.util.TextUtil;
import com.adriana.newscompanion.ui.webview.WebViewActivity;
import com.adriana.newscompanion.ui.webview.WebViewListener;

import net.dankito.readability4j.Article;
import net.dankito.readability4j.extended.Readability4JExtended;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import javax.inject.Inject;
import javax.inject.Singleton;

import dagger.hilt.android.qualifiers.ApplicationContext;
import io.reactivex.rxjava3.disposables.CompositeDisposable;
import com.adriana.newscompanion.service.util.OutputValidator;

@Singleton
public class TtsExtractor {
    public static final java.util.concurrent.atomic.AtomicBoolean aiInProgress =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile boolean restartPipelineRequested = false;
    private String webViewExpectedUrl = null;

    private final CompositeDisposable disposables = new CompositeDisposable();
    private final String TAG = TtsExtractor.class.getSimpleName();
    private boolean isLockedByTtsPlayer = false;
    private final Context context;
    private final EntryRepository entryRepository;
    private final FeedRepository feedRepository;
    private final PlaylistRepository playlistRepository;
    private final TextUtil textUtil;
    private final SharedPreferencesRepository sharedPreferencesRepository;
    private WebView webView;
    private String currentLink;
    private String currentTitle;
    private long currentIdInProgress = -1;
    private boolean extractionInProgress;
    private long extractionStartedAtMs = 0;
    private int delayTime;
    private TtsPlayerListener ttsCallback;
    private TtsPlaylist ttsPlaylist;
    private long rateLimitUntilMs = 0;
    private volatile WebViewListener webViewCallback;
    private WebClient currentWebClient;
    private Date playlistDate;
    public final String delimiter = "--####--";
    private final List<Long> failedIds = new ArrayList<>();
    private final HashMap<Long, Integer> retryCountMap = new HashMap<>();
    private final int MAX_RETRIES = 3;
    private static final int MAX_HTML_BYTES = 500_000; // ~500KB: legitimate articles never exceed this
    private final HashSet<Long> feedsRequiringWebView = new HashSet<>();
    private final Map<Long, String> feedLanguageCache = new HashMap<>();

    private final Handler watchdogHandler = new Handler(Looper.getMainLooper());
    private final TranslationRepository translationRepository;
    private Runnable watchdogRunnable;
    private int loadCounter = 0;
    private final Object aiLock = new Object();
    private long webViewSafeId = -1;

    @SuppressLint("SetJavaScriptEnabled")
    @Inject
    public TtsExtractor(@ApplicationContext Context context, TtsPlaylist ttsPlaylist, EntryRepository entryRepository, FeedRepository feedRepository, PlaylistRepository playlistRepository, TextUtil textUtil, SharedPreferencesRepository sharedPreferencesRepository, TranslationRepository translationRepository) {
        this.context = context;
        this.ttsPlaylist = ttsPlaylist;
        this.entryRepository = entryRepository;
        this.feedRepository = feedRepository;
        this.playlistRepository = playlistRepository;
        this.textUtil = textUtil;
        this.sharedPreferencesRepository = sharedPreferencesRepository;
        this.translationRepository = translationRepository;
        initWebView();
    }

    private void throttleGroqRequest() {
        try { Thread.sleep(3000); } catch (InterruptedException ignored) {}
    }

    private void initWebView() {
        ContextCompat.getMainExecutor(context).execute(() -> {
            // Cancel all pending callbacks from the old WebClient before destroying WebView
            if (currentWebClient != null) {
                currentWebClient.cancelPending();
                currentWebClient = null;
            }
            if (webView != null) {
                webView.destroy();
            }
            webView = new WebView(context);
            CookieManager.getInstance().setAcceptCookie(true);
            CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true);
            currentWebClient = new WebClient();
            webView.setWebViewClient(currentWebClient);
            webView.getSettings().setJavaScriptEnabled(true);
            webView.getSettings().setDomStorageEnabled(true);
            Log.d(TAG, "WebView Engine Re-Initialized.");
        });
    }

    private void extractWithHttp(Entry entry) {
        startWatchdog(30000);

        new Thread(() -> {
            HttpURLConnection connection = null;
            try {
                java.net.URL url = new java.net.URL(entry.getLink());
                connection = (HttpURLConnection) url.openConnection();
                connection.setInstanceFollowRedirects(false);
                connection.setRequestMethod("GET");
                connection.setConnectTimeout(30000);
                connection.setReadTimeout(30000);
                connection.connect();

                int responseCode = connection.getResponseCode();
                if (responseCode != HttpURLConnection.HTTP_OK) {
                    Log.e(TAG, "HTTP Error " + responseCode + " for URL: " + entry.getLink());
                    int attempts = retryCountMap.getOrDefault(entry.getId(), 0) + 1;
                    retryCountMap.put(entry.getId(), attempts);
                    if (attempts >= MAX_RETRIES) {
                        Log.e("PIPELINE_TRACE", "❌ HTTP HARD FAIL after " + attempts + " attempts, ID=" + entry.getId());
                        retryCountMap.remove(entry.getId());
                        entryRepository.updateContent("FAILED", currentIdInProgress);
                        // Clear the currentReadingEntryId so getEmptyContentEntry() stops
                        // prioritising this permanently-failed entry on next app launch.
                        long readingId = sharedPreferencesRepository.getCurrentReadingEntryId();
                        if (readingId == entry.getId()) {
                            sharedPreferencesRepository.setCurrentReadingEntryId(-1);
                        }
                    }
                    resetFlagsAndContinue();
                    return;
                }

                BufferedReader reader = new BufferedReader(new InputStreamReader(connection.getInputStream()));
                StringBuilder htmlBuilder = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    htmlBuilder.append(line);
                }
                reader.close();

                String html = htmlBuilder.toString();
                Log.e("HTML_SIZE", "HTTP HTML length = " + html.length() + " for ID=" + entry.getId());

                // Guard: Readability4J's debug logging calls outerHtml() on every DOM node.
                // On very large pages (homepages, login walls from redirects) this causes OOM.
                // Cap at 500KB — legitimate news articles are never larger than this.
                final int MAX_HTML_BYTES = 500_000;
                if (html.length() > MAX_HTML_BYTES) {
                    Log.e("PIPELINE_TRACE", "⚠️ HTML too large (" + html.length() + " chars) — skipping Readability4J for ID=" + entry.getId());
                    recordFailure(entry.getId());
                    resetFlagsAndContinue();
                    return;
                }

                Readability4JExtended readability4J = new Readability4JExtended(entry.getLink(), html);
                Article article = readability4J.parse();

                if (article.getContentWithUtf8Encoding() != null) {
                    Document doc = Jsoup.parse(article.getContentWithUtf8Encoding());
                    doc.select("h1").remove();
                    doc.select("img").attr("style", "border-radius: 5px; max-width: 100%; max-height: 600px; height: auto; width: auto; object-fit: contain; margin-left:0");
                    doc.select("figure").attr("style", "width: 100%; max-height: 650px; overflow: hidden; margin: 1em 0; margin-left:0");
                    doc.select("iframe").attr("style", "width: 100%; margin-left:0");

                    StringBuilder contentCollector = new StringBuilder();
                    List<String> tags = Arrays.asList("h2", "h3", "h4", "h5", "h6", "p", "td", "pre", "th", "li", "figcaption", "blockquote", "section");
                    for (Element element : doc.getAllElements()) {
                        if (tags.contains(element.tagName())) {
                            boolean hasTagChild = false;
                            for (Element child : element.children()) if (tags.contains(child.tagName())) hasTagChild = true;
                            if (!hasTagChild) {
                                String text = element.text().trim();
                                if (text.length() > 1) {
                                    if (contentCollector.length() > 0) contentCollector.append(delimiter);
                                    contentCollector.append(text);
                                } else element.remove();
                            }
                        }
                    }
                    String finalFullText = contentCollector.toString();
                    Log.e("CONTENT_DEBUG", "Entry=" + entry.getId() + " contentLength=" + finalFullText.length() + " first200=" + finalFullText.substring(0, Math.min(200, finalFullText.length())));

                    boolean isJunk = finalFullText.length() < 200
                            || finalFullText.toLowerCase().contains("please enable javascript")
                            || finalFullText.toLowerCase().contains("co. no.");

                    if (isJunk) {
                        com.adriana.newscompanion.data.feed.Feed junkFeed = feedRepository.getFeedById(entry.getFeedId());
                        if (junkFeed != null) {
                            feedsRequiringWebView.add(junkFeed.getId());
                            // Persist the flag so the WebView path is used after app restarts.
                            // isScrapedFeed=true means this feed requires WebView extraction.
                            if (!junkFeed.isRequiresWebViewExtraction()) {
                                junkFeed.setRequiresWebViewExtraction(true);
                                feedRepository.update(junkFeed);
                                Log.d(TAG, "Feed " + junkFeed.getId() + " flagged as requiring WebView — persisted to DB");
                            }
                        }
                        recordFailure(currentIdInProgress);
                    } else {
                        String contentWithTitle = currentTitle + delimiter + finalFullText;
                        if (currentIdInProgress == -1) {
                            return;
                        }

                        long safeId = entry.getId();

                        entryRepository.updateOriginalHtml(doc.html(), safeId);
                        entryRepository.updateHtml(doc.html(), safeId);
                        entryRepository.updateContent(contentWithTitle, safeId);
                        webViewExpectedUrl = null;
                        // AI pipeline NOT triggered here — only triggered when user opens an article
                    }
                } else {
                    recordFailure(currentIdInProgress);
                }
            } catch (Exception e) {
                Log.e(TAG, "HTTP extraction error for ID " + currentIdInProgress + ": " + e.getMessage());
                recordFailure(currentIdInProgress);
            } finally {
                if (connection != null) {
                    connection.disconnect();
                }
                cancelWatchdog();
                if (webViewCallback != null) {
                    webViewCallback.finishedSetup();
                    webViewCallback = null;
                }
                resetFlagsAndContinue();
            }
        }).start();
    }

    private void extractWithWebView(Entry entry) {
        webViewSafeId = entry.getId();
        webViewExpectedUrl = entry.getLink();
        // AFTER:
        String cookie = android.webkit.CookieManager.getInstance().getCookie(entry.getLink());

// In release APKs, CookieManager may return null even after login.
// Fall back to the cookie saved in SharedPreferences by WebViewActivity.
        if (cookie == null || cookie.isEmpty()) {
            try {
                java.net.URL parsedUrl = new java.net.URL(entry.getLink());
                String domain = parsedUrl.getProtocol() + "://" + parsedUrl.getHost();
                cookie = sharedPreferencesRepository.getSavedCookie(domain);
                Log.w(TAG, "CookieManager returned null, using SharedPreferences cookie for: " + domain);

                // Re-inject into CookieManager so the WebView can use it
                if (cookie != null && !cookie.isEmpty()) {
                    CookieManager cm = CookieManager.getInstance();
                    for (String c : cookie.split(";")) {
                        cm.setCookie(entry.getLink(), c.trim());
                    }
                    cm.flush();
                }
            } catch (Exception e) {
                Log.e(TAG, "Cookie fallback failed: " + e.getMessage());
            }
        }
        Log.e("COOKIE_BEFORE_LOAD", "Cookie = " +
                CookieManager.getInstance().getCookie(entry.getLink()));

        // Capture final value AFTER all reassignment is done — required for lambda
        final String finalCookie = cookie;

        ContextCompat.getMainExecutor(context).execute(() -> {

            String url = entry.getLink();

            Log.e("COOKIE_FORCE", "Applying cookie to WebView: " + finalCookie);

            if (finalCookie != null) {
                CookieManager cookieManager = CookieManager.getInstance();
                cookieManager.setCookie(url, finalCookie);
                cookieManager.flush();
            }

            Map<String, String> headers = new HashMap<>();
            if (finalCookie != null) {
                headers.put("Cookie", finalCookie);
            }
            headers.put("User-Agent", webView.getSettings().getUserAgentString());
            headers.put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
            headers.put("Accept-Language", "en-US,en;q=0.9");
            headers.put("Connection", "keep-alive");

            // Delay loadUrl by 300ms to give CookieManager.flush() time to persist
            // This is the fix for inconsistent authenticated extraction
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                Log.e("LOAD_DEBUG", "Loading URL=" + url + " cookieForUrl=" + android.webkit.CookieManager.getInstance().getCookie(url));
                webView.loadUrl(url, headers);
            }, 300);
        });
        startWatchdog(45000);
    }

    public void extractAllEntries() {
        if (extractionInProgress) {
            long elapsed = System.currentTimeMillis() - extractionStartedAtMs;
            if (elapsed < 60_000) return; // genuinely still running, let it finish
            Log.e(TAG, "⚠️ Extraction stuck for " + elapsed + "ms — force resetting");
            extractionInProgress = false;
            currentIdInProgress = -1;
        }

        if (loadCounter >= 100) {
            Log.d(TAG, "Recycling WebView engine...");
            loadCounter = 0;
            initWebView();
            new Handler(Looper.getMainLooper()).postDelayed(this::extractAllEntries, 3000);
            return;
        }

        Entry entry;
        extractionInProgress = false;
        currentIdInProgress = -1;

        while (true) {
            entry = entryRepository.getEmptyContentEntry();
            if (entry != null) {
                Log.e("DB_DEBUG", "ENTRY FOUND → ID=" + entry.getId()
                        + " | content=" + entry.getContent()
                        + " | html=" + entry.getHtml()
                        + " | originalHtml=" + entry.getOriginalHtml());
            } else {
                Log.e("DB_DEBUG", "❌ entry = NULL (NO EMPTY ENTRY FOUND)");
            } if (entry == null) {
                Log.e("PROOF", "❌ NO ENTRY FOUND (queue empty)");
                // AI pipeline is NOT auto-started here — triggered only on article open
                return;
            }

            int attempts = retryCountMap.getOrDefault(entry.getId(), 0);

            if (attempts >= MAX_RETRIES) {
                Log.e("PIPELINE_TRACE", "❌ HARD SKIP ID: " + entry.getId());

                retryCountMap.remove(entry.getId());

                entryRepository.updateContent("FAILED", entry.getId());

                continue;
            }
            break;
        }

        Log.e("PROOF", "STEP 2: ENTRY FOUND ID = " + entry.getId());

        extractionInProgress = true;
        extractionStartedAtMs = System.currentTimeMillis();
        currentIdInProgress = entry.getId();
        Log.e("PIPELINE_TRACE", "🚀 START EXTRACTION ID = " + currentIdInProgress);

        currentLink = entry.getLink();
        currentTitle = entry.getTitle();

        delayTime = feedRepository.getDelayTimeById(entry.getFeedId());
        if (delayTime <= 0) delayTime = 3;

        Log.e("DELAY_DEBUG", "delayTime = " + delayTime + " for ID = " + entry.getId());

        loadCounter++;

        com.adriana.newscompanion.data.feed.Feed feed = feedRepository.getFeedById(entry.getFeedId());

        Log.e("ROUTER_DEBUG", "Entry=" + entry.getId() + " feedNull=" + (feed==null) + " requiresLogin=" + (feed!=null && feed.isRequiresLogin()) + " isAuthenticated=" + (feed!=null && feed.isAuthenticated()) + " authStatus=" + (feed!=null ? feed.getAuthStatus() : "N/A") + " isSessionExpired=" + (feed!=null && feed.isSessionExpired()));

        if (feed != null && feed.isRequiresLogin() && feed.isSessionExpired()) {
            // Session is confirmed expired — skip silently, do NOT mark FAILED
            // Entry stays with null content and will be re-attempted after user re-logs in
            Log.w(TAG, "Skipping entry " + entry.getId() + " — session expired for: " + feed.getTitle());
            resetFlagsAndContinue();
            return;
        }
        else if (feed != null && feed.isAuthenticated()) {
            Log.e("AUTH_DEBUG", "Feed authenticated, using WebView extraction");
            extractWithWebView(entry);
        }
        else if (feed != null && (feedsRequiringWebView.contains(feed.getId()) || feed.isRequiresWebViewExtraction() || feed.isScrapedFeed())) {
            // isScrapedFeed persists across restarts; feedsRequiringWebView is session-only backup
            feedsRequiringWebView.add(feed.getId()); // warm the in-memory set too
            extractWithWebView(entry);
        }
        else {
            extractWithHttp(entry);
        }
    }

    private void startWatchdog(long timeout) {
        cancelWatchdog();
        watchdogRunnable = () -> {
            if (extractionInProgress) {
                Log.e(TAG, "!!! WATCHDOG TIMEOUT !!! ID: " + currentIdInProgress + ". Skipping.");
                recordFailure(currentIdInProgress);
                resetFlagsAndContinue();
            }
        };
        watchdogHandler.postDelayed(watchdogRunnable, timeout);
    }

    private void cancelWatchdog() {
        if (watchdogRunnable != null) {
            watchdogHandler.removeCallbacks(watchdogRunnable);
            watchdogRunnable = null;
        }
    }

    private void resetFlagsAndContinue() {
        currentIdInProgress = -1;
        extractionInProgress = false;
        extractionStartedAtMs = 0; // clear timestamp so stuck-check works cleanly next time
        new Handler(Looper.getMainLooper()).post(this::extractAllEntries);
    }

    private void recordFailure(long entryId) {
        int attempts = retryCountMap.getOrDefault(entryId, 0) + 1;
        retryCountMap.put(entryId, attempts);
        Log.e("PIPELINE_TRACE", "⚠️ Extraction failure #" + attempts + " for ID=" + entryId);
    }

    public synchronized String ensureFeedLanguageDetected(long feedId) {
        try {
            com.adriana.newscompanion.data.feed.Feed feed = feedRepository.getFeedById(feedId);
            
            if (feed == null) {
                Log.e(TAG, "Feed not found for ID: " + feedId);
                return "en"; // Fallback to English
            }
            
            String feedLanguage = feed.getLanguage();

            // Check in-memory cache first (content-detected this session)
            if (feedLanguageCache.containsKey(feedId)) {
                return feedLanguageCache.get(feedId);
            }
            
            // Language not set, need to detect it
            Log.d(TAG, "Detecting language for feed: " + feed.getTitle());
            
            // Get a sample entry from this feed to detect language
            Entry sampleEntry = entryRepository.getFirstEntryByFeedId(feedId);
            
            if (sampleEntry == null || sampleEntry.getContent() == null || sampleEntry.getContent().isEmpty()) {
                Log.w(TAG, "No content available for language detection, defaulting to 'en'");
                feed.setLanguage("en");
                feedRepository.update(feed);
                feedLanguageCache.put(feedId, "en");
                return "en";
            }
            
            // Use the first 500 characters for language detection
            String sampleText = sampleEntry.getContent();
            if (sampleText.length() > 500) {
                sampleText = sampleText.substring(0, 500);
            }
            
            // Detect language synchronously (blocking call)
            String detectedLanguage = textUtil.identifyLanguageRx(sampleText)
                    .blockingGet();
            
            if (detectedLanguage != null && !detectedLanguage.equalsIgnoreCase("und")) {
                // Save the detected language to the feed
                feed.setLanguage(detectedLanguage);
                feedRepository.update(feed);
                feedLanguageCache.put(feedId, detectedLanguage);
                Log.d(TAG, "Detected and saved language '" + detectedLanguage + "' for feed: " + feed.getTitle());
                return detectedLanguage;
            } else {
                // Fallback to English if detection fails
                feed.setLanguage("en");
                feedRepository.update(feed);
                Log.d(TAG, "Language detection failed for feed: " + feed.getTitle() + ", defaulting to 'en'");
                return "en";
            }
            
        } catch (Exception e) {
            Log.e(TAG, "Error detecting language for feed ID " + feedId + ": " + e.getMessage(), e);
            return "en"; // Fallback to English on error
        }
    }

    public void setCallback(TtsPlayerListener callback) { this.ttsCallback = callback; }
    public void setCallback(WebViewListener callback) { this.webViewCallback = callback; }

    public void prioritize() {
        Log.e("ENTRY_POINT", "prioritize CALLED");
        // Run off the main thread. This method is called synchronously from
        // WebViewActivity.onCreate() on every fresh activity instance — the DB
        // writes (clearPriority/updatePriority) and extractAllEntries()'s
        // while(true) DB-polling loop were all blocking the main thread, which
        // is the confirmed cause of the white-screen-then-crash on repeated
        // open/back/open cycles.
        new Thread(() -> {
            Date newPlaylistDate = playlistRepository.getLatestPlaylistCreatedDate();
            if (playlistDate == null || !playlistDate.equals(newPlaylistDate)) {
                playlistDate = newPlaylistDate;
                entryRepository.clearPriority();
                String raw = playlistRepository.getLatestPlaylist();

                if (raw == null || raw.isEmpty()) {
                    Log.e("SAFE_GUARD", "⚠️ No playlist yet → skip prioritize()");
                    return;
                }

                List<Long> playlist = stringToLongList(raw);
                long lastId = entryRepository.getLastVisitedEntryId();
                if (aiInProgress.get()) {
                    Log.e("PRIORITY", "AI in progress — priority order updated, will take effect next cycle");
                }
                int index = playlist.indexOf(lastId);
                int priority = 1;
                entryRepository.updatePriority(priority, lastId);
                while (index + 1 < playlist.size()) {
                    index++;
                    priority++;
                    entryRepository.updatePriority(priority, playlist.get(index));
                }
            }
            extractAllEntries();
        }).start();
    }

    public void prioritizeEntry(long entryId) {
        Log.e("PRIORITY", "🎯 User clicked entry ID=" + entryId + " → moving to front of queue");
        new Thread(() -> {
            // Boost ALL other unextracted articles so the clicked one sorts first
            entryRepository.updateAllUnextractedPriority(999);
            // updatePriority only fires if content IS NULL (extraction queue)
            entryRepository.updatePriority(1, entryId);
            // updatePriorityUnconditional fires regardless — covers AI queue (content already exists)
            entryRepository.updatePriorityUnconditional(1, entryId);
            // Save as current reading so extraction queue also respects it
            sharedPreferencesRepository.setCurrentReadingEntryId(entryId);
            restartPipelineRequested = true;
            Log.e("PRIORITY", "✅ Priority=1 set for ID=" + entryId + " (extraction + AI queues)");
        }).start();
    }

    private void sleepIfRateLimited(Exception e) {
        String error = e.toString();
        if (error.contains("429") || error.contains("rate limit") || error.contains("Rate limit")) {
            boolean isDaily = error.contains("tokens per day") || error.contains("TPD");
            if (isDaily) {
                Log.e("AI_RATE_LIMIT", "❌ Daily token limit hit");
                rateLimitUntilMs = Long.MAX_VALUE; // block until user resets
                if (webViewCallback != null) {
                    new Handler(Looper.getMainLooper()).post(() ->
                            webViewCallback.onAiRateLimitHit(true));
                }
            } else {
                Log.e("AI_RATE_LIMIT", "⏳ Per-minute limit hit — sleeping 60s");
                rateLimitUntilMs = System.currentTimeMillis() + 60000;
                if (webViewCallback != null) {
                    new Handler(Looper.getMainLooper()).post(() ->
                            webViewCallback.onAiRateLimitHit(false));
                }
                try { Thread.sleep(60000); } catch (InterruptedException ignored) {}
                rateLimitUntilMs = 0; // cooldown over — allow new requests
                Log.e("AI_RATE_LIMIT", "✅ Rate limit cooldown over — resuming");
            }
        } else {
            Log.e("AI_ERROR", "Non-rate-limit error: " + error);
        }
    }

    /**
     * Called when a user opens an article.
     * Processes current article immediately, then pre-processes next 3 in background.
     */
    public void processCurrentAndNext(long currentEntryId) {
        new Thread(() -> {
            entryRepository.updatePriorityUnconditional(100, currentEntryId);
            sharedPreferencesRepository.setCurrentReadingEntryId(currentEntryId);

            Log.e("SLIDING_WINDOW", "▶ processCurrentAndNext called for entryId=" + currentEntryId);

            String raw = playlistRepository.getLatestPlaylist();
            if (raw != null && !raw.isEmpty()) {
                List<Long> playlist = stringToLongList(raw);
                int index = playlist.indexOf(currentEntryId);

                Log.e("SLIDING_WINDOW", "  playlist size=" + playlist.size()
                        + " | indexOf(" + currentEntryId + ")=" + index
                        + " | playlist=" + raw);

                if (index < 0) {
                    Log.e("SLIDING_WINDOW", "  ❌ currentEntryId NOT FOUND in playlist — window cannot advance");
                }

                int priority = 101;
                int preloadCount = 0;
                while (index >= 0 && index + 1 < playlist.size() && preloadCount < 3) {
                    index++;
                    long nextId = playlist.get(index);
                    entryRepository.updatePriorityUnconditional(priority, nextId);
                    Log.e("SLIDING_WINDOW", "  → stamped entryId=" + nextId + " priority=" + priority);
                    priority++;
                    preloadCount++;
                }

                if (preloadCount == 0) {
                    Log.e("SLIDING_WINDOW", "  ❌ No articles stamped — currentEntryId is last in playlist or not found");
                }
            } else {
                Log.e("SLIDING_WINDOW", "  ❌ DB playlist is null or empty");
            }

            restartPipelineRequested = false;
            Log.e("SLIDING_WINDOW", "  aiInProgress=" + aiInProgress.get() + " → launching pipeline");

            if (!aiInProgress.compareAndSet(false, true)) {
                Log.e("SLIDING_WINDOW", "  ⚠ pipeline already running — scheduling 2s retry");
                new Handler(Looper.getMainLooper()).postDelayed(() ->
                        new Thread(TtsExtractor.this::runAiPipelineNow).start(), 2000);
            } else {
                aiInProgress.set(false);
                runAiPipelineNow();
            }
        }).start();
    }

    public class WebClient extends WebViewClient {
        private final Handler handler = new Handler(Looper.getMainLooper());
        private boolean destroyed = false;

        public void cancelPending() {
            destroyed = true;
            handler.removeCallbacksAndMessages(null);
        }
        private boolean extractionTriggered = false;

        private void checkContentReady(WebView view, int attempt) {
            if (destroyed) return;
            if (extractionTriggered) return;
            if (attempt > 12) {
                Log.e("WEBVIEW_FAIL", "❌ Gave up waiting → force extract");
                extractionTriggered = true;
                extractHtml(view);
                return;
            }

            view.evaluateJavascript(
                    "(function() {" +
                            "  var selectors = ['article','[class*=\"article-body\"]','[class*=\"article-content\"]','[class*=\"story-body\"]','[data-component=\"text-block\"]','main','[role=\"main\"]'];" +
                            "  for (var i = 0; i < selectors.length; i++) {" +
                            "    var el = document.querySelector(selectors[i]);" +
                            "    if (el && el.innerText.length > 400) return el.innerText.length;" +
                            "  }" +
                            "  var b = document.body ? document.body.innerText.length : 0;" +
                            "  return b > 1000 ? b : 0;" +
                            "})();",
                    result -> {
                        try {
                            int length = Integer.parseInt(result.replace("\"", "").trim());
                            if (length > 400) {
                                Log.e("WEBVIEW_READY", "✅ READY at attempt " + attempt + " → extract");
                                extractionTriggered = true;
                                extractHtml(view);
                            } else {
                                Log.e("WEBVIEW_WAIT", "⏳ retry " + attempt);
                                new Handler(Looper.getMainLooper())
                                        .postDelayed(() -> checkContentReady(view, attempt + 1), 500);
                            }
                        } catch (Exception e) {
                            new Handler(Looper.getMainLooper())
                                    .postDelayed(() -> checkContentReady(view, attempt + 1), 500);
                        }
                    }
            );
        }

        private void extractHtml(WebView view) {
            view.evaluateJavascript(
                    "(function() {return document.getElementsByTagName('html')[0].outerHTML;})();",
                    value -> {
                        JsonReader reader = new JsonReader(new StringReader(value));
                        reader.setLenient(true);
                        StringBuilder contentCollector = new StringBuilder();
                        try {
                            if (reader.peek() == JsonToken.STRING) {
                                String html = reader.nextString();

                                Log.e("HTML_SIZE", "WebView HTML length = " + (html != null ? html.length() : 0));
                                if (html != null) {
                                    if (html.length() > MAX_HTML_BYTES) {
                                        Log.e("PIPELINE_TRACE", "⚠️ WebView HTML too large (" + html.length() + " chars) — skipping Readability4J for ID=" + currentIdInProgress);
                                        recordFailure(currentIdInProgress);
                                        resetFlagsAndContinue();
                                        return;
                                    }
                                    Readability4JExtended readability4J = new Readability4JExtended(currentLink, html);
                                    Article article = readability4J.parse();
                                    if (article.getContentWithUtf8Encoding() != null) {
                                        Document doc = Jsoup.parse(article.getContentWithUtf8Encoding());
                                        doc.select("h1").remove();
                                        doc.select("img").attr("style", "border-radius: 5px; max-width: 100%; max-height: 600px; height: auto; width: auto; object-fit: contain; margin-left:0");
                                        doc.select("figure").attr("style", "width: 100%; max-height: 650px; overflow: hidden; margin: 1em 0; margin-left:0");
                                        doc.select("iframe").attr("style", "width: 100%; margin-left:0");

                                        List<String> tags = Arrays.asList("h2", "h3", "h4", "h5", "h6", "p", "td", "pre", "th", "li", "figcaption", "blockquote", "section");
                                        for (Element element : doc.getAllElements()) {
                                            if (tags.contains(element.tagName())) {
                                                boolean hasTagChild = false;
                                                for (Element child : element.children())
                                                    if (tags.contains(child.tagName()))
                                                        hasTagChild = true;
                                                if (!hasTagChild) {
                                                    String text = element.text().trim();
                                                    if (text.length() > 1) {
                                                        if (contentCollector.length() > 0)
                                                            contentCollector.append(delimiter);
                                                        contentCollector.append(text);
                                                    } else element.remove();
                                                }
                                            }
                                        }
                                        String finalFullText = contentCollector.toString();
                                        if (finalFullText.length() < 200) {
                                            // Parse RAW WebView html — NOT Readability4J doc
                                            org.jsoup.nodes.Document rawDoc = org.jsoup.Jsoup.parse(html);
                                            rawDoc.select("footer, nav, header, aside, script, style, "
                                                    + "[class*=footer], [class*=copyright], [class*=sidebar], "
                                                    + "[class*=related], [class*=ad], [id*=footer], "
                                                    + "[id*=copyright], [id*=sidebar]").remove();
                                            StringBuilder fallback = new StringBuilder();
                                            for (org.jsoup.nodes.Element el : rawDoc.select("p")) {
                                                String t = el.text().trim();
                                                if (t.length() > 35
                                                        && !t.contains("©")
                                                        && !t.toLowerCase().contains("copyright")
                                                        && !t.toLowerCase().contains("all rights reserved")
                                                        && !t.toLowerCase().contains("media prima")
                                                        && !t.toLowerCase().contains("co. no.")) {
                                                    if (fallback.length() > 0) fallback.append(delimiter);
                                                    fallback.append(t);
                                                }
                                            }
                                            if (fallback.length() > finalFullText.length()) {
                                                finalFullText = fallback.toString();
                                                Log.e("CONTENT_DEBUG", "✅ Raw fallback extracted " + finalFullText.length() + " chars");
                                            }
                                        }
                                        Log.e("CONTENT_DEBUG", "Entry=" + webViewSafeId + " contentLength=" + finalFullText.length() + " first200=" + finalFullText.substring(0, Math.min(200, finalFullText.length())));
                                        if (finalFullText.length() < 100 || finalFullText.toLowerCase().contains("please enable javascript")) {
                                            entryRepository.updateContent("FAILED", currentIdInProgress);
                                        } else {
                                            String contentWithTitle = currentTitle + delimiter + finalFullText;

                                            if (webViewSafeId == -1) {
                                                Log.e("SAFE_GUARD", "❌ WebView save skipped (invalid ID)");
                                                return;
                                            }

                                            entryRepository.updateOriginalHtml(doc.html(), webViewSafeId);
                                            entryRepository.updateHtml(doc.html(), webViewSafeId);
                                            entryRepository.updateContent(contentWithTitle, webViewSafeId);

                                            Log.e("PIPELINE_TRACE", "✅ CONTENT SAVED ID = " + currentIdInProgress);
                                            // AI pipeline NOT triggered here — only triggered when user opens an article
                                        }
                                    }
                                }
                            }
                        } catch (Exception e) {
                            recordFailure(currentIdInProgress);
                        } finally {
                            extractionTriggered = false;
                            cancelWatchdog();
                            if (webViewCallback != null) {
                                webViewCallback.finishedSetup();
                                webViewCallback = null;
                            }
                            resetFlagsAndContinue();
                        }
                    }
            );
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, String url) {
            if (url == null) return false;

            Log.e("WEBVIEW_NAV", "Loading URL = " + url);

            return false;
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            super.onPageFinished(view, url);

            // ── NEW: detect redirect to login page ──────────────────────────────
            // This fires when the server silently redirects the background WebView
            // to a login page instead of the article. Without this, the extractor
            // reads login-page HTML, finds it too short, retries 3x, then marks
            // the entry FAILED (red). Now we detect and skip cleanly instead.
            if (webViewExpectedUrl != null) {

                Uri currentUri = Uri.parse(url);
                Uri expectedUri = Uri.parse(webViewExpectedUrl);

                String currentPath = currentUri.getPath();
                String expectedPath = expectedUri.getPath();

                boolean sameArticle =
                        currentPath != null &&
                                currentPath.equals(expectedPath);

                if (!sameArticle) {

                    boolean isLoginPage =
                            url.contains("login") ||
                                    url.contains("signin") ||
                                    url.contains("sign-in") ||
                                    url.contains("/auth") ||
                                    url.contains("account/login");

                    if (isLoginPage) {
                        Log.e(TAG, "extractWithWebView: redirected to login page → marking session expired. URL=" + url);

                        long safeId = webViewSafeId;

                        Entry currentEntry = entryRepository.getEntryById(safeId);

                        if (currentEntry != null) {
                            Feed feed = feedRepository.getFeedById(currentEntry.getFeedId());

                            if (feed != null) {
                                feedRepository.markSessionExpired(feed.getId());
                            }
                        }

                        cancelWatchdog();
                        resetFlagsAndContinue();
                        return;
                    }

                    Log.e("WEBVIEW_DEBUG",
                            "❌ REAL MISMATCH URL = " + url +
                                    " | expected = " + webViewExpectedUrl);

                    return;
                }
            }

            if (extractionInProgress) {
                Log.e("WEBVIEW_DEBUG", "onPageFinished URL = " + url + " | currentId = " + currentIdInProgress);
                handler.postDelayed(() -> checkContentReady(view, 0), 800);
            }
            Log.e(TAG, "🌐 WebView finished loading: " + url);
        }
    }

    public List<Long> stringToLongList(String genreIds) {
        List<Long> list = new ArrayList<>();

        if (genreIds == null || genreIds.isEmpty()) {
            Log.e("SAFE_GUARD", "⚠️ playlist is null or empty");
            return list;
        }

        String[] array = genreIds.split(",");

        for (String s : array) {
            if (!s.isEmpty()) list.add(Long.parseLong(s));
        }

        return list;
    }

    public boolean isLocked() { return isLockedByTtsPlayer; }

    public void runAiPipelineNow() {
        Log.e("SLIDING_WINDOW", "runAiPipelineNow called | aiInProgress=" + aiInProgress.get()
                + " | rateLimited=" + (System.currentTimeMillis() < rateLimitUntilMs));
        if (!aiInProgress.compareAndSet(false, true)) return;
        if (System.currentTimeMillis() < rateLimitUntilMs) {
            Log.e("AI_RATE_LIMIT", "⏳ Still in rate limit cooldown — skipping");
            aiInProgress.set(false);  // ← release the lock so we can retry later
            return;
        }
        new Thread(() -> {
            synchronized (aiLock) {
                try {
                    while (true) {
                        if (restartPipelineRequested) {
                            Log.e("PRIORITY", "🔄 Restarting AI pipeline for prioritized article");

                            restartPipelineRequested = false;

                            break;
                        }
                        boolean doSummarize = sharedPreferencesRepository.isSummarizationEnabled();
                        boolean doTranslate = sharedPreferencesRepository.getAutoTranslate();
                        boolean doClean = sharedPreferencesRepository.isAiCleaningEnabled();

                        final String currentLang = sharedPreferencesRepository.getDefaultTranslationLanguage();

                        long currentReadingId =
                                sharedPreferencesRepository.getCurrentReadingEntryId();

                        Entry entry = entryRepository.getNextEntryForAiProcessing(
                                currentReadingId,
                                doSummarize,
                                doClean,
                                doTranslate
                        );
                        Log.e("SLIDING_WINDOW", "  SQL result: entry=" + (entry == null ? "NULL" : entry.getId())
                                + " | currentReadingId=" + currentReadingId
                                + " | summarize=" + doSummarize + " clean=" + doClean + " translate=" + doTranslate);

                        if (entry == null) {
                            Log.e("AI_PIPELINE", "No work → EXIT thread");
                            break;
                        }

                        // Per-feed override: if feed has explicit setting, use it; otherwise keep global
                        Feed entryFeed = feedRepository.getFeedById(entry.getFeedId());
                        if (entryFeed != null) {
                            if (entryFeed.getFeedSummarizeEnabled() != null)
                                doSummarize = entryFeed.getFeedSummarizeEnabled() == 1;
                            if (entryFeed.getFeedTranslateEnabled() != null)
                                doTranslate = entryFeed.getFeedTranslateEnabled() == 1;
                        }

                        // If per-feed overrides disabled all remaining work, mark flags done so this
                        // entry is never selected again by the global query
                        boolean needsClean = doClean && !entry.isAiCleaned();
                        boolean needsSummarize = doSummarize && !entry.isAiSummarized();
                        boolean needsTranslate = doTranslate && (entry.getTranslated() == null || entry.getTranslated().isEmpty());
                        boolean isCurrentArticle = (entry.getId() == currentReadingId);
                        if (!needsClean && !needsSummarize && !needsTranslate) {
                            Log.d("AI_PIPELINE", "Per-feed overrides disable all work for entry ID=" + entry.getId() + " — marking done");
                            if (!entry.isAiCleaned()) entryRepository.markAsAiCleaned(entry.getId());
                            if (!entry.isAiSummarized()) entryRepository.markAsAiSummarized(entry.getId(), false);
                            if (entry.getTranslated() == null || entry.getTranslated().isEmpty()) {
                                // Per-feed translate=OFF. Write a single-space sentinel so the SQL condition
                                // (:translateEnabled=1 AND (translated IS NULL OR translated='')) is false
                                // for this entry going forward. The display layer never shows this because
                                // effectiveTranslateEnabled=false for this feed.
                                entryRepository.updateTranslated(" ", entry.getId());
                            }
                            final WebViewListener cb935 = webViewCallback;
                            if (cb935 != null) {
                                long readingId = sharedPreferencesRepository.getCurrentReadingEntryId();
                                if (entry.getId() == readingId) {
                                    new Handler(Looper.getMainLooper()).post(() -> {
                                        if (cb935 == webViewCallback) cb935.finishedSetup();
                                    });
                                }
                            }
                            continue;
                        }

                        if (entry.getContent() == null
                                || entry.getContent().isEmpty()
                                || "FAILED".equals(entry.getContent())) {
                            Log.e("AI_SKIP", "Skipping bad entry ID = " + entry.getId()
                                    + " — content=" + entry.getContent() + " — breaking pipeline");
                            // Do NOT use continue here. Nothing is written to DB, so the SQL returns
                            // the same entry on the next iteration, creating an infinite busy loop.
                            // Break out entirely. The pipeline will be re-triggered when the user
                            // opens a valid article.
                            break;
                        }

                        String html;

                        if (entry.isAiCleaned() && entry.getHtml() != null) {
                            html = entry.getHtml();
                        } else {
                            html = entry.getOriginalHtml();
                        }
                        if (html == null || html.isEmpty()) continue;
                        int length = html.length();

                        String plainText = textUtil.extractHtmlContent(html, delimiter);

                        String text = plainText;

                        String htmlForTranslation = html;
                        boolean summaryFailed = false;
                        boolean summaryWritten = false;
                        if (doSummarize) {
                            // Check if existing summary is stale due to a language change
                            String existingSummaryLang = entry.getTargetTranslationLanguage();
                            boolean isSummaryStale = existingSummaryLang != null
                                    && !existingSummaryLang.equalsIgnoreCase(currentLang)
                                    && entry.isAiSummarized();
                            if (isSummaryStale) {
                                entryRepository.updateSummary(null, entry.getId());
                                Log.w("AI_PIPELINE", "Clearing stale summary for ID=" + entry.getId()
                                        + " (was " + existingSummaryLang + ", now " + currentLang + ")");
                            }
                            try {
                                if (entry.getSummary() == null || entry.getSummary().trim().isEmpty()) {
                                    String result = translationRepository.summarizeText(
                                            text,
                                            sharedPreferencesRepository.getAiSummaryLength(),
                                            currentLang
                                    ).blockingGet();

                                    if (result != null && !result.isEmpty()
                                            && !result.startsWith("SUMMARY_FAILED")
                                            && !result.startsWith("Error:")) {

                                        int failCount = entry.getAiValidationFailCount();
                                        boolean languageValid = OutputValidator.isValidOutput(result, currentLang, null);

                                        if (languageValid || failCount >= 2) {
                                            // Valid output, OR 3rd attempt — accept regardless (low-confidence fallback)
                                            if (!languageValid) {
                                                Log.w("AI_VALIDATION", "⚠️ Accepting low-confidence summary after "
                                                        + (failCount + 1) + " failures, ID=" + entry.getId());
                                            }
                                            entryRepository.updateSummary(result, entry.getId());
                                            entryRepository.updateTargetTranslationLanguage(currentLang, entry.getId());
                                            entryRepository.resetAiValidationFailCount(entry.getId());
                                            summaryWritten = true;
                                        } else {
                                            Log.w("AI_VALIDATION", "❌ Summary language mismatch — not saving. "
                                                    + "Fail count=" + (failCount + 1) + " ID=" + entry.getId());
                                            entryRepository.incrementAiValidationFailCount(entry.getId());
                                            // summaryWritten stays false — pipeline will retry naturally
                                        }
                                    }
                                }

                                // Title translation is handled in the doTranslate block below — removed duplicate here

                            } catch (Exception e) {
                                summaryFailed = true;
                                sleepIfRateLimited(e);
                                String msg = e.toString();
                                if (!msg.contains("429") && !msg.contains("rate") && !msg.contains("Rate")) {
                                    try { Thread.sleep(5000); } catch (InterruptedException ignored) {}
                                }
                            }

                            if (summaryWritten) {
                                entryRepository.markAsAiSummarized(entry.getId(), false);

                                // Translate title immediately after summary
                                String feedLang = ensureFeedLanguageDetected(entry.getFeedId());
                                String feedLangBaseForTitle = feedLang.contains("-") ? feedLang.split("-")[0].toLowerCase() : feedLang.toLowerCase();
                                String currentLangBaseForTitle = currentLang.contains("-") ? currentLang.split("-")[0].toLowerCase() : currentLang.toLowerCase();
                                if (!currentLangBaseForTitle.equals(feedLangBaseForTitle)
                                        && (entry.getTranslatedTitle() == null || entry.getTranslatedTitle().isEmpty())) {
                                    try {
                                        throttleGroqRequest();
                                        String translatedTitle = translationRepository.translateText(
                                                entry.getTitle(), feedLang, currentLang
                                        ).blockingGet();
                                        if (translatedTitle != null && !translatedTitle.isEmpty()) {
                                            if (OutputValidator.isValidTitle(translatedTitle, entry.getTitle(), currentLang)) {
                                                entryRepository.updateTranslatedTitle(translatedTitle, entry.getId());
                                                Log.d("AI_PIPELINE", "✅ Title translated after summary, ID=" + entry.getId());
                                            } else {
                                                Log.w("AI_VALIDATION", "❌ Title translation invalid — not saving, ID=" + entry.getId());
                                                // translatedTitle stays null in DB — next pipeline run retries
                                            }
                                        }
                                    } catch (Exception titleEx) {
                                        Log.w("AI_PIPELINE", "Title translate after summary failed: " + titleEx.getMessage());
                                        String titleErrMsg = titleEx.toString();
                                        if (titleErrMsg.contains("429") || titleErrMsg.contains("rate") || titleErrMsg.contains("Rate")) {
                                            summaryFailed = true;
                                            sleepIfRateLimited(titleEx);
                                        }
                                    }
                                }
                            } else {
                                Log.w("AI_PIPELINE", "⚠️ Summary not written for ID=" + entry.getId());
                            }
                            entry = entryRepository.getEntryById(entry.getId());
                        }

                        throttleGroqRequest();

                        // CLEAN
                        if (doClean && isCurrentArticle && !summaryFailed) {
                            try {
                                String cleanedHtml = translationRepository
                                        .cleanArticleHtml(html)
                                        .blockingGet();

                                if (cleanedHtml != null && !cleanedHtml.isEmpty()
                                        && cleanedHtml.contains("<p") && cleanedHtml.contains("</p>")) {

                                    // Re-apply image sizing constraints stripped by the AI model
                                    org.jsoup.nodes.Document cleanedDoc = org.jsoup.Jsoup.parse(cleanedHtml);
                                    cleanedDoc.select("img").attr("style",
                                            "border-radius: 5px; max-width: 100%; max-height: 600px; " +
                                                    "height: auto; width: auto; object-fit: contain; margin-left:0");
                                    cleanedDoc.select("figure").attr("style",
                                            "width: 100%; max-height: 650px; overflow: hidden; margin: 1em 0; margin-left:0");
                                    String restyledHtml = cleanedDoc.body().html();

                                    // ── GARBAGE BLOCK CHECK ──────────────────────────────────
                                    // Count blocks that contain known social-media/navigation phrases.
                                    // If 3 or more are found, the cleaning output is rejected.
                                    int garbageBlockCount = 0;
                                    String[] garbagePhrases = {
                                            "follow us", "share this", "subscribe",
                                            "click here", "facebook", "twitter",
                                            "instagram", "whatsapp", "like us",
                                            "follow on", "share on", "beritahu kami",
                                            "ikuti kami", "kongsi"
                                    };
                                    for (org.jsoup.nodes.Element block : cleanedDoc.select("p, h1, h2, h3")) {
                                        String blockText = block.text().toLowerCase();
                                        for (String phrase : garbagePhrases) {
                                            if (blockText.contains(phrase)) {
                                                garbageBlockCount++;
                                                break;
                                            }
                                        }
                                    }
                                    boolean hasGarbage = garbageBlockCount >= 3;
                                    // ── END GARBAGE BLOCK CHECK ──────────────────────────────

                                    if (!hasGarbage) {
                                        entryRepository.updateHtml(restyledHtml, entry.getId());
                                        String cleanedText = textUtil.extractHtmlContent(restyledHtml, delimiter);
                                        String finalContent = entry.getTitle() + delimiter + cleanedText;
                                        entryRepository.updateContent(finalContent, entry.getId());
                                        entryRepository.markAsAiCleaned(entry.getId());
                                        Log.d("CLEANING", "✅ HTML valid and restyled — marked as cleaned, ID=" + entry.getId());
                                    } else {
                                        Log.e("CLEANING", "❌ Garbage blocks detected (" + garbageBlockCount
                                                + ") — skipping updateHtml and markAsAiCleaned, ID=" + entry.getId());
                                        // isAiCleaned stays 0 — pipeline will retry on next run
                                    }

                                } else if (cleanedHtml != null && !cleanedHtml.isEmpty()) {
                                    Log.e("CLEANING", "❌ INVALID HTML — skipping updateHtml and markAsAiCleaned, ID=" + entry.getId());
                                    // isAiCleaned stays 0 — pipeline will retry on next run
                                }

                            } catch (Exception e) {
                                sleepIfRateLimited(e);
                                // For non-rate-limit failures, still back off briefly to avoid hammering
                                String msg = e.toString();
                                if (!msg.contains("429") && !msg.contains("rate") && !msg.contains("Rate")) {
                                    try { Thread.sleep(5000); } catch (InterruptedException ignored) {}
                                }
                            }
                        }
                        throttleGroqRequest();

                        if (doTranslate && isCurrentArticle && !summaryFailed) {
                            entry = entryRepository.getEntryById(entry.getId());

                            // use cleaned HTML if available, otherwise original
                            String htmlToTranslate = (entry.isAiCleaned() && entry.getHtml() != null
                                    && !entry.getHtml().isEmpty())
                                    ? entry.getHtml()
                                    : entry.getOriginalHtml();

                            String sourceLang = ensureFeedLanguageDetected(entry.getFeedId());

                            // Normalise both language codes to their base tag before comparing.
                            // Prevents "en" vs "en-US" or "en-GB" from triggering a no-op translation.
                            String sourceLangBase = sourceLang.contains("-") ? sourceLang.split("-")[0].toLowerCase() : sourceLang.toLowerCase();
                            String targetLangBase = currentLang.contains("-") ? currentLang.split("-")[0].toLowerCase() : currentLang.toLowerCase();

                            if (sourceLangBase.equals(targetLangBase)) {
                                Log.d("AI_PIPELINE", "⏭ Skipping translation — source and target are same language: "
                                        + sourceLang + " ≈ " + currentLang + " for ID=" + entry.getId());
                                // Mark as translated with a space sentinel so this entry is not selected again.
                                // The display layer checks effectiveTranslateEnabled before showing the toggle.
                                entryRepository.updateTranslated(" ", entry.getId());
                                entryRepository.saveTranslationResult(entry.getId(), " ", entry.getTitle(), currentLang);
                            } else {
                                try {
                                    String translated = translationRepository.translateText(
                                            htmlToTranslate,
                                            sourceLang,
                                            currentLang
                                    ).blockingGet();

                                if (translated != null && !translated.isEmpty()) {

                                    int failCount = entry.getAiValidationFailCount();
                                    boolean translationValid = OutputValidator.isValidOutput(translated, currentLang, htmlToTranslate);

                                    if (translationValid || failCount >= 2) {
                                        if (!translationValid) {
                                            Log.w("AI_VALIDATION", "⚠️ Accepting low-confidence translation after "
                                                    + (failCount + 1) + " failures, ID=" + entry.getId());
                                        }
                                        throttleGroqRequest();
                                        String translatedTitle = translationRepository.translateText(
                                                entry.getTitle(), sourceLang, currentLang
                                        ).blockingGet();
                                        entryRepository.saveTranslationResult(
                                                entry.getId(), translated, translatedTitle, currentLang
                                        );
                                        entryRepository.resetAiValidationFailCount(entry.getId());
                                        Log.d("AI_VALIDATION", "✅ Translation saved, ID=" + entry.getId());
                                    } else {
                                        Log.w("AI_VALIDATION", "❌ Translation language mismatch — not saving. "
                                                + "Fail count=" + (failCount + 1) + " ID=" + entry.getId());
                                        entryRepository.incrementAiValidationFailCount(entry.getId());
                                        // translated stays NULL — SQL condition retries this entry next run
                                    }
                                }

                            } catch (Exception e) {
                                    sleepIfRateLimited(e);
                                    // For non-rate-limit failures, still back off briefly to avoid hammering
                                    String msg = e.toString();
                                    if (!msg.contains("429") && !msg.contains("rate") && !msg.contains("Rate")) {
                                        try {
                                            Thread.sleep(5000);
                                        } catch (InterruptedException ignored) {
                                        }
                                    }
                                }
                            }
                        }

                        entry = entryRepository.getEntryById(entry.getId());

                        final WebViewListener cb1201 = webViewCallback;
                        if (cb1201 != null) {
                            long readingId = sharedPreferencesRepository.getCurrentReadingEntryId();
                            if (entry.getId() == readingId) {
                                new Handler(Looper.getMainLooper()).post(() -> {
                                    if (cb1201 != webViewCallback) return;
                                    if (cb1201 instanceof WebViewActivity) {
                                        ((WebViewActivity) cb1201).setAiJustCompleted(true);
                                    }
                                    cb1201.finishedSetup();
                                });
                            }
                        }

                        Log.e("DEBUG_AI", "AFTER UPDATE ID = " + entry.getId()
                                + " | clean=" + entry.isAiCleaned()
                                + " | summary=" + entry.isAiSummarized()
                                + " | translated=" + entry.getTranslated());
                    }
                } catch (Exception e) {
                    Log.e("PIPELINE_TRACE", "Direct summarization failed", e);
                } finally {
                    aiInProgress.set(false);
                }
            }
        }).start();
    }

    public void processTranslationQueue() {
        new Thread(() -> {
            synchronized (aiLock) {
                aiInProgress.set(false); // 🔥 FORCE RESET
            }
            runAiPipelineNow();
        }).start();
    }

    public void startPipeline() {
        runAiPipelineNow();
    }

    public void resetRateLimit() {
        rateLimitUntilMs = 0;
    }

    public void requestLanguageReset() {
        restartPipelineRequested = true;
    }
}
