package com.local.multivideo.discovery;

/**
 * Immutable candidate link extracted from a crawled webpage.
 */
public final class ExtractedLink {
    public enum LinkKind {
        CATEGORY,
        VIDEO_CANDIDATE,
        UNKNOWN
    }

    public final String url;
    public final String anchorText;
    public final String contextText;
    public final boolean hasDurationHint;
    public final boolean hasThumbnailHint;
    public final LinkKind kind;
    public final boolean inNavChrome;
    public final String summaryHint;
    public final int videoFeatureScore;

    public ExtractedLink(String url, String anchorText, String contextText,
                         boolean hasDurationHint, boolean hasThumbnailHint, LinkKind kind) {
        this(url, anchorText, contextText, hasDurationHint, hasThumbnailHint, kind, false, "", 0);
    }

    public ExtractedLink(String url, String anchorText, String contextText,
                         boolean hasDurationHint, boolean hasThumbnailHint, LinkKind kind,
                         boolean inNavChrome, String summaryHint, int videoFeatureScore) {
        this.url = url == null ? "" : url.trim();
        this.anchorText = anchorText == null ? "" : anchorText.trim();
        this.contextText = contextText == null ? "" : contextText.trim();
        this.hasDurationHint = hasDurationHint;
        this.hasThumbnailHint = hasThumbnailHint;
        this.kind = kind == null ? LinkKind.UNKNOWN : kind;
        this.inNavChrome = inNavChrome;
        this.summaryHint = summaryHint == null ? "" : summaryHint.trim();
        this.videoFeatureScore = videoFeatureScore;
    }

    ExtractedLink withKind(LinkKind newKind) {
        if (newKind == null || newKind == this.kind) {
            return this;
        }
        return new ExtractedLink(this.url, this.anchorText, this.contextText,
                this.hasDurationHint, this.hasThumbnailHint, newKind,
                this.inNavChrome, this.summaryHint, this.videoFeatureScore);
    }

    ExtractedLink withKindAndScore(LinkKind newKind, int newVideoFeatureScore) {
        LinkKind resolvedKind = newKind == null ? this.kind : newKind;
        if (resolvedKind == this.kind && newVideoFeatureScore == this.videoFeatureScore) {
            return this;
        }
        return new ExtractedLink(this.url, this.anchorText, this.contextText,
                this.hasDurationHint, this.hasThumbnailHint, resolvedKind,
                this.inNavChrome, this.summaryHint, newVideoFeatureScore);
    }

    /**
     * Merges duplicate occurrences of the same URL on a page (e.g. a video card having
     * one anchor wrapping the thumbnail and a second anchor wrapping the title text).
     */
    ExtractedLink mergeWith(ExtractedLink other) {
        if (other == null) {
            return this;
        }
        String mergedAnchor = pickRicherText(this.anchorText, other.anchorText);
        String mergedContext = pickRicherText(this.contextText, other.contextText);
        String mergedSummary = pickRicherText(this.summaryHint, other.summaryHint);
        boolean duration = this.hasDurationHint || other.hasDurationHint;
        boolean thumb = this.hasThumbnailHint || other.hasThumbnailHint;
        boolean mergedNav = this.inNavChrome && other.inNavChrome;
        int mergedFeatureScore = Math.max(this.videoFeatureScore, other.videoFeatureScore);
        LinkKind mergedKind = pickStrongerKind(this.kind, other.kind, duration, thumb);
        return new ExtractedLink(this.url, mergedAnchor, mergedContext, duration, thumb, mergedKind,
                mergedNav, mergedSummary, mergedFeatureScore);
    }

    private static String pickRicherText(String first, String second) {
        if (first == null || first.isBlank()) {
            return second == null ? "" : second;
        }
        if (second == null || second.isBlank()) {
            return first;
        }
        return second.length() > first.length() ? second : first;
    }

    private static LinkKind pickStrongerKind(LinkKind a, LinkKind b,
                                             boolean hasDuration, boolean hasThumb) {
        if (a == LinkKind.VIDEO_CANDIDATE || b == LinkKind.VIDEO_CANDIDATE) {
            return LinkKind.VIDEO_CANDIDATE;
        }
        if (hasDuration && hasThumb) {
            return LinkKind.VIDEO_CANDIDATE;
        }
        if (a == LinkKind.CATEGORY || b == LinkKind.CATEGORY) {
            return LinkKind.CATEGORY;
        }
        return LinkKind.UNKNOWN;
    }
}
