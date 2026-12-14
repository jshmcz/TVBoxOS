package xyz.doikki.videoplayer.adfilter;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * PCR-clock ad detector ported from MoonTV pcrAdFilterOrig.ts.
 * Finds separately muxed ad clips whose TS PCR clock restarts, then rebuilds
 * the playlist. All probes go through {@link PcrProbe} so the caller controls
 * networking, headers and caching.
 */
final class PcrAdFilter {

    private static final long TICKS_PER_SECOND = 90000L;
    private static final int MIN_SEGMENTS = 20;
    private static final int MAX_SEGMENTS = 3000;
    private static final int MIN_ON_DEMAND_SECONDS = 120;
    private static final int MIN_LINEAGES = 2;
    private static final int MAX_REQUESTS = 400;
    private static final int CONCURRENCY = 12;
    private static final int COARSE_ANCHORS = 28;
    private static final int MAX_ANCHORS = 400;
    private static final int MIN_BLOCK_ANCHORS = 4;
    private static final int MAX_RANGES = 60;
    private static final int MIN_RESET_SAMPLE = 4;
    private static final int MIN_READABLE_RATIO = 3;
    private static final double MAX_AD_SECONDS = 180;
    private static final double MAX_AD_RATIO = 0.15;
    private static final double MAX_TOTAL_AD_RATIO = 0.25;
    private static final double TOLERANCE_SECONDS = 1.0;

    private PcrAdFilter() {
    }

    private static final class Lineage {
        final int firstSegment;
        final List<int[]> ranges = new ArrayList<int[]>();
        double expected;
        double duration;

        Lineage(int firstSegment) {
            this.firstSegment = firstSegment;
        }
    }

    private static final class Ctx {
        final PcrProbe probe;
        final Log log;
        final Map<Integer, Long> caches = new java.util.concurrent.ConcurrentHashMap<Integer, Long>();
        final java.util.concurrent.atomic.AtomicInteger requests = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger unreadable = new java.util.concurrent.atomic.AtomicInteger();

        Ctx(PcrProbe probe, Log log) {
            this.probe = probe;
            this.log = log;
        }

        long pcrOf(int index, List<HlsSegment> segments) {
            Long cached = caches.get(index);
            if (cached != null) return cached;
            if (requests.incrementAndGet() > MAX_REQUESTS) return PcrProbe.UNKNOWN;
            HlsSegment s = segments.get(index);
            long value;
            try {
                value = probe.probe(s.url, s.key);
            } catch (Throwable t) {
                value = PcrProbe.UNKNOWN;
            }
            caches.put(index, value);
            if (value == PcrProbe.UNKNOWN) unreadable.incrementAndGet();
            return value;
        }
    }

    interface Log {
        void log(String message);
    }

    private static boolean continuous(Ctx ctx, int from, int to, List<HlsSegment> segments) {
        long a = ctx.pcrOf(from, segments);
        long b = ctx.pcrOf(to, segments);
        if (a == PcrProbe.UNKNOWN || b == PcrProbe.UNKNOWN) return false;
        double expected = a / 90000.0 + (segments.get(to).startTime - segments.get(from).startTime);
        return Math.abs(b / 90000.0 - expected) <= TOLERANCE_SECONDS;
    }

    private static List<Integer> uniformGrid(int count, int limit) {
        List<Integer> out = new ArrayList<Integer>();
        if (count <= limit) {
            for (int i = 0; i < count; i++) out.add(i);
            return out;
        }
        int step = Math.max(1, (int) Math.ceil(count / (double) limit));
        for (int i = 0; i < count; i += step) out.add(i);
        return out;
    }

    private static List<Integer> capAnchors(List<Integer> list, int limit) {
        if (list.size() <= limit) return list;
        int step = Math.max(1, (int) Math.ceil(list.size() / (double) limit));
        List<Integer> out = new ArrayList<Integer>();
        for (int i = 0; i < list.size(); i += step) out.add(list.get(i));
        if (!out.get(out.size() - 1).equals(list.get(list.size() - 1))) out.add(list.get(list.size() - 1));
        return out;
    }

    private static boolean keyIsSoleOwner(List<HlsSegment> segments, boolean[] removed, int keyLine) {
        int governed = 0;
        for (int i = 0; i < segments.size(); i++) {
            if (segments.get(i).keyLineIndex != keyLine) continue;
            governed++;
            if (!removed[i]) return false;
        }
        return governed > 0;
    }

