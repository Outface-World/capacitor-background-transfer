package io.github.sandman92.backgroundtransfer;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Sends a file to a resumable upload session that the app has already
 * started (Firebase Storage's {@code X-Goog-Upload-*} protocol): asks the
 * server how many bytes it holds, then sends every remaining byte in one
 * {@code upload, finalize} request, streamed from the file in place. An
 * attempt cut off part-way asks again and carries on from what the server
 * kept. No {@code Authorization} header is sent unless the caller passes one
 * in {@code headers}.
 *
 * Plain Java (no Android types), so it runs under JUnit against a local
 * server.
 */
public final class Uploader implements UploadAdapter {

    private final int retries;
    private final long backoffMillis;

    public Uploader() {
        this(3, 2000);
    }

    /** {@code retries} after a dropped connection, the first wait {@code backoffMillis}, doubling. */
    public Uploader(int retries, long backoffMillis) {
        this.retries = retries;
        this.backoffMillis = backoffMillis;
    }

    /** What the server holds. */
    public static final class Status {

        public final long received;
        public final boolean isFinal;

        Status(long received, boolean isFinal) {
            this.received = received;
            this.isFinal = isFinal;
        }
    }

    /**
     * Uploads {@code file} to {@code url}. Returns the file's size once the
     * server has finalized it. Network errors are retried {@code retries}
     * times from the server's offset before giving up with {@code network}.
     */
    @Override
    public long run(TransferRecord r, Progress progress) throws TransferException {
        return run(r.url, new File(r.path), r.headers, progress);
    }

    public long run(String url, File file, Map<String, String> headers, Progress progress) throws TransferException {
        long[] held = { -1, -1 };
        try {
            return UploadAdapters.withRetries(retries, backoffMillis, progress, () -> attempt(url, file, headers, progress, held));
        } catch (TransferException e) {
            // A run ends on the offset the session last confirmed, not on what its request wrote:
            // the Runner measures headway between runs by it.
            if (held[0] >= 0) progress.onBytes(UploadAdapters.pending(held[0], held[1]), held[1]);
            throw e;
        }
    }

    /** One query and one request; {@code held} gets the offset the query confirmed and the file's size. */
    private long attempt(String url, File file, Map<String, String> headers, Progress progress, long[] held) throws TransferException {
        if (!file.isFile()) throw new TransferException(TransferException.Reason.FILE_MISSING, "no file at " + file);
        long total = file.length();
        Status status = query(url, headers, progress);
        if (status.received > total) {
            throw new TransferException(
                TransferException.Reason.SIZE_MISMATCH,
                "server holds " + status.received + " of a " + total + "-byte file"
            );
        }
        if (status.isFinal) {
            // A closed session isn't proof the object was accepted: the Firebase Storage emulator, for
            // one, closes it even when security rules refuse the finalize. The app checks the object's metadata with its token.
            throw new TransferException(
                TransferException.Reason.SESSION_CLOSED,
                "the session was already closed at " + status.received + " of " + total + " bytes"
            );
        }
        final long offset = status.received;
        held[0] = offset;
        held[1] = total;
        progress.onBytes(UploadAdapters.pending(offset, total), total);
        Pause.check(progress);
        Http.Answer a = Http.send(
            "POST",
            url,
            uploadHeaders(headers, offset),
            "application/octet-stream",
            file,
            offset,
            total - offset,
            null,
            progress,
            (w) -> progress.onBytes(UploadAdapters.pending(offset + w, total), total),
            null,
            "upload, finalize at " + offset,
            true
        );
        if (a.status != 200) throw TransferException.forStatus(a.status, "finalize");
        Status after = statusOf(a.header("X-Goog-Upload-Size-Received"), a.header("X-Goog-Upload-Status"));
        if (!after.isFinal) {
            throw new TransferException(
                TransferException.Reason.SIZE_MISMATCH,
                "finalize left the session open at " + after.received + " of " + total + " bytes",
                200,
                null
            );
        }
        progress.onBytes(total, total);
        return total;
    }

    /** The caller's headers with the command's own; the caller's never replace those. */
    static Map<String, String> uploadHeaders(Map<String, String> headers, long offset) {
        Map<String, String> out = new LinkedHashMap<>();
        if (headers != null) {
            for (Map.Entry<String, String> h : headers.entrySet()) {
                String k = h.getKey();
                if (
                    k.equalsIgnoreCase("X-Goog-Upload-Command") ||
                    k.equalsIgnoreCase("X-Goog-Upload-Offset") ||
                    k.equalsIgnoreCase("Content-Type")
                ) continue;
                out.put(k, h.getValue());
            }
        }
        out.put("X-Goog-Upload-Command", "upload, finalize");
        out.put("X-Goog-Upload-Offset", String.valueOf(offset));
        return out;
    }

    /** Asks the session how many bytes it holds. */
    public static Status query(String url, Map<String, String> headers, Progress progress) throws TransferException {
        HttpURLConnection c = null;
        try {
            c = open(url, headers, progress);
            c.setRequestProperty("X-Goog-Upload-Command", "query");
            c.setFixedLengthStreamingMode(0);
            c.getOutputStream().close();
            int code = c.getResponseCode();
            if (code != 200) throw TransferException.forStatus(code, "query");
            Status s = statusOf(c.getHeaderField("X-Goog-Upload-Size-Received"), c.getHeaderField("X-Goog-Upload-Status"));
            if (s.received < 0) throw new TransferException(
                TransferException.Reason.UNKNOWN,
                "query answered without X-Goog-Upload-Size-Received"
            );
            return s;
        } catch (IOException e) {
            throw new TransferException(TransferException.Reason.NETWORK, "query: " + e, 0, e);
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static Status statusOf(String received, String status) {
        long n = -1;
        if (received != null) {
            try {
                n = Long.parseLong(received.trim());
            } catch (NumberFormatException ignored) {
                n = -1;
            }
        }
        return new Status(n, status != null && "final".equalsIgnoreCase(status.trim()));
    }

    static HttpURLConnection open(String url, Map<String, String> headers, Progress progress) throws IOException {
        HttpURLConnection c = (HttpURLConnection) Http.open(new URL(url), progress);
        c.setRequestMethod("POST");
        c.setInstanceFollowRedirects(false);
        c.setDoOutput(true);
        c.setUseCaches(false);
        c.setConnectTimeout(30_000);
        c.setReadTimeout(120_000);
        if (headers != null) {
            for (Map.Entry<String, String> h : headers.entrySet()) c.setRequestProperty(h.getKey(), h.getValue());
        }
        return c;
    }
}
