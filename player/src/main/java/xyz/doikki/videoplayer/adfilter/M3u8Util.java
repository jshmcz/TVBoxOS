package xyz.doikki.videoplayer.adfilter;

import java.net.MalformedURLException;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Playlist parsing helpers shared by the heuristic and PCR filters. */
final class M3u8Util {

    static final String ENDLIST = "#EXT-X-ENDLIST";
    static final String DISCONTINUITY = "#EXT-X-DISCONTINUITY";
    static final String STREAM_INF = "#EXT-X-STREAM-INF";
    static final Pattern LINE_BREAK = Pattern.compile("\r\n|\n|\r");
    static final Pattern EXTINF = Pattern.compile("^#EXTINF:([\\d.]+)");

    private M3u8Util() {
    }

    static String[] splitLines(String text) {
        return LINE_BREAK.split(text, -1);
    }

    static String joinLines(List<String> lines) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(lines.get(i));
        }
        return sb.toString();
    }

    static boolean isDisc(String line) {
        return DISCONTINUITY.equals(line.trim());
    }

    static boolean isSegment(String line) {
        String t = line.trim();
        return t.length() > 0 && !t.startsWith("#");
    }

    static double extinf(String line) {
        java.util.regex.Matcher m = EXTINF.matcher(line.trim());
        if (!m.find()) return 0;
        try {
            return Double.parseDouble(m.group(1));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static String resolveUrl(String baseUrl, String url) {
        try {
            return new URL(new URL(baseUrl), url).toString();
        } catch (MalformedURLException e) {
            return url;
        }
    }

    static double parseDuration(String line) {
        String v = line.substring(line.indexOf(':') + 1).split(",")[0].trim();
        try {
            return Double.parseDouble(v);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static long parseLong(String line) {
        String v = line.substring(line.indexOf(':') + 1).trim();
        try {
            return (long) Double.parseDouble(v);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static String attrAfter(String line, String key) {
        int idx = line.indexOf(key + "=");
        if (idx < 0) return "";
        String rest = line.substring(idx + key.length() + 1);
        if (rest.startsWith("\"")) {
            int end = rest.indexOf('"', 1);
            return end > 0 ? rest.substring(1, end) : rest.substring(1);
        }
        int comma = rest.indexOf(',');
        return comma > 0 ? rest.substring(0, comma) : rest;
    }

    static byte[] hexToBytes(String text) {
        byte[] out = new byte[text.length() / 2];
        for (int i = 0; i + 1 < text.length(); i += 2) {
            try {
                out[i / 2] = (byte) Integer.parseInt(text.substring(i, i + 2), 16);
            } catch (NumberFormatException e) {
                out[i / 2] = 0;
            }
        }
        return out;
    }

    static byte[] sequenceAsIv(long sequence) {
        byte[] out = new byte[16];
        for (int i = 0; i < 8; i++) out[15 - i] = (byte) ((sequence >>> (8 * i)) & 0xff);
        return out;
    }

    static HlsKey parseKey(String line, long sequence, String baseUrl) {
        String method = attrAfter(line, "METHOD");
        if (!"AES-128".equalsIgnoreCase(method)) return new HlsKey(method, "", null, false);
        String uri = attrAfter(line, "URI");
        String ivText = attrAfter(line, "IV").trim();
        byte[] iv = null;
        if (ivText.toLowerCase().startsWith("0x") && ivText.length() == 34) {
            iv = hexToBytes(ivText.substring(2));
        }
        return new HlsKey(method, resolveUrl(baseUrl, uri), iv != null ? iv : sequenceAsIv(sequence), iv != null);
    }

    private static boolean isSegmentTag(String line) {
        return line.startsWith("#EXTINF") || line.startsWith("#EXT-X-BYTERANGE")
                || line.startsWith("#EXT-X-PROGRAM-DATE-TIME");
    }

    static int tagStart(String[] lines, int urlLineIndex) {
        int start = urlLineIndex;
        for (int i = urlLineIndex - 1; i >= 0; i--) {
            String line = lines[i].trim();
            if (line.length() == 0) continue;
            if (!isSegmentTag(line)) break;
            start = i;
        }
        return start;
    }

    static int discBefore(String[] lines, int from) {
        for (int i = from - 1; i >= 0; i--) {
            String line = lines[i].trim();
            if (line.length() == 0) continue;
            if (!line.startsWith("#")) return -1;
            if (DISCONTINUITY.equals(line)) return i;
        }
        return -1;
    }

    static List<HlsSegment> parseSegments(String[] lines, String baseUrl) {
        List<HlsSegment> segments = new ArrayList<HlsSegment>();
        double elapsed = 0;
        double duration = 0;
        long mediaSequence = 0;
        HlsKey key = null;
        int keyLine = -1;
        for (int index = 0; index < lines.length; index++) {
            String line = lines[index].trim();
            if (line.length() == 0) continue;
            if (line.startsWith("#")) {
                if (line.startsWith("#EXTINF")) duration = parseDuration(line);
                else if (line.startsWith("#EXT-X-MEDIA-SEQUENCE")) mediaSequence = parseLong(line);
                else if (line.startsWith("#EXT-X-KEY")) {
                    key = parseKey(line, mediaSequence + segments.size(), baseUrl);
                    keyLine = index;
                }
                continue;
            }
            segments.add(new HlsSegment(index, tagStart(lines, index), resolveUrl(baseUrl, line),
                    elapsed, duration, key, keyLine, (int) (mediaSequence + segments.size())));
            elapsed += duration;
            duration = 0;
        }
        return segments;
    }
}
