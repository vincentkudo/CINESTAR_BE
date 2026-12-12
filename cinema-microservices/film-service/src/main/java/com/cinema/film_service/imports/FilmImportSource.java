package com.cinema.film_service.imports;

import java.io.IOException;
import java.net.URI;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import lombok.Getter;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

enum FilmImportSource {
    CINESTAR("Cinestar", "cinestar.com.vn", List.of("/movie/showing/", "/movie/upcoming/"),
            ".web-movie-box .info a.name", "/movie/[a-fA-F0-9-]{36}/?"),
    CGV("CGV", "www.cgv.vn", List.of("/default/movies/now-showing.html", "/default/movies/coming-soon-1.html"),
            ".film-lists .product-name a", "/default/[a-zA-Z0-9_-]+\\.html");

    private static final Pattern RATING_SUFFIX = Pattern.compile(
            "(?i)\\s*\\((?:T(?:0|13|16|18)|P|K|C|LT|PĐ|2D|3D)\\)\\s*$");
    private static final Pattern YOUTUBE_ID = Pattern.compile("[A-Za-z0-9_-]{11}");
    @Getter
    private final String label;
    private final String host;
    private final List<String> lists;
    private final String linkSelector;
    private final Pattern detailPath;

    FilmImportSource(String label, String host, List<String> lists, String linkSelector, String detailPath) {
        this.label = label;
        this.host = host;
        this.lists = lists;
        this.linkSelector = linkSelector;
        this.detailPath = Pattern.compile(detailPath);
    }

    List<Candidate> discover(PageLoader loader, Consumer<IOException> onFailure) {
        var candidates = new LinkedHashMap<String, Candidate>();
        for (String path : lists) {
            try {
                Document listing = loader.load("https://" + host + path);
                for (Element link : listing.select(linkSelector)) {
                    URI url = URI.create(link.absUrl("href"));
                    if (!isSourceUrl(url) || !detailPath.matcher(url.getPath()).matches()) continue;
                    String normalizedPath = url.getPath();
                    if (this == CINESTAR && !normalizedPath.endsWith("/")) normalizedPath += "/";
                    String canonical = "https://" + host + normalizedPath;
                    if (titleKey(link.text()).isBlank()) continue;
                    Element card = link.closest(".web-movie-box");
                    Element video = card == null ? null : card.selectFirst("a.video[href]");
                    String trailer = video == null ? "" : trailerLink(video.absUrl("href"));
                    candidates.putIfAbsent(canonical, new Candidate(canonical, link.text(), trailer));
                }
            } catch (IOException ex) {
                onFailure.accept(ex);
            }
        }
        return new ArrayList<>(candidates.values());
    }

    ImportedFilm read(Candidate candidate, PageLoader loader) throws IOException {
        Document page = loader.load(candidate.url());
        return this == CINESTAR ? readCinestar(page, candidate) : readCgv(page, candidate);
    }

    static Document fetch(String url) throws IOException {
        return Jsoup.connect(url).userAgent("CinemaStarFilmCatalog/1.0")
                .timeout(8000).maxBodySize(4_000_000).followRedirects(false).get();
    }

    private boolean isSourceUrl(URI url) {
        return "https".equals(url.getScheme()) && host.equalsIgnoreCase(url.getHost())
                && url.getUserInfo() == null && url.getPort() == -1;
    }

    private ImportedFilm readCinestar(Document page, Candidate candidate) throws IOException {
        String title = requiredTitle(page, "h1.heading");
        var metadata = page.select(".detail-ct-bd ul li");
        var facts = page.select(".info-detail .txt");
        String trailer = candidate.trailerUrl();
        var match = Pattern.compile("trailer\\\\\"\s*:\\s*\\\\\"([A-Za-z0-9_-]{11})").matcher(page.html());
        if (match.find()) trailer = youtube(match.group(1));
        return new ImportedFilm(name(), candidate.url(), titleKey(title), title,
                item(metadata, 0).replaceFirst("^:\\s*", ""), item(metadata, 1).replaceFirst("^:\\s*", ""),
                item(facts, 0), item(facts, 1), item(facts, 2), item(facts, 3), item(facts, 4),
                item(metadata, 2).replaceFirst("^:\\s*", ""),
                value(page, ".detail-ct-bd .ct .dt .txt.line-clamp-6"),
                image(page, ".detail img[fetchpriority=high], img[fetchpriority=high][alt]:not([alt=''])"), trailer);
    }

    private ImportedFilm readCgv(Document page, Candidate candidate) throws IOException {
        String title = requiredTitle(page, ".product-name-reponsive h1, .product-essential .product-name h1");
        var fields = new LinkedHashMap<String, String>();
        for (Element label : page.select(".product-essential label")) {
            Element value = label.nextElementSibling();
            if (value != null && value.hasClass("std")) fields.put(titleKey(label.text()), value.text());
        }
        Element video = page.selectFirst(".product_view_trailer iframe[src]");
        String trailer = video == null ? "" : trailerLink(video.absUrl("src"));
        return new ImportedFilm(name(), candidate.url(), titleKey(title), title,
                fields.get("dao dien"), fields.get("dien vien"), fields.get("the loai"), fields.get("thoi luong"),
                fields.get("quoc gia"), fields.get("ngon ngu"), fields.get("rated"), fields.get("khoi chieu"),
                value(page, "#collateral-tabs .tab-content > .std:not(:has(.product_view_trailer))"),
                image(page, "#image-main"), trailer);
    }

    private static String requiredTitle(Document page, String selector) throws IOException {
        String title = value(page, selector);
        if (title.isBlank()) throw new IOException("Film title missing in " + page.location());
        return title;
    }

    private static String value(Element element, String selector) {
        Element child = element.selectFirst(selector);
        return child == null ? "" : child.text();
    }

    private static String item(List<Element> elements, int index) {
        return elements.size() > index ? elements.get(index).text() : "";
    }

    private static String image(Document page, String selector) {
        Element img = page.selectFirst(selector);
        String url = img == null ? "" : img.absUrl("src");
        if (url.startsWith("https://cinestar.com.vn/_next/image/?url=")) {
            String encodedImage = url.substring(url.indexOf("?url=") + 5).split("&", 2)[0];
            url = java.net.URLDecoder.decode(encodedImage, java.nio.charset.StandardCharsets.UTF_8);
        }
        return url.startsWith("https://") ? url : "";
    }

    private static String youtube(String id) {
        return YOUTUBE_ID.matcher(id).matches() ? "https://www.youtube-nocookie.com/embed/" + id : "";
    }

    private static String trailerLink(String url) {
        var match = Pattern.compile(
                "^https?://(?:(?:www\\.)?youtube(?:-nocookie)?\\.com/(?:embed/|watch\\?v=)|youtu\\.be/)"
                        + "([A-Za-z0-9_-]{11})(?:[?&#].*)?$").matcher(url);
        return match.matches() ? youtube(match.group(1)) : "";
    }

    static String titleKey(String title) {
        String clean = title.strip();
        for (var suffix = RATING_SUFFIX.matcher(clean); suffix.find(); suffix = RATING_SUFFIX.matcher(clean)) {
            clean = clean.substring(0, suffix.start()).strip();
        }
        return Normalizer.normalize(clean.toLowerCase(Locale.ROOT).replace('đ', 'd'), Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "").replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
    }

    record Candidate(String url, String title, String trailerUrl) {}

    @FunctionalInterface
    interface PageLoader {
        Document load(String url) throws IOException;
    }
}
