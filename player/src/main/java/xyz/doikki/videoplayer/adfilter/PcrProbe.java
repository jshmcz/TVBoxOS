package xyz.doikki.videoplayer.adfilter;

/** Reads the first PCR (90kHz ticks) of a segment; UNKNOWN when unreadable. */
public interface PcrProbe {

    long UNKNOWN = -1L;

    long probe(String url, HlsKey key);
}
