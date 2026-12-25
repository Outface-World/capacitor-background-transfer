package io.github.sandman92.backgroundtransfer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A resumable upload session ({@code X-Goog-Upload-*}) on a raw socket that reads each request
 * body as it arrives, so a test can cut, stall, slow down or answer a request part-way through
 * its body, and choose how much of a cut request the session keeps. One request per connection.
 * With {@code retain} off it keeps only a byte count and a SHA-256 of what it holds, so a file
 * larger than the test's memory can go through it.
 */
final class ResumableServer implements AutoCloseable {

    private final ServerSocket socket;
    private final boolean retain;
    private final ByteArrayOutputStream kept = new ByteArrayOutputStream();
    private final MessageDigest digest;
    private long held;
    volatile boolean finalized;
    /** Every request: command, offset, body length, Authorization present. */
    final List<String> log = Collections.synchronizedList(new ArrayList<>());
    /** Body bytes read from every request, kept or not. */
    volatile long read;

    /** Answer the next N requests with {@link #failStatus} once their headers are in, before any body. */
    final AtomicInteger failCount = new AtomicInteger();
    volatile int failStatus;
    /** On the next N upload requests, close the connection after this many body bytes. */
    final AtomicInteger cutCount = new AtomicInteger();
    volatile long cutAfter;
    /** Of a cut request's bytes, keep at most this many (all that arrived by default, 0 for none). */
    volatile long keepOfCut = Long.MAX_VALUE;
    /** On the next N upload requests, stop reading after this many body bytes, leaving the connection open. */
    final AtomicInteger stallCount = new AtomicInteger();
    volatile long stallAfter;
    /** On the next N upload requests, answer {@link #earlyStatus} after this many body bytes, and close. */
    final AtomicInteger earlyCount = new AtomicInteger();
    volatile long earlyAfter;
    volatile int earlyStatus;
    /** On the next N upload requests, take the whole body and close without answering. */
    final AtomicInteger loseAnswerCount = new AtomicInteger();
    /** Take the body but leave the session active, and say so. */
    volatile boolean answerActive;
    /** Read the body at most this fast (0: as fast as it comes). */
    volatile long bytesPerSecond;

    ResumableServer(boolean retain) throws IOException {
        this.retain = retain;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        socket = new ServerSocket();
        // A small window, so a client writing faster than the server reads is held back soon.
        socket.setReceiveBufferSize(64 * 1024);
        socket.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        Thread t = new Thread(this::accept, "ResumableServer");
        t.setDaemon(true);
        t.start();
    }

    String url() {
        return "http://127.0.0.1:" + socket.getLocalPort() + "/upload";
    }

    synchronized long held() {
        return held;
    }

    synchronized byte[] bytes() {
        return kept.toByteArray();
    }

    /** The SHA-256 of what the session holds (only while nothing has been dropped from its end). */
    synchronized byte[] sha256() throws Exception {
        return ((MessageDigest) digest.clone()).digest();
    }

    /** Puts {@code data} in the session, as if an earlier request had sent it. */
    synchronized void hold(byte[] data) {
        keep(data, 0, data.length);
    }

    synchronized void finalizeNow() {
        finalized = true;
    }

