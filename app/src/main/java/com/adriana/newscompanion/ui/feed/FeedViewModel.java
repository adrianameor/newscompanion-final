package com.adriana.newscompanion.ui.feed;

import android.util.Log;

import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.ViewModel;

import com.adriana.newscompanion.data.entry.EntryRepository;
import com.adriana.newscompanion.data.feed.Feed;
import com.adriana.newscompanion.data.feed.FeedRepository;
import com.adriana.newscompanion.data.history.HistoryRepository;
import com.adriana.newscompanion.service.rss.RssFeed;
import com.adriana.newscompanion.service.rss.RssItem;
import com.adriana.newscompanion.service.rss.RssReader;
import com.adriana.newscompanion.service.rss.WebScraper;
import com.adriana.newscompanion.service.tts.TtsExtractor;
import com.adriana.newscompanion.service.tts.TtsPlayer;

import java.util.ArrayList;
import java.util.List;

import javax.inject.Inject;

import dagger.hilt.android.lifecycle.HiltViewModel;
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers;
import io.reactivex.rxjava3.annotations.NonNull;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.CompletableObserver;
import io.reactivex.rxjava3.disposables.CompositeDisposable;
import io.reactivex.rxjava3.disposables.Disposable;
import io.reactivex.rxjava3.functions.Action;
import io.reactivex.rxjava3.functions.Consumer;
import io.reactivex.rxjava3.schedulers.Schedulers;

@HiltViewModel
public class FeedViewModel extends ViewModel {

    private CompositeDisposable compositeDisposable = new CompositeDisposable();

    private FeedRepository feedRepository;
    private EntryRepository entryRepository;
    private HistoryRepository historyRepository;
    private TtsPlayer ttsPlayer;
    private final TtsExtractor ttsExtractor;
    private MutableLiveData<Boolean> isLoading = new MutableLiveData<>();
    private MutableLiveData<String> toastMessage = new MutableLiveData<>();
    private MutableLiveData<List<Feed>> allFeeds = new MutableLiveData<>();
    private MutableLiveData<Boolean> isScrapedFeed = new MutableLiveData<>(false);
    private RssFeed rssFeed;

    @Inject
    public FeedViewModel(FeedRepository feedRepository, EntryRepository entryRepository, HistoryRepository historyRepository, TtsPlayer ttsPlayer, TtsExtractor ttsExtractor) {
        this.feedRepository = feedRepository;
        this.entryRepository = entryRepository;
        this.historyRepository = historyRepository;
        this.ttsPlayer = ttsPlayer;
        this.ttsExtractor = ttsExtractor;

        Disposable disposable = feedRepository.getAllFeeds()
                .subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe(new Consumer<List<Feed>>() {
                    @Override
                    public void accept(List<Feed> feeds) throws Throwable {
                        allFeeds.postValue(feeds);
                    }
                });

        compositeDisposable.add(disposable);
    }

    public LiveData<Boolean> getIsLoading() {
        return isLoading;
    }

    public LiveData<String> getToastMessage() {
        return toastMessage;
    }

    public void resetToastMessage() {
        toastMessage.postValue(null);
    }

    public LiveData<List<Feed>> getAllFeeds() {
        return allFeeds;
    }

    public LiveData<Boolean> getIsScrapedFeed() {
        return isScrapedFeed;
    }

    public int getDelayTimeById(long id) {
        return feedRepository.getDelayTimeById(id);
    }

    public void updateDelayTimeById(long id, int delayTime) {
        feedRepository.updateDelayTimeById(id, delayTime);
    }

    public void checkNewFeed(String link, AddFeedCallback addFeedCallback) {
        Completable.fromAction(new Action() {
                    @Override
                    public void run() throws Throwable {
                        if (!feedRepository.checkFeedExist(link)) {
                            try {
                                RssReader rssReader = new RssReader(link);
                                rssFeed = rssReader.getFeed();
                                rssFeed.setLink(link);
                                isScrapedFeed.postValue(false);
                                Log.d("Test Url", "RSS detected: " + link);
                            } catch (Exception rssException) {
                                // Not RSS — signal UI to show rule field; do NOT scrape yet
                                Log.d("Test Url", "Non-RSS detected: " + link);
                                isScrapedFeed.postValue(true);
                                // rssFeed stays null; addFeedCallback is NOT called here
                            }
                        } else {
                            toastMessage.postValue("This feed has been added before");
                        }
                    }
                }).subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe(new CompletableObserver() {
                    @Override
                    public void onSubscribe(@NonNull Disposable d) {
                        isLoading.postValue(true);
                    }

                    @Override
                    public void onComplete() {
                        if (rssFeed != null) {
                            // RSS feed — go straight to login dialog
                            addFeedCallback.openLoginDialog(rssFeed);
                            rssFeed = null;
                        }
                        // Non-RSS: rssFeed is null, UI already shows rule field, nothing more to do here
                        isLoading.postValue(false);
                    }

                    @Override
                    public void onError(@NonNull Throwable e) {
                        toastMessage.postValue("Failed: This feed seems to be broken or inaccessible now");
                        isScrapedFeed.postValue(false);
                        isLoading.postValue(false);
                    }
                });
    }

