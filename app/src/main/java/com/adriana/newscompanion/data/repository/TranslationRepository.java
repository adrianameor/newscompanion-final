package com.adriana.newscompanion.data.repository;

import android.util.Log;
import javax.inject.Inject;
import javax.inject.Singleton;
import io.reactivex.rxjava3.core.Single;
import com.adriana.newscompanion.data.deepseek.DeepSeekApiService;
import com.adriana.newscompanion.data.sharedpreferences.SharedPreferencesRepository;

@Singleton
public class TranslationRepository {

    private static final String TAG = "TranslationRepository";
    private static final String MODEL = "meta-llama/llama-4-scout-17b-16e-instruct";

    private final DeepSeekApiService deepSeekApiService;
    private final SharedPreferencesRepository sharedPreferencesRepository;

    @Inject
    public TranslationRepository(DeepSeekApiService deepSeekApiService,
                                 SharedPreferencesRepository sharedPreferencesRepository) {
        this.deepSeekApiService = deepSeekApiService;
        this.sharedPreferencesRepository = sharedPreferencesRepository;
    }

    public Single<String> translateText(String originalText, String sourceLang, String targetLang) {
        if (originalText == null || originalText.trim().isEmpty()
                || sourceLang.equalsIgnoreCase(targetLang)) {
            return Single.just(originalText);
        }
        boolean isHtml = originalText.contains("<") && originalText.contains(">");
        Log.e("TOKEN_AUDIT", "translateText chars=" + originalText.length() + " isHtml=" + isHtml);
        String prompt = DeepSeekApiService.buildTranslatePrompt(originalText, sourceLang, targetLang, isHtml);
        DeepSeekApiService.GroqRequest request = new DeepSeekApiService.GroqRequest(MODEL, prompt);
        return deepSeekApiService.generateContent(request)
                .retry(1, error -> {
                    String msg = error.toString();
                    // Retry once on transient errors, never on rate limits
                    return !msg.contains("429") && !msg.contains("rate") && !msg.contains("Rate");
                })
                .map(response -> {
                    String text = response.getText();
                    return (text != null && !text.isEmpty()) ? cleanAiResponse(text) : originalText;
                })
                .onErrorResumeNext(error -> {
                    String msg = error.toString();
                    if (msg.contains("429") || msg.contains("rate") || msg.contains("Rate")) {
                        return Single.error(error);
                    }
                    Log.e(TAG, "translateText error: " + msg);
                    // Return error so the pipeline doesn't treat this as a valid translation
                    return Single.error(new RuntimeException("TRANSLATE_FAILED: " + msg));
                });
    }

    public Single<String> summarizeText(String originalText, int wordCount) {
        return summarizeText(originalText, wordCount, null);
    }

    public Single<String> summarizeText(String originalText, int wordCount, String targetLanguage) {
        if (originalText == null || originalText.trim().isEmpty()) {
            return Single.just("");
        }
        originalText = org.jsoup.Jsoup.parse(originalText).text();
        if (originalText.length() > 4000) originalText = originalText.substring(0, 4000);
        String prompt = DeepSeekApiService.buildSummarizePrompt(originalText, wordCount, targetLanguage);
        DeepSeekApiService.GroqRequest request = new DeepSeekApiService.GroqRequest(MODEL, prompt);
        return deepSeekApiService.generateContent(request)
                .retry(1, error -> {
                    String msg = error.toString();
                    // Retry once on transient errors, never on rate limits
                    return !msg.contains("429") && !msg.contains("rate") && !msg.contains("Rate");
                })
                .map(response -> {
                    String text = response.getText();
                    if (text == null || text.isEmpty()) return "";
                    text = cleanAiResponse(text).trim();
                    // Normalise paragraph separators — model outputs vary between sessions:
                    // some return literal \n\n (backslash-n backslash-n as 4 chars)
                    // some return real newlines, some return single \n between paragraphs
                    text = text.replace("\\n\\n", "\n\n");   // 4-char literal → real double newline
                    text = text.replace("\\n", "\n");         // 2-char literal → real single newline
                    text = text.replace("\r\n", "\n");        // Windows CRLF → Unix LF
                    text = text.replaceAll("\n{3,}", "\n\n"); // 3+ newlines → exactly 2
                    return text;
                })
                .onErrorResumeNext(error -> {
                    String msg = error.toString();
                    if (msg.contains("429") || msg.contains("rate") || msg.contains("Rate")) {
                        return Single.error(error);
                    }
                    // For 5xx / network errors, propagate as error — never return fake text
                    Log.e(TAG, "summarizeText error: " + msg);
                    return Single.error(new RuntimeException("SUMMARY_FAILED: " + msg));
                });
    }

