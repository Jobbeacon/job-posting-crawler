package org.example.jobpostingcrawler.fetcher;

import lombok.extern.slf4j.Slf4j;
import org.example.jobpostingcrawler.config.CrawlerProperties;
import org.example.jobpostingcrawler.exception.FetchException;
import org.example.jobpostingcrawler.utils.UrlUtils;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.springframework.stereotype.Component;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;

/**
 * Plain HTTP GET, for sources whose pages already carry the job data in their HTML ({@code fetch-mode: http}) and for
 * sitemaps. It identifies itself as a crawler and obeys robots.txt. A site that answers 403, 429 or 503 is left alone
 * for {@link #COOLDOWN}, and so is one whose robots.txt cannot be read; its URLs wait in the queue meanwhile.
 */
@Slf4j
@Component
public class HttpFetcher {

    /** Status of a {@link FetchException} when no HTTP answer came back (timeout, connection error). */
    public static final int NO_RESPONSE = 0;

    private static final int UNSUPPORTED_MEDIA_TYPE = 415;
    private static final Set<Integer> REFUSALS = Set.of(403, 429, 503);
    private static final Duration COOLDOWN = Duration.ofMinutes(30);
    private static final Duration ROBOTS_TTL = Duration.ofHours(24);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final int MAX_PAGE_BYTES = 10 * 1024 * 1024;
    private static final int MAX_ROBOTS_BYTES = 512 * 1024;

    private record CachedRobots(RobotsRules rules, Instant loadedAt) {
    }

    private final HttpClient client = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(15))
            .build();
    private final String userAgent;
    private final Map<String, Instant> coolingDownUntil = new ConcurrentHashMap<>();
    private final Map<String, CachedRobots> robotsByOrigin = new ConcurrentHashMap<>();

    public HttpFetcher(CrawlerProperties properties) {
        this.userAgent = properties.httpUserAgent();
    }

    public Document getDocument(String url) {
        HttpResponse<InputStream> response = send(url);
        try (InputStream body = decoded(response.body())) {
            String contentType = response.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT);
            if (!contentType.isEmpty() && !contentType.contains("html")) {
                throw new FetchException(url, UNSUPPORTED_MEDIA_TYPE);
            }
            byte[] html = body.readNBytes(MAX_PAGE_BYTES);
            return Jsoup.parse(new ByteArrayInputStream(html), charset(contentType), url);
        } catch (IOException e) {
            throw noResponse(url, e);
        }
    }

    /** The body, gunzipped when needed. The caller closes it. */
    public InputStream open(String url) {
        HttpResponse<InputStream> response = send(url);
        try {
            return decoded(response.body());
        } catch (IOException e) {
            closeQuietly(response.body());
            throw noResponse(url, e);
        }
    }

    /** True when the site's robots.txt asks crawlers not to fetch this URL. */
    public boolean isDisallowed(String url) {
        URI uri = URI.create(URI.create(url).toASCIIString());
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        if (uri.getRawQuery() != null) {
            path += "?" + uri.getRawQuery();
        }
        return !robots(uri.getScheme() + "://" + uri.getRawAuthority()).allows(path);
    }

    /** True while the site is left alone after refusing us. */
    public boolean isCoolingDown(String domain) {
        Instant until = domain == null ? null : coolingDownUntil.get(domain);
        return until != null && until.isAfter(Instant.now());
    }

    private void coolDown(String host, String reason) {
        if (host == null) {
            return;
        }
        coolingDownUntil.put(host.toLowerCase(Locale.ROOT).replaceFirst("^www\\.", ""), Instant.now().plus(COOLDOWN));
        log.warn("(coolDown) {} {}, leaving it alone for {}", host, reason, COOLDOWN);
    }

    private RobotsRules robots(String origin) {
        CachedRobots cached = robotsByOrigin.get(origin);
        if (cached != null && cached.loadedAt().plus(ROBOTS_TTL).isAfter(Instant.now())) {
            return cached.rules();
        }
        RobotsRules rules;
        try (InputStream body = open(origin + "/robots.txt")) {
            rules = RobotsRules.parse(new String(body.readNBytes(MAX_ROBOTS_BYTES), StandardCharsets.UTF_8));
        } catch (FetchException e) {
            if (e.getStatusCode() != 404 && e.getStatusCode() != 410) {
                // Unknown rules are not permission: this URL fails now and is tried again later.
                coolDown(URI.create(origin).getHost(), "robots.txt unreadable, status " + e.getStatusCode());
                throw new FetchException(origin + "/robots.txt", e.getStatusCode() == 429 ? 429 : NO_RESPONSE);
            }
            rules = RobotsRules.ALLOW_ALL;
        } catch (IOException e) {
            throw noResponse(origin + "/robots.txt", e);
        }
        robotsByOrigin.put(origin, new CachedRobots(rules, Instant.now()));
        return rules;
    }

    private HttpResponse<InputStream> send(String url) {
        // Stored URLs may hold unescaped Vietnamese characters.
        URI uri = URI.create(URI.create(url).toASCIIString());
        if (isCoolingDown(UrlUtils.extractDomain(uri.toString()))) {
            throw new FetchException(url, 429);
        }
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(REQUEST_TIMEOUT)
                .header("User-Agent", userAgent)
                .header("Accept-Language", "vi-VN,vi;q=0.9,en;q=0.8")
                .header("Accept-Encoding", "gzip")
                .GET()
                .build();
        HttpResponse<InputStream> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw noResponse(url, e);
        } catch (IOException e) {
            throw noResponse(url, e);
        }
        int status = response.statusCode();
        if (status >= 400) {
            closeQuietly(response.body());
            if (REFUSALS.contains(status)) {
                coolDown(uri.getHost(), "answered " + status + " to " + url);
            }
            throw new FetchException(url, status);
        }
        return response;
    }

    /**
     * Looks at the content, not the headers: some sites gzip robots.txt without saying so, and a .gz sitemap may be
     * gzipped once more for the transfer.
     */
    private static InputStream decoded(InputStream raw) throws IOException {
        BufferedInputStream body = new BufferedInputStream(raw);
        for (int layer = 0; layer < 2 && isGzip(body); layer++) {
            body = new BufferedInputStream(new GZIPInputStream(body));
        }
        return body;
    }

    private static boolean isGzip(BufferedInputStream body) throws IOException {
        body.mark(2);
        boolean gzip = body.read() == 0x1f && body.read() == 0x8b;
        body.reset();
        return gzip;
    }

    /** Null lets jsoup read the charset from the page itself. */
    private static String charset(String contentType) {
        int index = contentType.indexOf("charset=");
        if (index < 0) {
            return null;
        }
        String name = contentType.substring(index + "charset=".length()).replace("\"", "").split("[;\\s]", 2)[0];
        try {
            return Charset.isSupported(name) ? name : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static FetchException noResponse(String url, Exception cause) {
        FetchException exception = new FetchException(url, NO_RESPONSE);
        exception.initCause(cause);
        return exception;
    }

    private static void closeQuietly(InputStream body) {
        try {
            body.close();
        } catch (IOException ignored) {
            // nothing left to read
        }
    }
}
