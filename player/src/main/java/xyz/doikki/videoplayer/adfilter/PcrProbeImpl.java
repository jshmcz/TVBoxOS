package xyz.doikki.videoplayer.adfilter;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * OkHttp implementation of the PCR probe: fetches only the head of a TS
 * segment, decrypts AES-128-CBC when needed and reads the first PCR.
 * Successful readings are cached across episodes; failures are not cached.
 * Compatible with OkHttp 3.12 (TVBoxOS).
 */
public final class PcrProbeImpl implements PcrProbe {

    private static final int PROBE_BYTES = 2048;
    private static final int PROBE_MIN_BYTES = 188 * 8;
    private static final int PCR_CACHE_MAX = 3000;

    private final OkHttpClient client;
    private final Map<String, String> headers;
    private final Map<String, Long> pcrCache;
    private final Map<String, byte[]> keyCache;
    private final Logger logger;

    public interface Logger {
        void log(String message);
    }

    public PcrProbeImpl(Map<String, String> headers, Logger logger) {
        this.headers = headers == null ? Collections.<String, String>emptyMap() : headers;
        this.logger = logger;
        this.client = new OkHttpClient.Builder()
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(6, TimeUnit.SECONDS)
                .writeTimeout(6, TimeUnit.SECONDS)
                .build();
        this.pcrCache = Collections.synchronizedMap(new LinkedHashMap<String, Long>());
        this.keyCache = Collections.synchronizedMap(new LinkedHashMap<String, byte[]>());
    }

    private void log(String message) {
        if (logger != null) logger.log(message);
    }

    private static String shortUrl(String url) {
        return url.length() > 64 ? url.substring(0, 64) + "..." : url;
    }

    private Request.Builder builder(String url) {
        Request.Builder b = new Request.Builder().url(url).header("Range", "bytes=0-8191");
        for (Map.Entry<String, String> e : headers.entrySet()) b.header(e.getKey(), e.getValue());
        return b;
    }

    private byte[] readHead(Response response) throws IOException {
        ResponseBody body = response.body();
        if (body == null) return new byte[0];
        InputStream in = body.byteStream();
        byte[] out = new byte[PROBE_BYTES];
        int total = 0;
        try {
            while (total < PROBE_BYTES) {
                int n = in.read(out, total, PROBE_BYTES - total);
                if (n < 0) break;
                total += n;
            }
        } finally {
            try { in.close(); } catch (IOException ignored) { }
        }
        byte[] exact = new byte[total];
        System.arraycopy(out, 0, exact, 0, total);
        return exact;
    }

    private byte[] fetchKey(String uri) throws IOException {
        byte[] cached = keyCache.get(uri);
        if (cached != null) return cached;
        Request.Builder b = new Request.Builder().url(uri);
        for (Map.Entry<String, String> e : headers.entrySet()) b.header(e.getKey(), e.getValue());
        Response response = client.newCall(b.build()).execute();
        try {
            if (!response.isSuccessful()) return null;
            byte[] body = response.body() == null ? null : response.body().bytes();
            if (body == null || body.length < 16) return null;
            byte[] key = new byte[16];
            System.arraycopy(body, 0, key, 0, 16);
            keyCache.put(uri, key);
            return key;
        } finally {
            response.close();
        }
    }

    @Override
    public long probe(String url, HlsKey key) {
        Long cached;
        synchronized (pcrCache) { cached = pcrCache.get(url); }
        if (cached != null) {
            log("probe cache hit " + shortUrl(url));
            return cached;
        }
        Response response = null;
        try {
            response = client.newCall(builder(url).build()).execute();
            int code = response.code();
            if (!response.isSuccessful() && code != 206) {
                log("probe " + code + " " + shortUrl(url));
                return UNKNOWN;
            }
            byte[] buf = readHead(response);
            if (buf.length < PROBE_MIN_BYTES) {
                log("probe short " + buf.length + "B " + shortUrl(url));
                return UNKNOWN;
            }
            byte[] data = buf;
            if (key != null && key.decryptable()) {
                byte[] secret = fetchKey(key.uri);
                if (secret == null) {
                    log("key fail " + shortUrl(url));
                    return UNKNOWN;
                }
                byte[] iv = key.iv != null ? key.iv : new byte[16];
                try {
                    data = aesCbcDecrypt(buf, secret, iv);
                } catch (Exception e) {
                    log("key decrypt fail " + shortUrl(url));
                    return UNKNOWN;
                }
            }
            long pcr = TsPcr.firstPcr(data, data.length);
            if (pcr != UNKNOWN) cacheSet(url, pcr);
            log("probe " + shortUrl(url) + ": " + (pcr == UNKNOWN ? "no PCR in head" : "PCR ok"));
            return pcr;
        } catch (Throwable t) {
            log("probe fail " + shortUrl(url) + ": " + t);
            return UNKNOWN;
        } finally {
            if (response != null) response.close();
        }
    }

    private void cacheSet(String url, long pcr) {
        if (pcr == UNKNOWN) return;
        synchronized (pcrCache) {
            if (pcrCache.size() >= PCR_CACHE_MAX) {
                int n = PCR_CACHE_MAX / 4;
                java.util.Iterator<String> it = pcrCache.keySet().iterator();
                while (it.hasNext() && n-- > 0) it.remove();
            }
            pcrCache.put(url, pcr);
        }
    }

    private static byte[] aesCbcDecrypt(byte[] data, byte[] key, byte[] iv) throws Exception {
        int aligned = data.length - data.length % 16;
        if (aligned <= 0) return data;
        Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return cipher.doFinal(data, 0, aligned);
    }
}
