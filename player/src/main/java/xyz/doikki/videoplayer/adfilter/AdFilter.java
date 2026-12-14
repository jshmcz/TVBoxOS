package xyz.doikki.videoplayer.adfilter;

/** Two-engine composition: text heuristics first, PCR clock detection as fallback. */
public final class AdFilter {

    public interface Logger {
        void log(String message);
    }

    private static final AdFilter INSTANCE = new AdFilter();

    private volatile Logger logger;

    private AdFilter() {
    }

    public static AdFilter get() {
        return INSTANCE;
    }

    public void setLogger(Logger logger) {
        this.logger = logger;
    }

    private void log(String message) {
        Logger l = logger;
        if (l != null) l.log(message);
    }

    public AdFilterResult filter(String text, String baseUrl, PcrProbe probe) {
        if (text == null || text.isEmpty() || text.contains(M3u8Util.STREAM_INF)) {
            return AdFilterResult.unchanged(text == null ? "" : text, "master or empty");
        }
        AdFilterResult heuristic = HeuristicAdFilter.stripAdGroupsWithReport(text, baseUrl);
        if (heuristic.removed) {
            log("[AdFilter] heuristic hit: removed " + heuristic.adBreaks + " breaks / "
                    + heuristic.adCount + " segments, skipped PCR");
            return heuristic;
        }
        log("[AdFilter] heuristic miss, falling back to PCR clock detection");
        return PcrAdFilter.filter(text, baseUrl, probe, new PcrAdFilter.Log() {
            @Override public void log(String message) { AdFilter.this.log("[PCR] " + message); }
        });
    }
}