    private static String[] rebuild(String[] lines, List<HlsSegment> segments,
                                    boolean[] removed, double[] clockOf) {
        boolean[] drop = new boolean[lines.length];
        for (int i = 0; i < segments.size(); i++) {
            if (!removed[i]) continue;
            HlsSegment s = segments.get(i);
            for (int line = s.tagStartIndex; line <= s.lineIndex; line++) drop[line] = true;
            int kl = s.keyLineIndex;
            if (kl >= 0 && keyIsSoleOwner(segments, removed, kl)) drop[kl] = true;
        }

        int[] before = new int[segments.size()];
        int[] after = new int[segments.size()];
        ArraysFill(before, -1);
        ArraysFill(after, -1);
        int nearest = -1;
        for (int i = 0; i < segments.size(); i++) {
            if (!removed[i]) nearest = i;
            before[i] = nearest;
        }
        nearest = -1;
        for (int i = segments.size() - 1; i >= 0; i--) {
            if (!removed[i]) nearest = i;
            after[i] = nearest;
        }
        for (int i = 0; i < segments.size(); i++) {
            if (i == 0) {
                if (!removed[0]) continue;
            } else if (!removed[i - 1] && !removed[i]) continue;
            int discLine = M3u8Util.discBefore(lines, segments.get(i).tagStartIndex);
            if (discLine < 0) continue;
            int left = i > 0 ? before[i - 1] : -1;
            int right = after[i];
            if (left < 0 || right < 0) { drop[discLine] = true; continue; }
            double lc = clockOf[left];
            double rc = clockOf[right];
            if (Double.isNaN(lc) || Double.isNaN(rc)) continue;
            if (Math.abs(rc - (lc + segments.get(left).duration)) <= TOLERANCE_SECONDS) drop[discLine] = true;
        }

        StringBuilder main = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (drop[i]) continue;
            if (main.length() > 0) main.append('\n');
            main.append(lines[i]);
        }