    // Called by AddFeedFragment when user presses Add Feed on a non-RSS URL
    public void addScrapedFeed(String link, String scrapeRule, AddFeedCallback addFeedCallback) {
        Completable.fromAction(new Action() {
                    @Override
                    public void run() throws Throwable {
                        WebScraper scraper = new WebScraper(link);
                        List<RssItem> scrapedItems = scraper.scrapeArticleLinks(scrapeRule);
                        if (scrapedItems.isEmpty()) {
                            throw new Exception("No articles found. Try a different URL or filter rule.");
                        }
                        rssFeed = new RssFeed();
                        rssFeed.setLink(link);
                        rssFeed.setTitle(scraper.fetchSiteTitle());
                        rssFeed.setDescription("Scraped website");
                        rssFeed.setRssItems(new ArrayList<>(scrapedItems));
                    }
                }).subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe(new CompletableObserver() {
                    @Override
                    public void onSubscribe(@NonNull Disposable d) {
                        isLoading.postValue(true);
                    }

                    @Override
                    public void onComplete() {
                        if (rssFeed != null) {
                            addFeedCallback.openLoginDialog(rssFeed);
                            rssFeed = null;
                        }
                        isLoading.postValue(false);
                    }

                    @Override
                    public void onError(@NonNull Throwable e) {
                        toastMessage.postValue(e.getMessage());
                        isScrapedFeed.postValue(false);
                        isLoading.postValue(false);
                    }
                });
    }

    public void addNewFeed(RssFeed feed) {
        addNewFeed(feed, false, "", false);
    }

    public void addNewFeed(RssFeed feed, boolean requiresLogin, String scrapeRule, boolean isScraped) {
        Completable.fromAction(new Action() {
                    @Override
                    public void run() throws Throwable {
                        feedRepository.addNewFeed(feed, requiresLogin, scrapeRule, isScraped);
                    }
                }).subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe(new CompletableObserver() {
                    @Override
                    public void onSubscribe(@NonNull Disposable d) {
                        isLoading.postValue(true);
                    }

                    @Override
                    public void onComplete() {
                        toastMessage.postValue("Feed has been successfully added");
                        isScrapedFeed.postValue(false);   // <-- add this line
                        isLoading.postValue(false);
                    }

                    @Override
                    public void onError(@NonNull Throwable e) {
                        toastMessage.postValue("Failed: This feed seems to be broken");
                        isScrapedFeed.postValue(false);
                        isLoading.postValue(false);
                    }
                });
    }

    public void reExtractFeed(long feedId) {
        Completable.fromAction(new Action() {
            @Override
            public void run() throws Throwable {
                ttsPlayer.stop();
                entryRepository.reExtractContent(feedId);
            }
        }).subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe(new CompletableObserver() {
                    @Override
                    public void onSubscribe(@NonNull Disposable d) {
                        isLoading.postValue(true);
                    }

                    @Override
                    public void onComplete() {
                        toastMessage.postValue("The extracted content for this feed has been removed");
                        ttsExtractor.extractAllEntries();
                        Log.d("FYP", "reExtractFeed completed. Now calling extractAllEntries()");
                        isLoading.postValue(false);
                    }

                    @Override
                    public void onError(@NonNull Throwable e) {
                        toastMessage.postValue("Failed on re-extracting");
                        isLoading.postValue(false);
                    }
                });
    }

    public void deleteFeed(Feed feed) {
        Completable.fromAction(new Action() {
            @Override
            public void run() throws Throwable {
                long currentId = ttsPlayer.getCurrentId();
                if (currentId != 0) {
                    List<Long> ids = entryRepository.getIdsByFeedId(feed.getId());
                    if (ids.contains(currentId)) {
                        ttsPlayer.stop();
                    }
                }
                feedRepository.delete(feed);
            }
        }).subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe(new CompletableObserver() {
                    @Override
                    public void onSubscribe(@NonNull Disposable d) {
                        isLoading.postValue(true);
                    }

                    @Override
                    public void onComplete() {
                        toastMessage.postValue("Feed has been successfully deleted");
                        isLoading.postValue(false);
                    }

                    @Override
                    public void onError(@NonNull Throwable e) {
                        toastMessage.postValue("Failed on deleting feed");
                        isLoading.postValue(false);
                    }
                });
    }

    @Override
    protected void onCleared() {
        super.onCleared();
        compositeDisposable.dispose();
    }

    public interface AddFeedCallback {
        void openLoginDialog(RssFeed feed);
    }
}