    @Override
    public void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
            // Already closed.
        }
    }

    private void accept() {
        while (!socket.isClosed()) {
            try {
                Socket s = socket.accept();
                Thread t = new Thread(() -> serve(s), "ResumableServer request");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                return;
            }
        }
    }

    private static boolean takes(AtomicInteger counter) {
        return counter.get() > 0 && counter.getAndDecrement() > 0;
    }

    private synchronized void keep(byte[] b, int off, int n) {
        if (n <= 0) return;
        if (retain) kept.write(b, off, n);
        digest.update(b, off, n);
        held += n;
    }

    private void serve(Socket s) {
        try (Socket conn = s) {
            InputStream in = conn.getInputStream();
            OutputStream out = conn.getOutputStream();
            String requestLine = line(in);
            if (requestLine == null) return;
            Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            for (String h = line(in); h != null && !h.isEmpty(); h = line(in)) {
                int colon = h.indexOf(':');
                if (colon > 0) headers.put(h.substring(0, colon).trim(), h.substring(colon + 1).trim());
            }
            String command = String.valueOf(headers.get("X-Goog-Upload-Command"));
            String offset = headers.get("X-Goog-Upload-Offset");
            long length = Long.parseLong(headers.getOrDefault("Content-Length", "0"));
            log.add(command + " " + offset + " " + length + " auth=" + headers.containsKey("Authorization"));
            if (takes(failCount)) {
                answer(out, failStatus);
                return;
            }
            if (command.equals("query")) {
                answer(out, 200);
                return;
            }
            boolean fin = command.contains("finalize");
            synchronized (this) {
                if (finalized || offset == null || Long.parseLong(offset) != held) {
                    answer(out, 400);
                    return;
                }
            }
            long cut = takes(cutCount) ? cutAfter : -1;
            long stall = takes(stallCount) ? stallAfter : -1;
            long early = takes(earlyCount) ? earlyAfter : -1;
            if (early == 0) {
                // Before any of the body: in place of 100 Continue to a client that waits for it.
                answer(out, earlyStatus);
                return;
            }
            if ("100-continue".equalsIgnoreCase(headers.get("Expect"))) {
                out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
            }
            boolean lose = takes(loseAnswerCount);
            long keepLimit = cut >= 0 ? keepOfCut : Long.MAX_VALUE;
            long got = 0;
            long started = System.nanoTime();
            byte[] buf = new byte[16 * 1024];
            while (got < length) {
                if (cut >= 0 && got >= cut) return;
                if (early >= 0 && got >= early) {
                    // Answers now, then reads the rest of the body and drops it, as a server that
                    // refuses a request while it is still coming in and lets the client finish.
                    answer(out, earlyStatus);
                    while (got < length) {
                        int n = in.read(buf, 0, (int) Math.min(buf.length, length - got));
                        if (n < 0) return;
                        read += n;
                        got += n;
                    }
                    return;
                }
                if (stall >= 0 && got >= stall) {
                    // Reads nothing more and keeps the connection open until the server closes.
                    while (!socket.isClosed()) Thread.sleep(50);
                    return;
                }
                long want = Math.min(buf.length, length - got);
                if (cut >= 0) want = Math.min(want, cut - got);
                if (stall >= 0) want = Math.min(want, stall - got);
                if (early >= 0) want = Math.min(want, early - got);
                int n = in.read(buf, 0, (int) Math.max(1, want));
                if (n < 0) return;
                read += n;
                long room = Math.max(0, keepLimit - got);
                keep(buf, 0, (int) Math.min(n, room));
                got += n;
                if (bytesPerSecond > 0) {
                    long due = started + (got * 1_000_000_000L) / bytesPerSecond;
                    long wait = due - System.nanoTime();
                    if (wait > 0) Thread.sleep(wait / 1_000_000, (int) (wait % 1_000_000));
                }
            }
            if (lose) {
                if (fin) finalizeNow();
                return;
            }
            if (fin && !answerActive) finalizeNow();
            answer(out, 200);
        } catch (IOException | InterruptedException e) {
            // The client went away part-way: what arrived is kept, up to keepOfCut for a cut.
        }
    }

    private void answer(OutputStream out, int status) throws IOException {
        long size;
        boolean fin;
        synchronized (this) {
            size = held;
            fin = finalized;
        }
        String head =
            "HTTP/1.1 " +
            status +
            " " +
            (status == 200 ? "OK" : "Status") +
            "\r\n" +
            (status == 200
                ? "X-Goog-Upload-Size-Received: " + size + "\r\nX-Goog-Upload-Status: " + (fin ? "final" : "active") + "\r\n"
                : "") +
            (status / 100 == 3 ? "Location: /elsewhere\r\n" : "") +
            "Content-Length: 0\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') {
                int n = sb.length();
                if (n > 0 && sb.charAt(n - 1) == '\r') sb.setLength(n - 1);
                return sb.toString();
            }
            sb.append((char) c);
        }
        return sb.length() == 0 ? null : sb.toString();
    }
}
