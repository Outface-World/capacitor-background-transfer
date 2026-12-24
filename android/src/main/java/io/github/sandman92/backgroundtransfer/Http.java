package io.github.sandman92.backgroundtransfer;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** One request of an upload in parts, with its body read from the file in place or from memory. */
final class Http {

    /** Bytes written per piece, between progress reports and stop checks. */
    static final int PIECE = 64 * 1024;
    private static final int MAX_BODY = 64 * 1024;
    /**
     * A body write that makes no headway this long ends the request (as a dropped connection).
     * Headway is seen per 64 KiB piece, so only links slower than about 1 KiB/s are taken as stalled.
     * Lowered by the tests.
     */
    static volatile long stallMillis = 60_000;
    private static final java.util.concurrent.ScheduledExecutorService WATCHDOG =
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor((r) -> {
            Thread t = new Thread(r, "BackgroundTransfer write watchdog");
            t.setDaemon(true);
            return t;
        });
    private static final boolean ON_ANDROID = String.valueOf(System.getProperty("java.vm.vendor")).contains("Android");

    private Http() {}

    /** The answer: status, headers, and up to 64 KiB of body. */
    static final class Answer {

        final int status;
        final String etag;
        final String body;
        private final Map<String, List<String>> headers;

        Answer(int status, Map<String, List<String>> headers, String body) {
            this.status = status;
            this.headers = headers != null ? headers : Collections.emptyMap();
            this.etag = header("ETag");
            this.body = body;
        }

        /** The first value of the header {@code name}, whatever its case, or null. */
        String header(String name) {
            for (Map.Entry<String, List<String>> h : headers.entrySet()) {
                if (h.getKey() != null && h.getKey().equalsIgnoreCase(name) && !h.getValue().isEmpty()) return h.getValue().get(0);
            }
            return null;
        }
    }

    /** Told after the connection is open and before the body is written (the commit marks itself sent). */
    interface Sending {
        void now() throws TransferException;
    }

    /** Reports body bytes written as they go: {@code written} of this request. */
    interface Written {
        void bytes(long written);
    }

    /**
     * Sends {@code method url} with {@code length} bytes of {@code file} from {@code offset} (or
     * {@code body} when it isn't null). A stop {@code progress} asks for ends the body with its own
     * reason. An I/O error is {@code network}, with {@code what} in the message.
     */
    static Answer send(
        String method,
        String url,
        Map<String, String> headers,
        String contentType,
        File file,
        long offset,
        long length,
        byte[] body,
        Progress progress,
        Written written,
        Sending sending,
        String what
    ) throws TransferException {
        return send(method, url, headers, contentType, file, offset, length, body, progress, written, sending, what, false);
    }

