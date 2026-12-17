package org.example.jobpostingcrawler.fetcher;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The robots.txt rules a site gives to every crawler ({@code User-agent: *}), matched as in RFC 9309: the longest
 * matching path wins, Allow wins a tie, {@code *} and a trailing {@code $} are supported.
 */
public final class RobotsRules {

    public static final RobotsRules ALLOW_ALL = new RobotsRules(List.of());

    private record Rule(boolean allow, int length, Pattern pattern) {
    }

    private final List<Rule> rules;

    private RobotsRules(List<Rule> rules) {
        this.rules = rules;
    }

    public static RobotsRules parse(String robotsTxt) {
        List<Rule> rules = new ArrayList<>();
        boolean groupApplies = false;
        boolean readingAgents = false;
        for (String rawLine : robotsTxt.lines().toList()) {
            String line = rawLine.replaceFirst("#.*", "").strip();
            int colon = line.indexOf(':');
            if (colon < 0) {
                continue;
            }
            String field = line.substring(0, colon).strip().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).strip();
            if (field.equals("user-agent")) {
                // consecutive User-agent lines share the rules that follow
                groupApplies = (readingAgents && groupApplies) || value.equals("*");
                readingAgents = true;
            } else if (field.equals("allow") || field.equals("disallow")) {
                readingAgents = false;
                if (groupApplies && !value.isEmpty()) {
                    rules.add(new Rule(field.equals("allow"), value.length(), toPattern(value)));
                }
            }
        }
        return new RobotsRules(List.copyOf(rules));
    }

    public boolean allows(String path) {
        Rule best = null;
        for (Rule rule : rules) {
            if (rule.pattern().matcher(path).lookingAt()
                    && (best == null || rule.length() > best.length()
                    || (rule.length() == best.length() && rule.allow()))) {
                best = rule;
            }
        }
        return best == null || best.allow();
    }

    private static Pattern toPattern(String path) {
        boolean anchored = path.endsWith("$");
        String body = anchored ? path.substring(0, path.length() - 1) : path;
        List<String> parts = new ArrayList<>();
        for (String part : body.split("\\*", -1)) {
            parts.add(Pattern.quote(part));
        }
        return Pattern.compile(String.join(".*", parts) + (anchored ? "$" : ""));
    }
}
