package xyz.doikki.videoplayer.adfilter;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Text-only ad heuristics ported from MoonTV heuristicAdFilter.ts (originally
 * LibreTV m3u8.ts). Zero network, zero probe latency. Order of confidence:
 * foreign-domain group -> URL marker -> interstitial duration -> lead-in.
 */
final class HeuristicAdFilter {

    private static final double LEAD_AD_MAX_SECONDS = 90;
    private static final int LEAD_AD_MAX_SEGMENTS = 20;
    private static final Pattern AD_URL_PATTERN = Pattern.compile("adjump|advert|/ads?/", Pattern.CASE_INSENSITIVE);
    private static final double INTERSTITIAL_MAX_SECONDS = 30;
    private static final double INTERSTITIAL_NEIGHBOR_MIN_SECONDS = 120;
    private static final double MAIN_DOMAIN_MIN_RATIO = 0.7;
    private static final double FOREIGN_MAX_RATIO = 0.25;
    private static final int MIN_MAIN_GROUPS = 5;
    private static final int MIN_SEGMENTS_FOR_FOREIGN = 60;
    private static final Pattern HOST_PATTERN = Pattern.compile("^https?://([^/]+)", Pattern.CASE_INSENSITIVE);

    private HeuristicAdFilter() {
    }

    private static final class Group {
        int start;
        int end;
        int discLine;
        double seconds;
        int count;
    }

    private static final class UrlGroup {
        final List<Integer> segIdx = new ArrayList<Integer>();
        final List<String> hosts = new ArrayList<String>();
    }

    /** Full encryption context must survive ad removal. */
    private static boolean contextLine(String line) {
        String t = line.trim();
        return t.startsWith("#EXT-X-KEY") || t.startsWith("#EXT-X-MAP");
    }

    private static boolean looksLikeAdUrl(String line) {
        return AD_URL_PATTERN.matcher(line.trim()).find();
    }

    private static String hostOf(String url) {
        java.util.regex.Matcher m = HOST_PATTERN.matcher(url.trim());
        if (!m.find()) return "";
        return m.group(1).replaceFirst(":\\d+$", "").toLowerCase();
    }

    private static List<Group> scanGroups(String[] lines) {
        List<Integer> disc = new ArrayList<Integer>();
        for (int i = 0; i < lines.length; i++) if (M3u8Util.isDisc(lines[i])) disc.add(i);
        List<Group> groups = new ArrayList<Group>();
        List<Integer> bounds = new ArrayList<Integer>();
        bounds.add(0);
        bounds.addAll(disc);
        bounds.add(lines.length);
        for (int k = 0; k + 1 < bounds.size(); k++) {
            int start = k == 0 ? 0 : bounds.get(k) + 1;
            int end = bounds.get(k + 1);
            Group g = new Group();
            g.start = start;
            g.end = end;
            g.discLine = k == 0 ? -1 : bounds.get(k);
            for (int i = start; i < end; i++) {
                double d = M3u8Util.extinf(lines[i]);
                if (d != 0 || lines[i].trim().startsWith("#EXTINF:")) g.seconds += d;
                else if (M3u8Util.isSegment(lines[i])) g.count++;
            }
            groups.add(g);
        }
        return groups;
    }

    private static String dropLines(String[] lines, boolean[] drop, String original) {
        boolean any = false;
        for (boolean d : drop) if (d) { any = true; break; }
        if (!any) return original;
        List<String> kept = new ArrayList<String>();
        for (int i = 0; i < lines.length; i++) if (!drop[i]) kept.add(lines[i]);
        return M3u8Util.joinLines(kept);
    }

    /** Layer 1: every segment in a DISCONTINUITY group has an ad URL marker. */
    private static String stripMarkedAdGroups(String content) {
        if (content.isEmpty()) return "";
        String[] lines = M3u8Util.splitLines(content);
        boolean[] drop = new boolean[lines.length];
        int i = 0;
        while (i < lines.length) {
            if (!M3u8Util.isDisc(lines[i])) { i++; continue; }
            int j = i + 1;
            int count = 0;
            boolean allAd = true;
            while (j < lines.length && !M3u8Util.isDisc(lines[j])) {
                if (M3u8Util.isSegment(lines[j])) {
                    count++;
                    if (!looksLikeAdUrl(lines[j])) allAd = false;
                }
                j++;
            }
            if (count > 0 && allAd) {
                drop[i] = true;
                for (int k = i + 1; k < j; k++) if (!contextLine(lines[k])) drop[k] = true;
            }
            i = j;
        }
        return dropLines(lines, drop, content);
    }