    /**
     * As above. With {@code resumable} (a {@code firebase-resumable} {@code upload, finalize}), a
     * 5xx the server sends while the body is still going is returned as its answer too, not only a
     * 4xx, and a stop also ends the wait for the answer once the body is written.
     */
    static Answer send(
        String method,
        String url,
        Map<String, String> headers,
        String contentType,
        File file,
        long offset,
        long length,
        byte[] body,
        Progress progress,
        Written written,
        Sending sending,
        String what,
        boolean resumable
    ) throws TransferException {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod(method);
            c.setInstanceFollowRedirects(false);
            c.setUseCaches(false);
            c.setConnectTimeout(30_000);
            c.setReadTimeout(120_000);
            boolean hasType = false;
            if (headers != null) {
                for (Map.Entry<String, String> h : headers.entrySet()) {
                    c.setRequestProperty(h.getKey(), h.getValue());
                    if (h.getKey().equalsIgnoreCase("Content-Type")) hasType = true;
                }
            }
            long size = body != null ? body.length : length;
            boolean sendsBody = body != null || file != null;
            if (sendsBody) {
                c.setDoOutput(true);
                if (!hasType && contentType != null) c.setRequestProperty("Content-Type", contentType);
                c.setFixedLengthStreamingMode(size);
                // A server that will refuse the request (an expired URL) says so before the body goes.
                // The JDK's client needs this to read such an answer; Android's reads it anyway (earlyAnswer).
                if (file != null && length > 0 && !ON_ANDROID) c.setRequestProperty("Expect", "100-continue");
            }
            c.connect();
            if (sending != null) sending.now();
            if (sendsBody) {
                Watch watch = new Watch(c, progress, stallMillis);
                java.util.concurrent.ScheduledFuture<?> task = WATCHDOG.scheduleWithFixedDelay(
                    watch,
                    watch.every,
                    watch.every,
                    java.util.concurrent.TimeUnit.MILLISECONDS
                );
                Written seen = (w) -> {
                    watch.lastWrite = System.currentTimeMillis();
                    if (written != null) written.bytes(w);
                };
                try {
                    try (OutputStream out = c.getOutputStream()) {
                        if (body != null) {
                            out.write(body);
                        } else {
                            writeRange(file, offset, length, out, progress, seen);
                        }
                    } catch (IOException e) {
                        String stop = watch.end();
                        if (stop != null) throw new TransferException(stop, "stopped: " + stop);
                        // A server that refuses a request (an expired URL, a bad signature) may answer
                        // before the body is in and close the connection: read that answer if it came.
                        Answer early = earlyAnswer(c, resumable);
                        if (early != null) return early;
                        throw e;
                    }
                    // Only a firebase-resumable request is stopped while its answer is awaited (its last bytes
                    // can take seconds to leave the send buffer): the next run asks the session what it holds.
                    // Another protocol's commit, once sent, is settled only by its answer.
                    if (!resumable) {
                        String stop = watch.end();
                        if (stop != null) throw new TransferException(stop, "stopped: " + stop);
                    }
                    watch.answering();
                    int status = c.getResponseCode();
                    return new Answer(status, c.getHeaderFields(), readBody(c, status));
                } catch (IOException e) {
                    String stop = watch.end();
                    if (stop != null) throw new TransferException(stop, "stopped: " + stop);
                    throw e;
                } finally {
                    watch.end();
                    task.cancel(false);
                }
            }
            int status = c.getResponseCode();
            return new Answer(status, c.getHeaderFields(), readBody(c, status));
        } catch (IOException e) {
            throw new TransferException(TransferException.Reason.NETWORK, what + ": " + e, 0, e);
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /**
     * Ends a request body from outside, by closing the connection: a write has no timeout of its
     * own, and one blocked on a full send buffer can wait seconds on a slow link. It ends the body
     * when a stop is asked for, or when no piece has gone for the stall limit, and once the body is
     * written, on a stop only.
     */
    private static final class Watch implements Runnable {

        /** How often a stop is looked for while the body goes. */
        private static final long STOP_EVERY_MILLIS = 100;
        private final HttpURLConnection conn;
        private final Progress progress;
        private final long stall;
        final long every;
        volatile long lastWrite = System.currentTimeMillis();
        private String stopped;
        private boolean over;
        private boolean answering;

        Watch(HttpURLConnection conn, Progress progress, long stall) {
            this.conn = conn;
            this.progress = progress;
            this.stall = stall;
            long check = Math.max(10, Math.min(5000, stall / 4));
            this.every = progress != null ? Math.min(check, STOP_EVERY_MILLIS) : check;
        }

        @Override
        public synchronized void run() {
            if (over) return;
            String reason = progress != null ? progress.stopReason() : null;
            if (reason != null) stopped = reason;
            else if (answering || System.currentTimeMillis() - lastWrite <= stall) return;
            over = true;
            conn.disconnect();
        }

        /** The body is written: from here on only a stop closes the connection. */
        synchronized void answering() {
            answering = true;
        }

        /** Ends the watch, so it closes nothing from here on; returns the stop it closed the connection for, or null. */
        synchronized String end() {
            over = true;
            return stopped;
        }
    }

    private static void writeRange(File file, long offset, long length, OutputStream out, Progress progress, Written written)
        throws IOException, TransferException {
        byte[] buffer = new byte[(int) Math.min(PIECE, Math.max(length, 1))];
        RandomAccessFile in;
        try {
            in = new RandomAccessFile(file, "r");
        } catch (IOException e) {
            throw new TransferException(TransferException.Reason.FILE_MISSING, "opening the file: " + e.getMessage(), 0, e);
        }
        try {
            in.seek(offset);
            long sent = 0;
            while (sent < length) {
                Pause.check(progress);
                int n = (int) Math.min(buffer.length, length - sent);
                try {
                    in.readFully(buffer, 0, n);
                } catch (IOException e) {
                    throw new TransferException(
                        file.isFile() ? TransferException.Reason.UNKNOWN : TransferException.Reason.FILE_MISSING,
                        "reading the file: " + e.getMessage(),
                        0,
                        e
                    );
                }
                out.write(buffer, 0, n);
                sent += n;
                if (written != null) written.bytes(sent);
            }
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
                // Read only.
            }
        }
    }

    /** A refusal (4xx, and 5xx with {@code with5xx}) the server sent while the body was still going, or null. */
    private static Answer earlyAnswer(HttpURLConnection c, boolean with5xx) {
        try {
            int status = c.getResponseCode();
            if (status < 400 || status >= (with5xx ? 600 : 500)) return null;
            String body;
            try {
                body = readBody(c, status);
            } catch (IOException e) {
                body = "";
            }
            return new Answer(status, c.getHeaderFields(), body);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** The body; an answer cut off part-way is an I/O error, as a lost answer. */
    private static String readBody(HttpURLConnection c, int status) throws IOException {
        try (InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream()) {
            if (in == null) return "";
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (b.size() < MAX_BODY) b.write(buf, 0, n);
            }
            return new String(b.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /**
     * Whether {@code next} has the same origin as {@code from}: scheme, host and port. A redirect
     * elsewhere isn't followed, so the caller's headers only ever reach the host it named.
     */
    static boolean sameOrigin(URL from, URL next) {
        if (!from.getProtocol().equalsIgnoreCase(next.getProtocol())) return false;
        if (from.getHost() == null || !from.getHost().equalsIgnoreCase(next.getHost())) return false;
        int a = from.getPort() == -1 ? from.getDefaultPort() : from.getPort();
        int b = next.getPort() == -1 ? next.getDefaultPort() : next.getPort();
        return a == b;
    }

    /** Whether {@code status} is a redirect with a {@code Location} to follow. */
    static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    /** {@code url} with {@code extra} added to its query. */
    static String withQuery(String url, String extra) {
        int hash = url.indexOf('#');
        String base = hash >= 0 ? url.substring(0, hash) : url;
        return base + (base.contains("?") ? "&" : "?") + extra;
    }
}
