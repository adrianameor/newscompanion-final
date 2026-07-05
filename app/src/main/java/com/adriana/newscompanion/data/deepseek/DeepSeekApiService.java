package com.adriana.newscompanion.data.deepseek;

import java.util.List;
import java.util.Locale;

import io.reactivex.rxjava3.core.Single;
import retrofit2.http.Body;
import retrofit2.http.POST;

public interface DeepSeekApiService {

    @POST("chat/completions")
    Single<GroqResponse> generateContent(@Body GroqRequest request);

    // ─── REQUEST ──────────────────────────────────────────────────────

    class GroqRequest {
        public String model;
        public List<Message> messages;
        public int max_tokens;

        public GroqRequest(String model, String prompt) {
            this.model = model;
            this.messages = List.of(new Message("user", prompt));
            this.max_tokens = 4096;
        }

        static class Message {
            public String role;
            public String content;
            Message(String role, String content) {
                this.role = role;
                this.content = content;
            }
        }
    }

    // ─── RESPONSE ─────────────────────────────────────────────────────

    class GroqResponse {
        public List<Choice> choices;

        public String getText() {
            if (choices != null && !choices.isEmpty()) {
                Choice c = choices.get(0);
                if (c.message != null) return c.message.content;
            }
            return null;
        }
    }

    class Choice {
        public Message message;
    }

    class Message {
        public String content;
    }

    // ─── PROMPT BUILDERS — unchanged ──────────────────────────────────
    // keep buildTranslatePrompt, buildSummarizePrompt, buildCleanPrompt exactly as-is

    // ─── PROMPT BUILDERS (same logic, different wrapper) ─────────────

    static String buildTranslatePrompt(String text, String sourceLang, String targetLang, boolean isHtml) {
        if (isHtml) {
            String langName = new java.util.Locale(targetLang).getDisplayLanguage(Locale.ENGLISH);
            return String.format(Locale.US,
                    "You are a STRICT HTML translator.\n\n" +
                            "TARGET LANGUAGE: %s (%s)\n\n" +
                            "TASK:\n" +
                            "Translate the human-readable text in this HTML document into %s.\n\n" +
                            "CRITICAL RULES:\n" +
                            "1. PRESERVE ALL HTML TAGS EXACTLY.\n" +
                            "2. DO NOT remove images.\n" +
                            "3. DO NOT remove paragraphs.\n" +
                            "4. DO NOT merge paragraphs.\n" +
                            "5. DO NOT rewrite HTML structure.\n" +
                            "6. DO NOT remove divs, spans, classes, ids, styles, or attributes.\n" +
                            "7. KEEP img src EXACTLY unchanged.\n" +
                            "8. KEEP ALL line breaks and formatting.\n" +
                            "9. TRANSLATE ONLY visible text nodes.\n" +
                            "10. RETURN VALID HTML ONLY.\n" +
                            "11. NO markdown.\n" +
                            "12. NO explanations.\n" +
                            "13. NO code block markers.\n" +
                            "14. Preserve proper nouns, place names, and cultural terms unchanged " +
                            "(example: 'Bajau Laut' stays 'Bajau Laut').\n" +
                            "15. If you cannot translate to %s, output exactly: ERROR_LANGUAGE_MISMATCH\n\n" +
                            "The final output must be visually identical to the input, only with text translated.\n\n" +
                            "HTML INPUT:\n\n%s",
                    langName, targetLang, langName, targetLang, text);
        } else {
            String langName = new java.util.Locale(targetLang).getDisplayLanguage(Locale.ENGLISH);
            return String.format(Locale.US,
                    "You are a professional translator.\n\n" +
                            "TARGET LANGUAGE: %s\n\n" +
                            "TASK: Translate the title below from %s to %s.\n\n" +
                            "RULES:\n" +
                            "- Output the translated title only. Nothing else.\n" +
                            "- Preserve proper nouns, place names, and cultural terms unchanged " +
                            "(example: 'Bajau Laut' stays 'Bajau Laut', not 'Bajau Sea').\n" +
                            "- Do not add explanation, punctuation, or the original text.\n" +
                            "- If you cannot translate to %s, output exactly: ERROR_LANGUAGE_MISMATCH\n\n" +
                            "TITLE: %s",
                    langName, sourceLang, targetLang, targetLang, text);
        }
    }

    static String buildSummarizePrompt(String text, int wordCount, String targetLanguage) {
        if (targetLanguage != null && !targetLanguage.isEmpty()) {
            String langName = new java.util.Locale(targetLanguage).getDisplayLanguage(Locale.ENGLISH);
            return String.format(Locale.US,
                    "You are a professional multilingual summarization assistant.\n\n" +
                            "TARGET LANGUAGE: %s\n\n" +
                            "TASK: Write a summary of the article below, directly in %s, " +
                            "in approximately %d words.\n\n" +
                            "RULES:\n" +
                            "- Write the entire summary in %s.\n" +
                            "- Preserve all proper nouns, place names, personal names, " +
                            "and cultural terms exactly as they appear in the original. " +
                            "Do not translate names (example: 'Bajau Laut' stays 'Bajau Laut').\n" +
                            "- Capture the key points, main arguments, and overall tone.\n" +
                            "- Structure into multiple paragraphs separated by one blank line.\n" +
                            "- Do not begin with 'This article', 'In summary', or any preamble.\n" +
                            "- Output the summary text only. No labels. No explanations.\n" +
                            "- If you cannot write in %s, output exactly: ERROR_LANGUAGE_MISMATCH\n\n" +
                            "ARTICLE:\n%s",
                    langName, langName, wordCount, langName, langName, text);
        } else {
            return String.format(Locale.US,
                    "You are a professional summarization assistant.\n\n" +
                            "TASK: Summarize the article below in its original language " +
                            "in approximately %d words.\n\n" +
                            "RULES:\n" +
                            "- Capture the key points, main arguments, and overall tone.\n" +
                            "- Structure into multiple paragraphs separated by one blank line.\n" +
                            "- Do not begin with 'This article', 'In summary', or any preamble.\n" +
                            "- Output the summary text only. No labels. No explanations.\n\n" +
                            "ARTICLE:\n%s",
                    wordCount, text);
        }
    }

    static String buildCleanPrompt(String html) {
        return "You are an HTML cleaning assistant.\n\n" +
                "OUTPUT: Return valid HTML only. " +
                "Your response MUST begin directly with an HTML tag. " +
                "No prose before the first tag. No explanation. No preamble.\n\n" +
                "TASK: Clean the following HTML article.\n\n" +
                "REMOVE: navigation menus, advertisements, social sharing buttons, " +
                "subscribe prompts, related article links, reader comments, " +
                "image captions, and page footers.\n\n" +
                "KEEP: main article paragraphs, headings, and essential images.\n\n" +
                "RULES:\n" +
                "- Do not add any text before the first HTML tag.\n" +
                "- Do not describe what you removed.\n" +
                "- Do not use markdown.\n\n" +
                "HTML:\n" + html;
    }
}