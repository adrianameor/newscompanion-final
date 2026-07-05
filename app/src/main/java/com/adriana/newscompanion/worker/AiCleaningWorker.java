package com.adriana.newscompanion.worker;

import android.content.Context;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.hilt.work.HiltWorker;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import com.adriana.newscompanion.data.entry.Entry;
import com.adriana.newscompanion.data.feed.FeedRepository;
import com.adriana.newscompanion.data.repository.TranslationRepository;
import com.adriana.newscompanion.data.sharedpreferences.SharedPreferencesRepository;
import com.adriana.newscompanion.service.util.TextUtil;
import java.util.List;
import dagger.assisted.Assisted;
import dagger.assisted.AssistedInject;

@HiltWorker
public class AiCleaningWorker extends Worker {
    private static final String TAG = "AiCleaningWorker";
    private final FeedRepository feedRepository;
    private final TranslationRepository translationRepository;
    private final SharedPreferencesRepository sharedPreferencesRepository;
    private final TextUtil textUtil;

    @AssistedInject
    public AiCleaningWorker(@Assisted @NonNull Context context, @Assisted @NonNull WorkerParameters workerParams,
                            FeedRepository feedRepository, TranslationRepository translationRepository,
                            SharedPreferencesRepository sharedPreferencesRepository, TextUtil textUtil) {
        super(context, workerParams);
        this.feedRepository = feedRepository;
        this.translationRepository = translationRepository;
        this.sharedPreferencesRepository = sharedPreferencesRepository;
        this.textUtil = textUtil;
    }

    @NonNull
    @Override
    public Result doWork() {
        try {
            Log.d(TAG, "=== AI Cleaning Worker Started (Phase 2) ===");
            int waitAttempts = 0;
            while (com.adriana.newscompanion.service.tts.TtsExtractor.aiInProgress.get() && waitAttempts < 10) {
                Log.d(TAG, "⏳ Waiting for TtsExtractor AI pipeline to finish... attempt " + waitAttempts);
                try { Thread.sleep(8000); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return Result.retry();
                }
                waitAttempts++;
            }
            long currentId = sharedPreferencesRepository.getCurrentReadingEntryId();
            String sortBy = sharedPreferencesRepository.getSortBy();

            List<Entry> uncleaned = feedRepository.getEntryRepository()
                    .getUncleanedEntriesPrioritized(currentId, sortBy, 1); // always pass 1 = summarizeDisabled=true, don't wait

            for (Entry entry : uncleaned) {
                String sourceHtml = entry.getOriginalHtml();
                if (sourceHtml != null && !sourceHtml.isEmpty()) {
                    Log.d(TAG, "AI Cleaning ID: " + entry.getId());
                    String cleanedHtml = translationRepository.cleanArticleHtml(sourceHtml).blockingGet();

                    if (cleanedHtml != null && !cleanedHtml.trim().isEmpty() && !cleanedHtml.equals(sourceHtml)) {
                        feedRepository.getEntryRepository().updateHtml(cleanedHtml, entry.getId());
                        feedRepository.getEntryRepository().updateOriginalHtml(cleanedHtml, entry.getId());
                        feedRepository.getEntryRepository().updateTranslated(null, entry.getId());

                        // Extract cleaned text and update content field
                        String cleanedContent = textUtil.extractHtmlContent(cleanedHtml, "--####--");
                        feedRepository.getEntryRepository().updateContent(cleanedContent, entry.getId());

                        Log.d(TAG, "✓ ID " + entry.getId() + " cleaned.");
                    }
                    feedRepository.getEntryRepository().markAsAiCleaned(entry.getId());
                    try { Thread.sleep(6000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return Result.retry(); }
                }
            }
            return Result.success();
        } catch (Exception e) {
            Log.e(TAG, "Error in AI Cleaning Worker", e);
            return Result.retry();
        }
    }
}
