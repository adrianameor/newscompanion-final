package com.adriana.newscompanion.service.util;

import android.util.Log;

/**
 * Zero-token, source-language-agnostic output language validator.
 *
 * Strategy:
 *   - For CJK targets (zh, ja, ko): verify target-script characters are present.
 *   - For Arabic target: verify Arabic script characters are present.
 *   - For Latin targets (en, fr, de, ms, id, etc.): verify output is NOT dominated
 *     by a non-Latin script (catches cases where model returns CJK or Arabic instead).
 *   - For any target: check for the ERROR_LANGUAGE_MISMATCH sentinel first.
 *   - Echo detection: if output is identical to source input, reject.
 *
 * This works for any source→target language pair without knowing the source language.
 */
public class OutputValidator {

    private static final String TAG = "OutputValidator";
    public static final String SENTINEL = "ERROR_LANGUAGE_MISMATCH";

    // Minimum fraction of non-space chars that must be target-script for CJK/Arabic
    private static final float SCRIPT_DENSITY_THRESHOLD = 0.04f;

    // Maximum fraction of non-space chars that can be non-Latin before rejecting a Latin target
    private static final float NON_LATIN_REJECTION_THRESHOLD = 0.30f;

    /**
     * Validates that the output language matches the target.
     *
     * @param output         text or HTML returned by the model
     * @param targetLangCode ISO 639-1 code for the target language (e.g. "zh", "ko", "en")
     * @param sourceText     the original input sent to the model (for echo detection); may be null
     * @return true if the output appears to be in the correct language
     */
    public static boolean isValidOutput(String output, String targetLangCode, String sourceText) {
        if (output == null || output.trim().isEmpty()) {
            Log.w(TAG, "Rejected: null or empty output");
            return false;
        }

        String trimmed = output.trim();

        // Step 1: sentinel — model explicitly said it cannot comply
        if (trimmed.startsWith(SENTINEL)) {
            Log.w(TAG, "Rejected: ERROR_LANGUAGE_MISMATCH sentinel from model");
            return false;
        }

        // Step 2: echo detection — model returned the source unchanged
        if (sourceText != null && !sourceText.trim().isEmpty()) {
            String outputSample = extractPlainSample(trimmed, 200);
            String sourceSample = extractPlainSample(sourceText.trim(), 200);
            if (!sourceSample.isEmpty() && outputSample.equalsIgnoreCase(sourceSample)) {
                Log.w(TAG, "Rejected: output is identical to source input (echo)");
                return false;
            }
        }

        // Step 3: no language code provided — accept anything non-empty
        if (targetLangCode == null || targetLangCode.isEmpty()) {
            return true;
        }

        // Step 4: extract a plain-text sample for script analysis
        String sample = extractPlainSample(trimmed, 300);
        if (sample.isEmpty()) {
            // Output is HTML with no visible text — cannot validate, accept
            return true;
        }

        String lang = targetLangCode.toLowerCase().trim();

        // Step 5: route to correct script checker based on target
        if (isCjkTarget(lang)) {
            return validateCjkOutput(sample, lang);
        } else if (lang.startsWith("ar")) {
            return hasSufficientScript(sample, ScriptType.ARABIC);
        } else {
            // Latin-script target: ensure output is not dominated by a non-Latin script
            return validateLatinOutput(sample);
        }
    }

    /**
     * Validates a translated title specifically.
     * Extra check: the title must actually differ from the original.
     */
    public static boolean isValidTitle(String translatedTitle, String originalTitle,
                                       String targetLangCode) {
        if (translatedTitle == null || translatedTitle.trim().isEmpty()) return false;

        if (translatedTitle.trim().startsWith(SENTINEL)) {
            Log.w(TAG, "Title rejected: sentinel");
            return false;
        }

        // Title must differ from original (accounts for proper noun preservation:
        // if the entire title is a proper noun the model may return it unchanged,
        // which is actually correct — allow that edge case by not rejecting equals
        // for very short titles of 3 words or fewer)
        if (originalTitle != null) {
            String normalOut = translatedTitle.trim().toLowerCase();
            String normalSrc = originalTitle.trim().toLowerCase();
            if (normalOut.equals(normalSrc)) {
                // Count words: if title is all proper nouns (≤3 words), accept unchanged
                long wordCount = normalSrc.chars().filter(c -> c == ' ').count() + 1;
                if (wordCount > 3) {
                    Log.w(TAG, "Title rejected: identical to original (not all proper nouns)");
                    return false;
                }
                // Short title identical to source: likely all proper nouns, accept
                Log.d(TAG, "Title accepted unchanged (likely all proper nouns): " + translatedTitle);
                return true;
            }
        }

        return isValidOutput(translatedTitle, targetLangCode, originalTitle);
    }

    // ─── SCRIPT ROUTING ───────────────────────────────────────────────────

    private static boolean isCjkTarget(String lang) {
        return lang.startsWith("zh") || lang.equals("ja") || lang.equals("ko");
    }