    public Single<String> cleanArticleHtml(String originalHtml) {
        if (originalHtml == null || originalHtml.trim().isEmpty()) {
            return Single.just(originalHtml);
        }
        org.jsoup.nodes.Document preClean = org.jsoup.Jsoup.parse(originalHtml);
        preClean.select("script, style, svg, iframe, noscript, video, audio").remove();
        String strippedHtml = preClean.body().html();
        // Cap at 8000 chars — article body is always within this range
        if (strippedHtml.length() > 8000) strippedHtml = strippedHtml.substring(0, 8000);
        String prompt = DeepSeekApiService.buildCleanPrompt(strippedHtml);
        DeepSeekApiService.GroqRequest request = new DeepSeekApiService.GroqRequest(MODEL, prompt);
        return deepSeekApiService.generateContent(request)
                .retry(1, error -> {
                    String msg = error.toString();
                    // Retry once on transient errors, never on rate limits
                    return !msg.contains("429") && !msg.contains("rate") && !msg.contains("Rate");
                })
                .map(response -> {
                    String cleanedHtml = response.getText();
                    if (cleanedHtml != null && !cleanedHtml.trim().isEmpty()) {
                        cleanedHtml = cleanAiResponse(cleanedHtml).trim();
                        if (cleanedHtml.startsWith("```html")) cleanedHtml = cleanedHtml.substring(7);
                        else if (cleanedHtml.startsWith("```")) cleanedHtml = cleanedHtml.substring(3);
                        if (cleanedHtml.endsWith("```")) cleanedHtml = cleanedHtml.substring(0, cleanedHtml.length() - 3);
                        cleanedHtml = cleanedHtml.trim();

// Strip any prose preamble before the first HTML tag
                        int firstTag = cleanedHtml.indexOf('<');
                        if (firstTag > 0) {
                            Log.w(TAG, "Stripping preamble of " + firstTag + " chars before first HTML tag");
                            cleanedHtml = cleanedHtml.substring(firstTag);
                        }

// Reject known garbage preamble patterns that survived stripping
                        String lowerCleaned = cleanedHtml.toLowerCase();
                        boolean hasPreamble = lowerCleaned.startsWith("<p>here is")
                                || lowerCleaned.startsWith("<p>below is")
                                || lowerCleaned.startsWith("<p>i've cleaned")
                                || lowerCleaned.startsWith("<p>i have cleaned");
                        if (hasPreamble) {
                            Log.e(TAG, "INVALID CLEANED HTML → preamble detected in first <p>");
                            return originalHtml;
                        }

                        if (cleanedHtml.contains("<p") && cleanedHtml.contains("</p>")) {
                            return cleanedHtml;
                        }
                        Log.e(TAG, "INVALID CLEANED HTML → USING ORIGINAL");
                    }
                    return originalHtml;
                })
                .onErrorResumeNext(error -> {
                    String msg = error.toString();
                    if (msg.contains("429") || msg.contains("rate") || msg.contains("Rate")) {
                        return Single.error(error);
                    }
                    Log.e(TAG, "cleanArticleHtml error: " + msg);
                    return Single.just(originalHtml);
                });
    }

    private String cleanAiResponse(String text) {
        if (text == null) return "";
        text = text.trim();
        if (text.startsWith("```html")) text = text.substring(7);
        else if (text.startsWith("```json")) text = text.substring(7);
        else if (text.startsWith("```")) text = text.substring(3);
        if (text.endsWith("```")) text = text.substring(0, text.length() - 3);
        return text.trim();
    }
}