    /** Layer 2: a short group squeezed between two long groups. Evaluated once, no iteration. */
    private static String stripInterstitialAdGroups(String content) {
        if (content.isEmpty()) return "";
        String[] lines = M3u8Util.splitLines(content);
        List<Group> groups = scanGroups(lines);
        boolean[] drop = new boolean[lines.length];
        for (int k = 1; k < groups.size(); k++) {
            Group g = groups.get(k);
            Group prev = groups.get(k - 1);
            Group next = k + 1 < groups.size() ? groups.get(k + 1) : null;
            if (g.count == 0 || g.discLine < 0) continue;
            if (g.seconds <= 0 || g.seconds > INTERSTITIAL_MAX_SECONDS) continue;
            if (prev.seconds < INTERSTITIAL_NEIGHBOR_MIN_SECONDS) continue;
            if (next == null || next.seconds < INTERSTITIAL_NEIGHBOR_MIN_SECONDS) continue;
            drop[g.discLine] = true;
            for (int i = g.start; i < g.end; i++) if (!contextLine(lines[i])) drop[i] = true;
        }
        return dropLines(lines, drop, content);
    }

    /** Layer 3: a short first group before the first real content group. */
    private static String stripLeadAdGroup(String content) {
        if (content.isEmpty()) return "";
        String[] lines = M3u8Util.splitLines(content);
        List<Integer> disc = new ArrayList<Integer>();
        for (int i = 0; i < lines.length; i++) if (M3u8Util.isDisc(lines[i])) disc.add(i);
        if (disc.size() >= 4) {
            List<Integer> others = new ArrayList<Integer>();
            int leadSize = groupSize(lines, disc.get(0) + 1, disc.get(1));
            for (int g = 1; g < disc.size(); g++) {
                int to = g + 1 < disc.size() ? disc.get(g + 1) : lines.length;
                others.add(groupSize(lines, disc.get(g) + 1, to));
            }
            Collections.sort(others);
            int median = others.get(others.size() / 2);
            if (Math.abs(leadSize - median) <= Math.max(3, median * 0.5)) return content;
        }
        if (disc.isEmpty()) return content;
        int firstDisc = disc.get(0);
        for (int i = 0; i < firstDisc; i++) if (M3u8Util.isSegment(lines[i])) return content;
        if (disc.size() < 2) return content;
        int nextDisc = disc.get(1);
        double seconds = 0;
        int count = 0;
        for (int i = firstDisc + 1; i < nextDisc; i++) {
            double d = M3u8Util.extinf(lines[i]);
            if (d != 0 || lines[i].trim().startsWith("#EXTINF:")) seconds += d;
            else if (M3u8Util.isSegment(lines[i])) count++;
        }
        if (count == 0 || count > LEAD_AD_MAX_SEGMENTS) return content;
        if (seconds <= 0 || seconds > LEAD_AD_MAX_SECONDS) return content;

        List<String> kept = new ArrayList<String>();
        for (int i = 0; i < lines.length; i++) {
            if (i < firstDisc || i >= nextDisc) kept.add(lines[i]);
            else if (contextLine(lines[i])) kept.add(lines[i]);
        }
        List<String> out = new ArrayList<String>();
        boolean seenSegment = false;
        for (String line : kept) {
            if (!seenSegment && M3u8Util.isDisc(line)) continue;
            if (M3u8Util.isSegment(line)) seenSegment = true;
            out.add(line);
        }
        return M3u8Util.joinLines(out);
    }

    private static int groupSize(String[] lines, int from, int to) {
        int seg = 0;
        for (int k = from; k < to; k++) if (M3u8Util.isSegment(lines[k])) seg++;
        return seg;
    }