    private static boolean validateCjkOutput(String sample, String lang) {
        if (lang.equals("ja")) {
            // Japanese: Hiragana is always present in natural Japanese text
            // (even in sentences with many CJK characters, particles are Hiragana)
            boolean hasHiragana = hasScript(sample, ScriptType.HIRAGANA);
            boolean hasCjk = hasSufficientScript(sample, ScriptType.CJK);
            if (!hasHiragana && !hasCjk) {
                Log.w(TAG, "Japanese output rejected: no Hiragana or CJK found");
                return false;
            }
            return true;
        } else if (lang.equals("ko")) {
            boolean hasHangul = hasScript(sample, ScriptType.HANGUL);
            if (!hasHangul) {
                Log.w(TAG, "Korean output rejected: no Hangul found");
                return false;
            }
            return true;
        } else {
            // zh, zh-cn, zh-tw: CJK density check
            boolean hasCjk = hasSufficientScript(sample, ScriptType.CJK);
            if (!hasCjk) {
                Log.w(TAG, "Chinese output rejected: insufficient CJK character density");
                return false;
            }
            return true;
        }
    }

    /**
     * For Latin-script targets: reject only if the output is dominated
     * by a clearly non-Latin script. This handles cases where the model
     * returns Chinese when English was requested, but does NOT penalise
     * outputs that contain proper nouns in other scripts.
     */
    private static boolean validateLatinOutput(String sample) {
        int total = 0;
        int nonLatin = 0;
        for (int i = 0; i < sample.length(); i++) {
            char c = sample.charAt(i);
            if (c == ' ' || c == '\n' || c == '\r' || c == '\t') continue;
            total++;
            if (isNonLatinScriptChar(c)) nonLatin++;
        }
        if (total == 0) return true;
        float ratio = (float) nonLatin / total;
        if (ratio > NON_LATIN_REJECTION_THRESHOLD) {
            Log.w(TAG, "Latin target rejected: non-Latin script ratio=" + ratio
                    + " exceeds threshold=" + NON_LATIN_REJECTION_THRESHOLD);
            return false;
        }
        return true;
    }

    // ─── SCRIPT PRIMITIVES ────────────────────────────────────────────────

    private enum ScriptType { CJK, HIRAGANA, KATAKANA, HANGUL, ARABIC }

    /** Returns true if at least one character of the given script type is found */
    private static boolean hasScript(String text, ScriptType type) {
        for (int i = 0; i < text.length(); i++) {
            if (matchesScript(text.charAt(i), type)) return true;
        }
        return false;
    }

    /** Returns true if the density of a script type exceeds SCRIPT_DENSITY_THRESHOLD */
    private static boolean hasSufficientScript(String text, ScriptType type) {
        int total = 0, count = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == ' ' || c == '\n' || c == '\r') continue;
            total++;
            if (matchesScript(c, type)) count++;
        }
        if (total == 0) return false;
        float ratio = (float) count / total;
        Log.d(TAG, type + " density=" + ratio);
        return ratio >= SCRIPT_DENSITY_THRESHOLD;
    }

    private static boolean matchesScript(char c, ScriptType type) {
        switch (type) {
            case CJK:
                return (c >= 0x4E00 && c <= 0x9FFF)   // CJK Unified Ideographs
                        || (c >= 0x3400 && c <= 0x4DBF)    // CJK Extension A
                        || (c >= 0xF900 && c <= 0xFAFF);   // CJK Compatibility
            case HIRAGANA:
                return c >= 0x3041 && c <= 0x309F;
            case KATAKANA:
                return c >= 0x30A0 && c <= 0x30FF;
            case HANGUL:
                return (c >= 0xAC00 && c <= 0xD7A3)   // Hangul syllables
                        || (c >= 0x1100 && c <= 0x11FF);   // Hangul Jamo
            case ARABIC:
                return c >= 0x0600 && c <= 0x06FF;
            default:
                return false;
        }
    }

    /**
     * Returns true if the character belongs to a clearly non-Latin writing system.
     * Used to detect when a Latin-target output is dominated by the wrong script.
     * Does NOT flag digits, punctuation, or ASCII.
     */
    private static boolean isNonLatinScriptChar(char c) {
        return (c >= 0x4E00 && c <= 0x9FFF)   // CJK
                || (c >= 0x3400 && c <= 0x4DBF)
                || (c >= 0x3041 && c <= 0x309F)   // Hiragana
                || (c >= 0x30A0 && c <= 0x30FF)   // Katakana
                || (c >= 0xAC00 && c <= 0xD7A3)   // Hangul
                || (c >= 0x1100 && c <= 0x11FF)
                || (c >= 0x0600 && c <= 0x06FF)   // Arabic
                || (c >= 0x0900 && c <= 0x097F)   // Devanagari
                || (c >= 0x0E00 && c <= 0x0E7F)   // Thai
                || (c >= 0x0400 && c <= 0x04FF);  // Cyrillic
    }

    // ─── HELPER ───────────────────────────────────────────────────────────

    /**
     * Extracts up to maxChars of plain text from a potentially HTML string.
     * Uses a simple tag-stripping regex — sufficient for sampling, no Jsoup needed.
     */
    private static String extractPlainSample(String text, int maxChars) {
        if (text == null) return "";
        String plain = text.replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();
        return plain.length() > maxChars ? plain.substring(0, maxChars) : plain;
    }
}