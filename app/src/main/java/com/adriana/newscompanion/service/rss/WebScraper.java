package com.adriana.newscompanion.service.rss;

import android.util.Log;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * Scrapes a plain website homepage to discover article links.
 * Used as fallback when a URL has no RSS feed.
 */
public class WebScraper {

    private static final String TAG = "WebScraper";
    private static final int MAX_LINKS = 20;
    private static final int TIMEOUT_MS = 10_000;

    private final String baseUrl;

    public WebScraper(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    /**
     * Fetches the homepage and returns up to MAX_LINKS article-like links.
     * Returns an empty list on failure — never throws.
     */
    // URL path segments that strongly suggest an article
    private static final String[] ARTICLE_HINTS = {
            "/article/", "/articles/", "/news/", "/story/", "/stories/",
            "/berita/", "/rencana/", "/laporan/", "/nasional/", "/semasa/",
            "/sport/", "/sports/", "/sukan/", "/entertainment/", "/hiburan/",
            "/world/", "/dunia/", "/business/", "/bisnes/", "/politik/"
    };

    // URL path segments that strongly suggest navigation, not articles
    private static final String[] NAV_BLACKLIST = {
            "/tag/", "/tags/", "/category/", "/categories/", "/author/",
            "/page/", "/search/", "/login/", "/register/", "/about/",
            "/contact/", "/subscribe/", "/newsletter/", "/privacy/",
            "/terms/", "/sitemap/", "/feed/", "/rss/"
    };

    public List<RssItem> scrapeArticleLinks(String scrapeRule) {
        List<RssItem> items = new ArrayList<>();

        String cssSelector;
        String urlKeyword;
        if (scrapeRule != null && scrapeRule.startsWith("css:")) {
            cssSelector = scrapeRule.substring(4).trim();
            urlKeyword = null;
        } else {
            cssSelector = "a[href]";
            urlKeyword = (scrapeRule != null && !scrapeRule.isEmpty()) ? scrapeRule : null;
        }

        try {
            Document doc = Jsoup.connect(baseUrl)
                    .userAgent("Mozilla/5.0 (compatible; NewsCompanion/1.0)")
                    .timeout(TIMEOUT_MS)
                    .get();

            String host = new URI(baseUrl).getHost();
            LinkedHashSet<String> seen = new LinkedHashSet<>();

            // Two buckets: article-like URLs first, then fallback candidates
            List<RssItem> articleBucket = new ArrayList<>();
            List<RssItem> fallbackBucket = new ArrayList<>();

            Elements links = doc.select(cssSelector);
            for (Element link : links) {
                String href = link.absUrl("href");
                String text = link.text().trim();

                // Basic sanity filters
                if (href.isEmpty() || text.length() < 15) continue;
                if (!href.startsWith("http")) continue;
                if (!href.contains(host)) continue;
                if (seen.contains(href)) continue;
                if (href.equals(baseUrl) || href.equals(baseUrl + "/")) continue;

                // User-supplied keyword filter (if any)
                if (urlKeyword != null && !href.toLowerCase().contains(urlKeyword.toLowerCase())) continue;

                String lowerHref = href.toLowerCase();

                // Skip blacklisted nav segments
                boolean isNav = false;
                for (String nav : NAV_BLACKLIST) {
                    if (lowerHref.contains(nav)) { isNav = true; break; }
                }
                if (isNav) continue;

                seen.add(href);
                RssItem item = new RssItem();
                item.setTitle(text);
                item.setLink(href);
                item.setDescription("");

                // Prefer URLs that look like articles
                boolean isArticle = false;
                for (String hint : ARTICLE_HINTS) {
                    if (lowerHref.contains(hint)) { isArticle = true; break; }
                }

                if (isArticle) {
                    articleBucket.add(item);
                } else {
                    fallbackBucket.add(item);
                }
            }

            // Fill from article bucket first, then fallback if still under MAX_LINKS
            for (RssItem item : articleBucket) {
                if (items.size() >= MAX_LINKS) break;
                items.add(item);
            }
            for (RssItem item : fallbackBucket) {
                if (items.size() >= MAX_LINKS) break;
                items.add(item);
            }

            Log.d(TAG, "Scraped " + items.size() + " links (" + articleBucket.size() + " article-like) from " + baseUrl);
        } catch (Exception e) {
            Log.e(TAG, "Scraping failed for " + baseUrl + ": " + e.getMessage());
        }
        return items;
    }

    /**
     * Returns a best-effort site title from the homepage <title> tag.
     */
    public String fetchSiteTitle() {
        try {
            Document doc = Jsoup.connect(baseUrl)
                    .userAgent("Mozilla/5.0 (compatible; NewsCompanion/1.0)")
                    .timeout(TIMEOUT_MS)
                    .get();
            return doc.title();
        } catch (Exception e) {
            return baseUrl;
        }
    }
}