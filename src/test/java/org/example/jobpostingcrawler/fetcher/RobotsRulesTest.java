package org.example.jobpostingcrawler.fetcher;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RobotsRulesTest {

    @Test
    void longestMatchWinsAndWildcardsWork() {
        RobotsRules rules = RobotsRules.parse("""
                User-agent: *
                Disallow: /api/*
                Allow: /api/public
                Disallow: /*_rsc=
                Disallow: /jobseeker$
                """);

        assertTrue(rules.allows("/tim-viec-lam/a/1"));
        assertFalse(rules.allows("/api/jobs"));
        assertTrue(rules.allows("/api/public/jobs"));
        assertFalse(rules.allows("/tim-viec-lam?_rsc=1"));
        assertFalse(rules.allows("/jobseeker"));
        assertTrue(rules.allows("/jobseeker/help"));
    }

    @Test
    void onlyTheGroupsOfEveryCrawlerApply() {
        RobotsRules rules = RobotsRules.parse("""
                User-agent: CCBot
                User-agent: Bytespider
                Disallow: /

                User-agent: Googlebot
                User-agent: *
                # comment
                allow: /

                Disallow: /admin/ # private
                """);

        assertTrue(rules.allows("/viec-lam/1"));
        assertFalse(rules.allows("/admin/x"));
    }

    @Test
    void emptyDisallowAllowsEverything() {
        assertTrue(RobotsRules.parse("User-agent: *\nDisallow:").allows("/x"));
    }
}
