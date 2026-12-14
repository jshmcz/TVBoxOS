package xyz.doikki.videoplayer.adfilter;

import java.util.ArrayList;
import java.util.List;

/**
 * Dependency-free self test for the ad filter core. Run with plain javac/java:
 *   javac -d out main/*.java test/AdFilterSelfTest.java
 *   java -cp out com.fongmi.android.tv.adfilter.AdFilterSelfTest
 */
public final class AdFilterSelfTest {

    private static final String BASE = "http://cdn.test/live/index.m3u8";
    private static int passed;

    public static void main(String[] args) {
        AdFilter.get().setLogger(new AdFilter.Logger() {
            @Override public void log(String message) { System.out.println("  [log] " + message); }
        });
        urlMarkerGroup();
        interstitialGroup();
        leadInGroup();
        foreignDomainGroup();
        noFalsePositiveOnHomogeneousGroups();
        crlfAndReport();
        pcrClockRead();
        pcrLineageRemoval();
        heuristicWinsBeforePcr();
        System.out.println("AdFilterSelfTest: " + passed + " checks passed");
    }

    private static void check(String name, boolean condition) {
        if (!condition) throw new AssertionError("FAILED: " + name);
        passed++;
        System.out.println("ok - " + name);
    }

    private static String group(String prefix, String host, int count, double seconds) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            sb.append("#EXTINF:").append(seconds).append(",,\n");
            sb.append("http://").append(host).append('/').append(prefix).append(i).append(".ts\n");
        }
        return sb.toString();
    }

    private static String playlist(String... groups) {
        StringBuilder sb = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-ENDLIST\n");
        for (int i = 0; i < groups.length; i++) {
            if (i > 0) sb.append("#EXT-X-DISCONTINUITY\n");
            sb.append(groups[i]);
        }
        return sb.toString();
    }

    private static void urlMarkerGroup() {
        String text = playlist(group("main", "v.test", 3, 200),
                group("ad", "v.test/adjump", 2, 10), group("main2", "v.test", 3, 200));
        AdFilterResult r = HeuristicAdFilter.stripAdGroupsWithReport(text, BASE);
        check("URL marker ad group removed", r.removed && r.adCount == 2);
    }

    private static void interstitialGroup() {
        String text = playlist(group("main", "v.test", 3, 200),
                group("mid", "v.test", 1, 20), group("main2", "v.test", 3, 200));
        AdFilterResult r = HeuristicAdFilter.stripAdGroupsWithReport(text, BASE);
        check("two-long-one-short ad removed", r.removed && r.adCount == 1);
    }

    private static void leadInGroup() {
        String text = "#EXTM3U\n#EXT-X-DISCONTINUITY\n"
                + group("lead", "v.test", 2, 10) + "#EXT-X-DISCONTINUITY\n"
                + group("main", "v.test", 3, 60) + "#EXT-X-ENDLIST\n";
        AdFilterResult r = HeuristicAdFilter.stripAdGroupsWithReport(text, BASE);
        check("lead-in ad removed", r.removed && r.adCount == 2);
    }

    private static void foreignDomainGroup() {
        String text = playlist(group("main", "bf.modujx11.com", 10, 2),
                group("main1", "bf.modujx11.com", 10, 2), group("main2", "bf.modujx11.com", 10, 2),
                group("main3", "bf.modujx11.com", 10, 2), group("main4", "bf.modujx11.com", 10, 2),
                group("main5", "bf.modujx11.com", 10, 2), group("main6", "bf.modujx11.com", 10, 2),
                group("main7", "bf.modujx11.com", 10, 2), group("ad", "bf.modujx15.com", 20, 2));
        AdFilterResult r = HeuristicAdFilter.stripAdGroupsWithReport(text, BASE);
        check("foreign CDN ad group removed", r.removed && r.adCount == 20);
    }

    private static void noFalsePositiveOnHomogeneousGroups() {
        List<String> groups = new ArrayList<String>();
        for (int i = 0; i < 8; i++) groups.add(group("g" + i, "v.test", 10, 2));
        String text = playlist(groups.toArray(new String[0]));
        AdFilterResult r = HeuristicAdFilter.stripAdGroupsWithReport(text, BASE);
        check("homogeneous groups untouched", !r.removed && r.main.equals(text));
    }

    private static void crlfAndReport() {
        String text = playlist(group("main", "v.test", 3, 200),
                group("ad", "v.test/ads", 1, 10), group("main2", "v.test", 3, 200)).replace("\n", "\r\n");
        AdFilterResult r = HeuristicAdFilter.stripAdGroupsWithReport(text, BASE);
        check("CRLF playlist filtered with report", r.removed && r.adUrls.size() == 1
                && r.adUrls.get(0).contains("/ads/ad0.ts"));
    }

    private static void pcrClockRead() {
        byte[] ts = new byte[188 * 8];
        long value = 90000L * 100;
        for (int p = 0; p < 8; p++) ts[p * 188] = 0x47;
        ts[3] = 0x20;
        ts[4] = 7;
        ts[5] = 0x10;
        ts[6] = (byte) ((value >> 25) & 0xff);
        ts[7] = (byte) ((value >> 17) & 0xff);
        ts[8] = (byte) ((value >> 9) & 0xff);
        ts[9] = (byte) ((value >> 1) & 0xff);
        ts[10] = (byte) ((value & 1) << 7);
        check("TS PCR read", TsPcr.firstPcr(ts, ts.length) == value);
    }

    private static void pcrLineageRemoval() {
        StringBuilder sb = new StringBuilder("#EXTM3U\n#EXT-X-ENDLIST\n");
        for (int i = 0; i < 30; i++) {
            sb.append("#EXTINF:2,,\nhttp://v.test/s").append(i).append(".ts\n");
        }
        sb.append("#EXT-X-DISCONTINUITY\n");
        for (int i = 30; i < 35; i++) {
            sb.append("#EXTINF:2,,\nhttp://v.test/s").append(i).append(".ts\n");
        }
        PcrProbe probe = new PcrProbe() {
            @Override public long probe(String url, HlsKey key) {
                int i = Integer.parseInt(url.substring(url.lastIndexOf("/s") + 2, url.length() - 3));
                long base = i < 30 ? 1000L * 90000 : 500L * 90000;
                return base + (i < 30 ? i : i - 30) * 2L * 90000;
            }
        };
        AdFilterResult r = AdFilter.get().filter(sb.toString(), BASE, probe);
        check("PCR lineage ad removed", r.removed && r.adCount == 5 && r.adBreaks == 1);
        check("PCR result drops exactly the ad URLs", r.adUrls.size() == 5
                && r.adUrls.get(0).endsWith("s30.ts"));
    }

    private static void heuristicWinsBeforePcr() {
        String text = playlist(group("main", "v.test", 3, 200),
                group("ad", "v.test/advert", 1, 10), group("main2", "v.test", 3, 200));
        PcrProbe boom = new PcrProbe() {
            @Override public long probe(String url, HlsKey key) { throw new AssertionError("PCR must not run"); }
        };
        check("heuristic hit skips PCR probes", AdFilter.get().filter(text, BASE, boom).removed);
    }
}
