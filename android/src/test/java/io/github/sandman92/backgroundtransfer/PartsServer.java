package io.github.sandman92.backgroundtransfer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A stand-in for the servers of the {@code put}, {@code s3-multipart} and {@code azure-blocks}
 * protocols on a raw socket that reads each request body as it arrives, so a test can hold back,
 * slow down or stall a part, a block or a commit. Paths: {@code /put}, {@code /part/<n>} and
 * {@code /complete} (S3), {@code /blob?sig=s} with {@code comp=block}, {@code comp=blocklist}
 * (Azure; the block list can't be read, as with a SAS without {@code r}). One request per
 * connection.
 */
final class PartsServer implements AutoCloseable {

    private final ServerSocket socket;
    /** Every request as it starts: kind and body length ({@code block2 262144}, {@code part1 5242880}, {@code commit 2450071}). */
    final List<String> log = Collections.synchronizedList(new ArrayList<>());
    /** Every request whose body arrived whole, as in {@link #log}. */
    final List<String> whole = Collections.synchronizedList(new ArrayList<>());
    /** Body bytes read from every request. */
    volatile long read;
    /** Set once a commit's whole body has arrived. */
    volatile boolean committed;
    /** Wait this long before reading each body, and before answering the block list when {@link #slowOnly} is {@code list}. */
    volatile long holdMillis;
    /** Read each body at most this fast (0: as fast as it comes). */
    volatile long bytesPerSecond;
    /** Hold back and slow down only the requests of this kind (null: all). */
    volatile String slowOnly;
    /** On the next N requests with a body, stop reading after {@link #stallAfter} bytes and leave the connection open. */
    final AtomicInteger stallCount = new AtomicInteger();
    volatile long stallAfter;

    static {
        // The JVM's HttpURLConnection resends a POST once when the connection drops; Android's doesn't. Match Android.
        System.setProperty("sun.net.http.retryPost", "false");
    }

    PartsServer() throws IOException {
        socket = new ServerSocket();
        // A small window, so a client writing faster than the server reads is held back soon.
        socket.setReceiveBufferSize(64 * 1024);
        socket.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        Thread t = new Thread(this::accept, "PartsServer");
        t.setDaemon(true);
        t.start();
    }

    String url(String path) {
        return "http://127.0.0.1:" + socket.getLocalPort() + path;
    }

    /** The log entries of {@code kind}. */
    List<String> of(String kind) {
        List<String> out = new ArrayList<>();
        synchronized (log) {
            for (String l : log) if (l.startsWith(kind + " ")) out.add(l);
        }
        return out;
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
                Thread t = new Thread(() -> serve(s), "PartsServer request");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                return;
            }
        }
    }

    private static String kindOf(String method, String target) {
        if (target.contains("comp=blocklist")) return method.equals("GET") ? "list" : "commit";
        if (target.contains("comp=block&blockid=")) {
            String id = java.net.URLDecoder.decode(target.substring(target.indexOf("blockid=") + 8), StandardCharsets.UTF_8);
            String raw = new String(java.util.Base64.getDecoder().decode(id), StandardCharsets.US_ASCII);
            return "block" + Integer.parseInt(raw.substring(raw.length() - 6));
        }
        if (target.startsWith("/complete")) return "commit";
        if (target.startsWith("/part/")) return "part" + target.substring("/part/".length());
        return "put";
    }

    private void serve(Socket s) {
        try (Socket conn = s) {
            InputStream in = conn.getInputStream();
            OutputStream out = conn.getOutputStream();
            String requestLine = line(in);
            if (requestLine == null) return;
            String[] parts = requestLine.split(" ");
            String kind = kindOf(parts[0], parts[1]);
            Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            for (String h = line(in); h != null && !h.isEmpty(); h = line(in)) {
                int colon = h.indexOf(':');
                if (colon > 0) headers.put(h.substring(0, colon).trim(), h.substring(colon + 1).trim());
            }
            long length = Long.parseLong(headers.getOrDefault("Content-Length", "0"));
            String entry = kind + " " + length;
            log.add(entry);
            String slow = slowOnly;
            boolean held = slow == null || slow.equals(kind);
            if (kind.equals("list")) {
                if (slow != null && held && holdMillis > 0) Thread.sleep(holdMillis);
                answer(out, 403, "", "");
                return;
            }
            if ("100-continue".equalsIgnoreCase(headers.get("Expect"))) {
                out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
            }
            long stall = length > 0 && stallCount.get() > 0 && stallCount.getAndDecrement() > 0 ? stallAfter : -1;
            if (held && holdMillis > 0) Thread.sleep(holdMillis);
            long got = 0;
            long started = System.nanoTime();
            byte[] buf = new byte[16 * 1024];
            while (got < length) {
                if (stall >= 0 && got >= stall) {
                    // Reads nothing more and keeps the connection open until the server closes.
                    while (!socket.isClosed()) Thread.sleep(50);
                    return;
                }
                long want = Math.min(buf.length, length - got);
                if (stall >= 0) want = Math.min(want, stall - got);
                int n = in.read(buf, 0, (int) Math.max(1, want));
                if (n < 0) return;
                read += n;
                got += n;
                if (held && bytesPerSecond > 0) {
                    long due = started + (got * 1_000_000_000L) / bytesPerSecond;
                    long wait = due - System.nanoTime();
                    if (wait > 0) Thread.sleep(wait / 1_000_000, (int) (wait % 1_000_000));
                }
            }
            whole.add(entry);
            if (kind.equals("commit")) {
                committed = true;
                if (parts[0].equals("POST")) {
                    answer(out, 200, "", "<CompleteMultipartUploadResult><Key>k</Key></CompleteMultipartUploadResult>");
                } else {
                    answer(out, 201, "", "");
                }
            } else if (kind.startsWith("block")) {
                answer(out, 201, "", "");
            } else {
                answer(out, 200, "ETag: \"" + kind + "\"\r\n", "");
            }
        } catch (IOException | InterruptedException e) {
            // The client went away part-way.
        }
    }

    private static void answer(OutputStream out, int status, String headers, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + status + " Status\r\n" + headers + "Content-Length: " + b.length + "\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(b);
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
