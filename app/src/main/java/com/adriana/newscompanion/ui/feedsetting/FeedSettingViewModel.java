package com.adriana.newscompanion.ui.feedsetting;

import androidx.lifecycle.ViewModel;

import com.adriana.newscompanion.data.feed.FeedRepository;
import com.adriana.newscompanion.data.sharedpreferences.SharedPreferencesRepository;

import javax.inject.Inject;

import dagger.hilt.android.lifecycle.HiltViewModel;

@HiltViewModel
public class FeedSettingViewModel extends ViewModel {

    private FeedRepository feedRepository;
    private SharedPreferencesRepository sharedPreferencesRepository;

    @Inject
    public FeedSettingViewModel(FeedRepository feedRepository, SharedPreferencesRepository sharedPreferencesRepository) {
        this.feedRepository = feedRepository;
        this.sharedPreferencesRepository = sharedPreferencesRepository;
    }

    public void updateTitleDescLanguage(String title, String desc, String language, String link) {
        feedRepository.updateTitleDescLanguage(title, desc, language, link);
    }

    public void updateFeedAiSettings(long feedId, int translateEnabled, int summarizeEnabled) {
        io.reactivex.rxjava3.core.Completable
                .fromAction(() -> feedRepository.updateFeedAiSettings(feedId, translateEnabled, summarizeEnabled))
                .subscribeOn(io.reactivex.rxjava3.schedulers.Schedulers.io())
                .observeOn(io.reactivex.rxjava3.android.schedulers.AndroidSchedulers.mainThread())
                .subscribe();
    }

    public boolean isGlobalTranslateEnabled() {
        return sharedPreferencesRepository.getAutoTranslate();
    }

    public boolean isGlobalSummarizeEnabled() {
        return sharedPreferencesRepository.isSummarizationEnabled();
    }
}
