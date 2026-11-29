package org.example.jobpostingcrawler.utils;

import org.example.jobpostingcrawler.model.JobPosting;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Collectors;

/**
 * A fingerprint of what a recrawl would notice changing in a posting: its own content, not the url or when it was
 * fetched. Includes {@code expiredDate}, so an employer extending it (without touching anything else) still counts
 * as a change.
 */
public final class JobPostingHasher {

    private JobPostingHasher() {
    }

    public static String hash(JobPosting posting) {
        String normalized = String.join("\u0000",
                nullToEmpty(posting.getTitle()),
                nullToEmpty(posting.getDescription()),
                nullToEmpty(posting.getEmploymentType()),
                String.valueOf(posting.getPostedDate()),
                String.valueOf(posting.getExpiredDate()),
                String.valueOf(posting.getMinSalary()),
                String.valueOf(posting.getMaxSalary()),
                nullToEmpty(posting.getCurrency()),
                nullToEmpty(posting.getSalaryPeriod()),
                nullToEmpty(posting.getLocation()),
                nullToEmpty(posting.getBenefits()),
                sortedSkills(posting.getSkills()));
        return sha256(normalized);
    }

    private static String sortedSkills(List<String> skills) {
        if (skills == null || skills.isEmpty()) {
            return "";
        }
        return skills.stream().sorted().collect(Collectors.joining(","));
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm not available", e);
        }
    }
}
