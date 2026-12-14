package xyz.doikki.videoplayer.adfilter;

/** One media segment with the playlist lines that describe it. */
public final class HlsSegment {

    public final int lineIndex;
    public final int tagStartIndex;
    public final String url;
    public final double startTime;
    public final double duration;
    public final HlsKey key;
    public final int keyLineIndex;
    public final int mediaSequence;

    public HlsSegment(int lineIndex, int tagStartIndex, String url, double startTime,
                      double duration, HlsKey key, int keyLineIndex, int mediaSequence) {
        this.lineIndex = lineIndex;
        this.tagStartIndex = tagStartIndex;
        this.url = url;
        this.startTime = startTime;
        this.duration = duration;
        this.key = key;
        this.keyLineIndex = keyLineIndex;
        this.mediaSequence = mediaSequence;
    }
}
