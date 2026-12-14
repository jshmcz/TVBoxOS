package xyz.doikki.videoplayer.adfilter;

import android.util.Log;

import java.io.IOException;
import java.util.Map;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Timeout;

/**
 * Wraps ExoPlayer's Call.Factory and rewrites HLS media playlists on the fly.
 * The player keeps resolving segment URLs against the original playlist URL,
 * so no player/subtitle/DRM code has to change. Playback is never broken by a
 * filter failure: any error returns the original playlist unchanged.
 * Compatible with OkHttp 3.12 (TVBoxOS).
 */
public final class AdFilterCallFactory implements Call.Factory {

    private static final String TAG = "AdFilter";
    private static final MediaType HLS = MediaType.parse("application/vnd.apple.mpegurl; charset=utf-8");

    private final Call.Factory delegate;
    private final PcrProbe probe;

    private AdFilterCallFactory(Call.Factory delegate, Map<String, String> headers) {
        this.delegate = delegate;
        AdFilter.get().setLogger(new AdFilter.Logger() {
            @Override public void log(String message) { Log.d(TAG, message); }
        });
        this.probe = new PcrProbeImpl(headers, new PcrProbeImpl.Logger() {
            @Override public void log(String message) { Log.d(TAG, message); }
        });
    }

    /** Idempotent wrapper: one probe cache per DataSource factory. */
    public static Call.Factory wrap(Call.Factory calls, Map<String, String> headers) {
        if (calls == null || calls instanceof AdFilterCallFactory) return calls;
        return new AdFilterCallFactory(calls, headers);
    }

    public static Call.Factory wrap(Call.Factory calls) {
        return wrap(calls, null);
    }

    @Override
    public Call newCall(Request request) {
        return new FilteredCall(delegate.newCall(request), request);
    }

    private final class FilteredCall implements Call {

        private final Call call;
        private final Request request;

        FilteredCall(Call call, Request request) {
            this.call = call;
            this.request = request;
        }

        @Override public Request request() { return request; }
        @Override public Response execute() throws IOException { return rewrite(call.execute()); }
        @Override public void enqueue(Callback callback) {
            call.enqueue(new Callback() {
                @Override public void onFailure(Call c, IOException e) { callback.onFailure(FilteredCall.this, e); }
                @Override public void onResponse(Call c, Response response) throws IOException {
                    callback.onResponse(FilteredCall.this, rewrite(response));
                }
            });
        }
        @Override public void cancel() { call.cancel(); }
        @Override public boolean isExecuted() { return call.isExecuted(); }
        @Override public boolean isCanceled() { return call.isCanceled(); }
        @Override public Timeout timeout() { return call.timeout(); }
        @Override public Call clone() { return new FilteredCall(call.clone(), request); }

        private Response rewrite(Response response) {
            if (response == null || response.body() == null) return response;
            String type = response.header("Content-Type");
            String url = request.url().toString().toLowerCase();
            boolean playlist = url.endsWith(".m3u8") || url.contains(".m3u8?")
                    || (type != null && type.toLowerCase().contains("mpegurl"));
            if (!playlist) return response;
            String encoding = response.header("Content-Encoding");
            if (encoding != null && !"identity".equalsIgnoreCase(encoding)) return response;

            ResponseBody originalBody = response.body();
            String text;
            try {
                text = originalBody.string();
            } catch (IOException e) {
                Log.d(TAG, "read playlist failed: " + e);
                return response;
            }
            Response.Builder builder = response.newBuilder().body(body(text))
                    .removeHeader("Content-Length").removeHeader("Content-Encoding");
            if (!AdFilterConfig.isEnabled()) return builder.build();
            try {
                AdFilterResult result = AdFilter.get().filter(text, response.request().url().toString(), probe);
                if (result.removed) {
                    Log.i(TAG, "removed " + result.adCount + " ad segments in "
                            + result.adBreaks + " breaks");
                    return builder.body(body(result.main)).build();
                }
            } catch (Throwable t) {
                Log.d(TAG, "filter failed, using original playlist: " + t);
            }
            return builder.build();
        }

        private ResponseBody body(String text) {
            return ResponseBody.create(HLS, text == null ? "" : text);
        }
    }
}
