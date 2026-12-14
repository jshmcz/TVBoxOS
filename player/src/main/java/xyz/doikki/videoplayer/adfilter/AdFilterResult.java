package xyz.doikki.videoplayer.adfilter;

import java.util.Collections;
import java.util.List;

/** Unified result of the heuristic and PCR ad filters. */
public final class AdFilterResult {

    public final String main;
    public final String ads;
    public final int adCount;
    public final int adBreaks;
    public final List<String> adUrls;
    public final boolean removed;
    /** Set when the filter bailed out for an inconclusive reason. */
    public final String skipped;

    public AdFilterResult(String main, String ads, int adCount, int adBreaks,
                          List<String> adUrls, boolean removed, String skipped) {
        this.main = main;
        this.ads = ads;
        this.adCount = adCount;
        this.adBreaks = adBreaks;
        this.adUrls = adUrls == null ? Collections.<String>emptyList() : adUrls;
        this.removed = removed;
        this.skipped = skipped;
    }

    public static AdFilterResult unchanged(String text) {
        return unchanged(text, null);
    }

    public static AdFilterResult unchanged(String text, String reason) {
        return new AdFilterResult(text, "", 0, 0, Collections.<String>emptyList(), false, reason);
    }
}
