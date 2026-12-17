package org.example.jobpostingcrawler.sitemap;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.jobpostingcrawler.exception.FetchException;
import org.example.jobpostingcrawler.extractor.JobFieldParser;
import org.example.jobpostingcrawler.fetcher.HttpFetcher;
import org.example.jobpostingcrawler.utils.UrlUtils;
import org.example.jobpostingcrawler.worker.DomainDelayService;
import org.springframework.stereotype.Component;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/** Streams the entries of a sitemap (sitemaps.org), following a sitemap index one level down. */
@Slf4j
@Component
@RequiredArgsConstructor
public class SitemapReader {

    /** @param lastModified null when the sitemap does not give a readable one */
    public record Entry(String url, LocalDateTime lastModified) {
    }

    private final HttpFetcher httpFetcher;
    private final DomainDelayService domainDelayService;

    /**
     * @param lastFiles of an index, read only its last files (0: all): some sites append new pages to the last file
     *                  and keep years of old ones in the others
     */
    public void read(String sitemapUrl, int lastFiles, Consumer<Entry> consumer) throws InterruptedException {
        List<String> children = readFile(sitemapUrl, consumer);
        List<String> selected = lastFiles > 0 && children.size() > lastFiles
                ? children.subList(children.size() - lastFiles, children.size())
                : children;
        String domain = UrlUtils.extractDomain(sitemapUrl);
        for (String child : selected) {
            if (!Objects.equals(domain, UrlUtils.extractDomain(child))) {
                log.warn("(read) skip {}: not on the domain of {}", child, sitemapUrl);
                continue;
            }
            try {
                readFile(child, consumer);
            } catch (FetchException | IllegalStateException e) {
                log.warn("(read) skip {}: {}", child, e.getMessage());
            }
        }
    }

    /** Returns the sitemaps listed by an index; empty for a plain sitemap, whose entries go to the consumer. */
    private List<String> readFile(String url, Consumer<Entry> consumer) throws InterruptedException {
        domainDelayService.await(url);
        List<String> children = new ArrayList<>();
        try (InputStream body = httpFetcher.open(url)) {
            XMLStreamReader xml = newFactory().createXMLStreamReader(body);
            String loc = null;
            String lastModified = null;
            while (xml.hasNext()) {
                int event = xml.next();
                boolean element = event == XMLStreamConstants.START_ELEMENT || event == XMLStreamConstants.END_ELEMENT;
                // image:loc and the like carry a prefix
                if (!element || (xml.getPrefix() != null && !xml.getPrefix().isEmpty())) {
                    continue;
                }
                String name = xml.getLocalName();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    switch (name) {
                        case "url", "sitemap" -> {
                            loc = null;
                            lastModified = null;
                        }
                        case "loc" -> loc = xml.getElementText().strip();
                        case "lastmod" -> lastModified = xml.getElementText().strip();
                        default -> {
                            // changefreq, priority...
                        }
                    }
                } else if (loc != null && !loc.isEmpty()) {
                    if (name.equals("sitemap")) {
                        children.add(loc);
                    } else if (name.equals("url")) {
                        consumer.accept(new Entry(loc, JobFieldParser.parseDate(lastModified)));
                    }
                }
            }
        } catch (IOException | XMLStreamException e) {
            throw new IllegalStateException("cannot read sitemap " + url + ": " + e.getMessage(), e);
        }
        return children;
    }

    private static XMLInputFactory newFactory() {
        XMLInputFactory factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        return factory;
    }
}
