package xyz.doikki.videoplayer.adfilter;

/** An #EXT-X-KEY entry resolved against the playlist URL. */
public final class HlsKey {

    public final String method;
    public final String uri;
    /** 16-byte IV, explicit or derived from the media sequence. */
    public final byte[] iv;
    public final boolean ivExplicit;

    public HlsKey(String method, String uri, byte[] iv, boolean ivExplicit) {
        this.method = method;
        this.uri = uri;
        this.iv = iv;
        this.ivExplicit = ivExplicit;
    }

    public boolean decryptable() {
        return "AES-128".equalsIgnoreCase(method) && uri != null && !uri.isEmpty();
    }
}