        Set<Integer> adLineSet = new HashSet<Integer>();
        for (int i = 0; i < segments.size(); i++) {
            if (!removed[i]) continue;
            HlsSegment s = segments.get(i);
            for (int line = s.tagStartIndex; line <= s.lineIndex; line++) adLineSet.add(line);
            if (s.keyLineIndex >= 0) adLineSet.add(s.keyLineIndex);
        }
        Map<Integer, HlsSegment> byLine = new HashMap<Integer, HlsSegment>();
        for (HlsSegment s : segments) byLine.put(s.lineIndex, s);
        List<Integer> sorted = new ArrayList<Integer>(adLineSet);
        Collections.sort(sorted);
        StringBuilder ads = new StringBuilder("#EXTM3U");
        for (Integer lineIdx : sorted) {
            HlsSegment seg = byLine.get(lineIdx);
            if (seg != null) {
                for (int l = seg.tagStartIndex; l <= seg.lineIndex; l++) {
                    ads.append('\n').append(l == seg.lineIndex ? seg.url : lines[l]);
                }
            } else {
                ads.append('\n').append(lineIdx < lines.length ? lines[lineIdx] : "");
            }
        }
        ads.append('\n').append(M3u8Util.ENDLIST);
        return new String[]{main.toString(), ads.toString()};
    }

    private static void ArraysFill(int[] array, int value) {
        for (int i = 0; i < array.length; i++) array[i] = value;
    }

    static AdFilterResult filter(String text, String baseUrl, PcrProbe probe, Log log) {
        final Ctx ctx = new Ctx(probe, log);
        if (text.contains(M3u8Util.STREAM_INF)) {
            log.log("skip: multivariant master");
            return AdFilterResult.unchanged(text, "master");
        }
        String[] lines = M3u8Util.splitLines(text);
        final List<HlsSegment> segments = M3u8Util.parseSegments(lines, baseUrl);
        double duration = segments.isEmpty() ? 0
                : segments.get(segments.size() - 1).startTime + segments.get(segments.size() - 1).duration;
        boolean endlist = text.contains(M3u8Util.ENDLIST);
        boolean explicitVod = text.contains("#EXT-X-PLAYLIST-TYPE:VOD");

        if (segments.size() < MIN_SEGMENTS) {
            log.log("skip: only " + segments.size() + " segments");
            return AdFilterResult.unchanged(text, "few segments");
        }
        if (segments.size() > MAX_SEGMENTS) {
            log.log("skip: " + segments.size() + " segments exceeds filter capacity");
            return AdFilterResult.unchanged(text, "capacity");
        }
        if (!endlist && !explicitVod && duration < MIN_ON_DEMAND_SECONDS) {
            log.log("skip: looks like a live window (" + Math.round(duration) + "s)");
            return AdFilterResult.unchanged(text, "live window");
        }

        ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY);
        try {
            int last = segments.size() - 1;
            if (continuous(ctx, 0, last, segments)) {
                log.log("single mux (first/last continuous), no ad");
                return AdFilterResult.unchanged(text);
            }

            List<Integer> blockStarts = new ArrayList<Integer>();
            blockStarts.add(0);
            for (int i = 1; i < segments.size(); i++) {
                if (M3u8Util.discBefore(lines, segments.get(i).tagStartIndex) >= 0) blockStarts.add(i);
            }
            List<Integer> anchors = blockStarts.size() >= MIN_BLOCK_ANCHORS
                    ? new ArrayList<Integer>(blockStarts) : uniformGrid(segments.size(), MAX_ANCHORS);
            anchors = capAnchors(anchors, MAX_ANCHORS);
            if (!anchors.get(anchors.size() - 1).equals(last)) anchors.add(last);

            int gridStep = Math.max(1, (int) Math.ceil((anchors.size() - 1) / (double) COARSE_ANCHORS));
            List<Integer> coarse = new ArrayList<Integer>();
            for (int i = 0; i < anchors.size(); i += gridStep) coarse.add(i);
            if (!coarse.get(coarse.size() - 1).equals(anchors.size() - 1)) coarse.add(anchors.size() - 1);

            List<Future<?>> wave = new ArrayList<Future<?>>();
            for (Integer i : coarse) {
                final int idx = anchors.get(i);
                wave.add(pool.submit(new Callable<Void>() {
                    @Override public Void call() { ctx.pcrOf(idx, segments); return null; }
                }));
            }
            for (Future<?> f : wave) {
                try { f.get(); } catch (Exception ignored) { }
            }

            int brokenIntervals = 0;
            for (int k = 0; k + 1 < coarse.size(); k++) {
                if (!continuous(ctx, anchors.get(coarse.get(k)), anchors.get(coarse.get(k + 1)), segments)) brokenIntervals++;
            }
            int intervals = coarse.size() - 1;
            if (intervals >= MIN_RESET_SAMPLE && brokenIntervals * 2 > intervals) {
                log.log("skip: clock resets on most intervals (" + brokenIntervals + "/" + intervals + ")");
                return AdFilterResult.unchanged(text, "clock resets");
            }

            List<int[]> ranges = new ArrayList<int[]>();
            int from = 0;
            int coarsePos = 0;
            int cursor = 0;
            while (from < last) {
                while (cursor < anchors.size() && anchors.get(cursor) < from) cursor++;
                while (coarsePos < coarse.size() && anchors.get(coarse.get(coarsePos)) <= from) coarsePos++;
                if (coarsePos >= coarse.size()) {
                    ranges.add(new int[]{from, last});
                    break;
                }
                int hiAnchor = coarse.get(coarsePos);
                if (continuous(ctx, from, anchors.get(hiAnchor), segments)) {
                    coarsePos++;
                    continue;
                }
                int loAnchor = Math.min(cursor, hiAnchor);
                int loSeg = from;
                int hiSeg = anchors.get(hiAnchor);
                if (loAnchor < hiAnchor) {
                    if (continuous(ctx, from, anchors.get(loAnchor), segments)) {
                        int a = loAnchor;
                        int b = hiAnchor;
                        while (a + 1 < b) {
                            int mid = (a + b) >> 1;
                            if (continuous(ctx, from, anchors.get(mid), segments)) a = mid;
                            else b = mid;
                        }
                        loSeg = anchors.get(a);
                        hiSeg = anchors.get(b);
                    } else {
                        hiSeg = anchors.get(loAnchor);
                    }
                }
                while (loSeg + 1 < hiSeg) {
                    int mid = (loSeg + hiSeg) >> 1;
                    if (continuous(ctx, from, mid, segments)) loSeg = mid;
                    else hiSeg = mid;
                }
                ranges.add(new int[]{from, hiSeg - 1});
                from = hiSeg;
                if (ctx.requests.get() < ctx.unreadable.get() * MIN_READABLE_RATIO) {
                    log.log("skip: only " + (ctx.requests.get() - ctx.unreadable.get()) + " of " + ctx.requests.get() + " readings usable");
                    return AdFilterResult.unchanged(text, "readings unusable");
                }
                if (ranges.size() > MAX_RANGES) {
                    log.log("skip: clock resets on most blocks");
                    return AdFilterResult.unchanged(text, "clock resets");
                }
            }
            if (ranges.isEmpty()) ranges.add(new int[]{0, last});

            List<Lineage> lineages = new ArrayList<Lineage>();
            double[] clockOfSegment = new double[segments.size()];
            Arrays.fill(clockOfSegment, Double.NaN);
            for (int[] range : ranges) {
                int rs = range[0];
                int re = range[1];
                Long reading = ctx.caches.get(rs);
                double base = ((reading == null ? PcrProbe.UNKNOWN : reading) / 90000.0);
                if (reading != null && reading != PcrProbe.UNKNOWN) {
                    for (int i = rs; i <= re; i++) {
                        clockOfSegment[i] = base + (segments.get(i).startTime - segments.get(rs).startTime);
                    }
                }
                double span = segments.get(re).startTime + segments.get(re).duration - segments.get(rs).startTime;
                Lineage best = null;
                double bestDelta = TOLERANCE_SECONDS;
                if (reading != null && reading != PcrProbe.UNKNOWN) {
                    for (Lineage lineage : lineages) {
                        double delta = Math.abs(base - lineage.expected);
                        if (delta <= bestDelta) { best = lineage; bestDelta = delta; }
                    }
                }
                if (best == null) {
                    best = new Lineage(rs);
                    lineages.add(best);
                }
                best.duration += span;
                best.ranges.add(new int[]{rs, re});
                best.expected = base + span;
            }
            if (lineages.size() < MIN_LINEAGES) {
                log.log("skip: single lineage (no separately muxed clip)");
                return AdFilterResult.unchanged(text);
            }

            double total = segments.get(last).startTime + segments.get(last).duration;
            Lineage feature = lineages.get(0);
            for (Lineage l : lineages) if (l.duration > feature.duration) feature = l;
            List<Lineage> ads = new ArrayList<Lineage>();
            for (Lineage it : lineages) {
                if (it.firstSegment == feature.firstSegment) continue;
                if (it.duration >= MAX_AD_SECONDS) continue;
                if (it.duration >= total * MAX_AD_RATIO) continue;
                if (it.duration * 2 >= feature.duration) continue;
                ads.add(it);
            }
            if (ads.isEmpty()) {
                log.log("skip: no short lineage looks like an ad");
                return AdFilterResult.unchanged(text);
            }
            double adTotal = 0;
            for (Lineage ad : ads) adTotal += ad.duration;
            if (adTotal > total * MAX_TOTAL_AD_RATIO) {
                log.log("skip: ad total exceeds safety cap");
                return AdFilterResult.unchanged(text, "ad cap");
            }

            boolean[] removed = new boolean[segments.size()];
            for (Lineage ad : ads) {
                for (int[] range : ad.ranges) {
                    for (int i = range[0]; i <= range[1]; i++) removed[i] = true;
                }
            }
            String[] result = rebuild(lines, segments, removed, clockOfSegment);
            int removedSegments = 0;
            for (boolean b : removed) if (b) removedSegments++;
            int discBefore = 0;
            for (String line : lines) if (M3u8Util.isDisc(line)) discBefore++;
            int discAfter = 0;
            for (String line : M3u8Util.splitLines(result[0])) if (M3u8Util.isDisc(line)) discAfter++;
            log.log("removed " + removedSegments + " segments (" + ads.size() + " breaks), disc "
                    + discBefore + " -> " + discAfter + ", anchors=" + anchors.size() + ", requests=" + ctx.requests.get());

            List<String> adUrls = new ArrayList<String>();
            for (int i = 0; i < segments.size(); i++) if (removed[i]) adUrls.add(segments.get(i).url);
            return new AdFilterResult(result[0], result[1], removedSegments, ads.size(), adUrls, true, null);
        } finally {
            pool.shutdownNow();
        }
    }
}