    /** Layer 4: a whole group hosted on a foreign CDN, main host >= 70%. */
    private static String stripForeignDomainAdGroups(String content) {
        if (content.isEmpty()) return "";
        String[] lines = M3u8Util.splitLines(content);
        List<UrlGroup> groups = new ArrayList<UrlGroup>();
        UrlGroup cur = new UrlGroup();
        for (int i = 0; i < lines.length; i++) {
            if (M3u8Util.isDisc(lines[i])) {
                groups.add(cur);
                cur = new UrlGroup();
            } else if (M3u8Util.isSegment(lines[i])) {
                cur.segIdx.add(i);
                cur.hosts.add(hostOf(lines[i]));
            }
        }
        groups.add(cur);

        Map<String, Integer> hostCount = new HashMap<String, Integer>();
        int total = 0;
        for (UrlGroup g : groups) {
            for (String h : g.hosts) {
                if (h.isEmpty()) continue;
                total++;
                Integer n = hostCount.get(h);
                hostCount.put(h, n == null ? 1 : n + 1);
            }
        }
        if (total < MIN_SEGMENTS_FOR_FOREIGN) return content;
        String mainHost = "";
        int mainCount = 0;
        for (Map.Entry<String, Integer> e : hostCount.entrySet()) {
            if (e.getValue() > mainCount) {
                mainCount = e.getValue();
                mainHost = e.getKey();
            }
        }
        if (mainHost.isEmpty() || mainCount / (double) total < MAIN_DOMAIN_MIN_RATIO) return content;
        if ((total - mainCount) / (double) total > FOREIGN_MAX_RATIO) return content;
        int mainGroups = 0;
        for (UrlGroup g : groups) {
            if (g.hosts.contains(mainHost)) mainGroups++;
        }
        if (mainGroups < MIN_MAIN_GROUPS) return content;

        boolean[] drop = new boolean[lines.length];
        int dropped = 0;
        for (UrlGroup g : groups) {
            if (g.segIdx.isEmpty()) continue;
            if (g.hosts.contains(mainHost) || g.hosts.contains("")) continue;
            String first = g.hosts.get(0);
            boolean same = true;
            for (String h : g.hosts) if (!first.equals(h)) { same = false; break; }
            if (!same) continue;
            for (Integer idx : g.segIdx) {
                drop[idx] = true;
                if (idx - 1 >= 0 && lines[idx - 1].trim().startsWith("#EXTINF")) drop[idx - 1] = true;
                dropped++;
            }
        }
        return dropped == 0 ? content : dropLines(lines, drop, content);
    }

    private static String stripLeadingDisc(String content) {
        String[] lines = M3u8Util.splitLines(content);
        int firstSeg = -1;
        for (int i = 0; i < lines.length; i++) if (M3u8Util.isSegment(lines[i])) { firstSeg = i; break; }
        if (firstSeg <= 0) return content;
        List<String> kept = new ArrayList<String>();
        for (int i = 0; i < lines.length; i++) {
            if (i < firstSeg && M3u8Util.isDisc(lines[i])) continue;
            kept.add(lines[i]);
        }
        return kept.size() == lines.length ? content : M3u8Util.joinLines(kept);
    }

    static String stripAdGroups(String content) {
        if (content == null || content.isEmpty()) return "";
        String noForeign = stripForeignDomainAdGroups(content);
        String marked = stripMarkedAdGroups(noForeign);
        String interstitial = stripInterstitialAdGroups(marked);
        return stripLeadingDisc(stripLeadAdGroup(interstitial));
    }

    /** Same judgement as stripAdGroups plus a report of the removed segments. */
    static AdFilterResult stripAdGroupsWithReport(String content, String baseUrl) {
        if (content == null || content.isEmpty()) return AdFilterResult.unchanged("");
        String main = stripAdGroups(content);
        if (main.equals(content)) return AdFilterResult.unchanged(content);

        String[] orig = M3u8Util.splitLines(content);
        String[] filtered = M3u8Util.splitLines(main);
        boolean[] removed = new boolean[orig.length];
        int j = 0;
        for (int i = 0; i < orig.length; i++) {
            if (j < filtered.length && orig[i].equals(filtered[j])) j++;
            else removed[i] = true;
        }

        List<String> adUrls = new ArrayList<String>();
        List<String> adLines = new ArrayList<String>();
        adLines.add("#EXTM3U");
        Set<Integer> removedSet = new HashSet<Integer>();
        for (int i = 0; i < removed.length; i++) if (removed[i]) removedSet.add(i);
        int adBreaks = 0;
        int lastAdSeg = -2;
        for (int idx = 0; idx < orig.length; idx++) {
            if (!removed[idx]) continue;
            String t = orig[idx].trim();
            if (!M3u8Util.isSegment(orig[idx])) {
                if (contextLine(orig[idx])) adLines.add(orig[idx]);
                continue;
            }
            boolean keptBetween = false;
            if (lastAdSeg >= 0) {
                for (int k = lastAdSeg + 1; k < idx; k++) {
                    if (M3u8Util.isSegment(orig[k]) && !removedSet.contains(k)) { keptBetween = true; break; }
                }
            }
            if (lastAdSeg < 0 || keptBetween) adBreaks++;
            lastAdSeg = idx;
            adUrls.add(M3u8Util.resolveUrl(baseUrl, t));
            if (idx - 1 >= 0 && orig[idx - 1].trim().startsWith("#EXTINF")) adLines.add(orig[idx - 1]);
            adLines.add(orig[idx]);
        }
        if (adUrls.isEmpty()) return AdFilterResult.unchanged(content);
        adLines.add(M3u8Util.ENDLIST);
        return new AdFilterResult(main, M3u8Util.joinLines(adLines), adUrls.size(),
                Math.max(adBreaks, 1), adUrls, true, null);
    }
}
