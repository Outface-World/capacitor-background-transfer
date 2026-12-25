package io.github.sandman92.backgroundtransfer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeMap;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Stops during the requests of {@code put}, {@code s3-multipart} and {@code azure-blocks}: a part,
 * block or whole-file body is ended by a stop, and a commit body, held in memory and sent once
 * {@code committing} is saved, is never ended by one. The bodies held back are longer than the
 * sockets' buffers, so the write is under way when the stop comes.
 */
public class PartsStopsTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final int KIB = 1024;
    private static final int MIB = 1024 * KIB;
    private static final String[] STOPS = { TransferException.Reason.CANCELLED, TransferException.Reason.STOPPED_BY_SYSTEM };
    /** Several times the sockets' buffers on macOS and Linux, so the write blocks until the server reads. */
    private static final int BODY = 24 * MIB;
    private PartsServer server;

    @Before
    public void up() throws Exception {
        server = new PartsServer();
    }

    @After
    public void down() {
        server.close();
        Http.stallMillis = 60_000;
    }

    private void newServer() throws Exception {
        server.close();
        server = new PartsServer();
    }

    /** A test's {@link Progress}: a stop set from outside, or once the commit is marked sent. */
    static class Stopper implements Progress {

        volatile String stop;
        volatile long bytes = -1;
        /** Asked for once {@link #record} is saved with {@code committing}. */
        String onCommit;
        TransferRecord record;

        @Override
        public void onBytes(long bytes, long total) {
            this.bytes = bytes;
        }

        @Override
        public String stopReason() {
            return stop;
        }

        @Override
        public void saveState() {
            if (onCommit != null && record != null && record.committing) stop = onCommit;
        }
    }

    private File file(int size) throws Exception {
        return Bytes.write(tmp.getRoot(), "f" + size + ".bin", Bytes.pattern(size));
    }

    private TransferRecord record(String protocol, File f) {
        TransferRecord r = new TransferRecord();
        r.id = "t-" + protocol;
        r.direction = TransferRecord.UPLOAD;
        r.protocol = protocol;
        r.path = f.getPath();
        if (UploadAdapters.AZURE_BLOCKS.equals(protocol)) r.url = server.url("/blob?sig=s");
        else if (UploadAdapters.S3_MULTIPART.equals(protocol)) r.url = server.url("/complete");
        else r.url = server.url("/put");
        return r;
    }

    /** An S3 upload in {@code partSize} parts, none stored. */
    private TransferRecord s3(File f, long partSize) {
        TransferRecord r = record(UploadAdapters.S3_MULTIPART, f);
        r.partSize = partSize;
        int count = Parts.count(f.length(), partSize, true);
        for (int n = 1; n <= count; n++) r.partUrls.add(server.url("/part/" + n));
        return r;
    }

    /** An S3 upload of one part, already stored with an ETag of {@code etagLength} characters: its completion body is that long. */
    private TransferRecord s3WithLongCompletion(int etagLength) throws Exception {
        TransferRecord r = s3(file(1000), 1000);
        char[] tag = new char[etagLength];
        Arrays.fill(tag, 'e');
        r.parts.put(1, new String(tag));
        return r;
    }

    /** An Azure upload in {@code blockSize} blocks, none stored. */
    private TransferRecord azure(File f, long blockSize) {
        TransferRecord r = record(UploadAdapters.AZURE_BLOCKS, f);
        r.blockSize = blockSize;
        return r;
    }

    /** An Azure upload of 50,000 one-byte blocks, every one stored: its block list body is about 2.4 MB. */
    private TransferRecord azureWithLongBlockList() throws Exception {
        int count = UploadOptionsCheck.AZURE_MAX_BLOCKS;
        TransferRecord r = azure(file(count), 1);
        List<String> ids = PartsXml.blockIds(r.id, count, 1, count);
        r.parts = new TreeMap<>();
        for (int n = 1; n <= count; n++) r.parts.put(n, ids.get(n - 1));
        return r;
    }

    private static UploadAdapter adapter(TransferRecord r, int retries) throws Exception {
        return UploadAdapters.forProtocol(r.protocol, retries, 1);
    }

    /** Runs {@code r} on another thread; the result or the failure lands in {@code out}. */
    private Thread start(TransferRecord r, Progress p, Object[] out) {
        Thread t = new Thread(() -> {
            try {
                out[0] = adapter(r, 0).run(r, p);
            } catch (Exception e) {
                out[0] = e;
            }
        });
        t.start();
        return t;
    }

    private void waitUntil(String what, java.util.function.BooleanSupplier done) throws InterruptedException {
        long until = System.currentTimeMillis() + 20_000;
        while (!done.getAsBoolean()) {
            if (System.currentTimeMillis() > until) throw new AssertionError("waited for " + what + "; server: " + server.log);
            Thread.sleep(10);
        }
    }

    // ---- A commit body: the S3 completion or the Azure block list ----

    @Test
    public void anInMemoryBodyHeldBackGoesOnThroughAStop() throws Exception {
        byte[] body = new byte[BODY];
        for (String reason : STOPS) {
            newServer();
            server.holdMillis = 300;
            Stopper p = new Stopper();
            Http.Answer a = Http.send(
                "PUT",
                server.url("/blob?sig=s&comp=blocklist"),
                null,
                "application/xml",
                null,
                0,
                0,
                body,
                p,
                null,
                () -> p.stop = reason,
                "commit"
            );
            assertEquals(reason, 201, a.status);
            assertTrue(reason, server.committed);
            assertEquals(reason, Arrays.asList("commit " + body.length), server.whole);
        }
    }

    /** {@code r}'s commit, held back 300 ms, with a stop asked for the moment {@code committing} is saved. */
    private void aStopDuringALongCommitBody(TransferRecord r, String reason) throws Exception {
        server.holdMillis = 300;
        Stopper p = new Stopper();
        p.record = r;
        p.onCommit = reason;
        long total = new File(r.path).length();
        assertEquals(reason, total, adapter(r, 0).run(r, p));
        assertEquals("the stop came during the commit", reason, p.stop);
        assertTrue(reason, server.committed);
        assertEquals(reason, 1, server.of("commit").size());
        assertEquals("no part or block sent: " + server.log, 1, server.whole.size());
    }

    @Test
    public void aCancelDuringALongCommitBodyLetsTheCommitFinish() throws Exception {
        aStopDuringALongCommitBody(s3WithLongCompletion(8 * MIB), TransferException.Reason.CANCELLED);
        newServer();
        aStopDuringALongCommitBody(azureWithLongBlockList(), TransferException.Reason.CANCELLED);
    }

    @Test
    public void aSystemStopDuringALongCommitBodyLetsTheCommitFinish() throws Exception {
        aStopDuringALongCommitBody(s3WithLongCompletion(8 * MIB), TransferException.Reason.STOPPED_BY_SYSTEM);
        newServer();
        aStopDuringALongCommitBody(azureWithLongBlockList(), TransferException.Reason.STOPPED_BY_SYSTEM);
    }

    @Test
    public void aStopBeforeTheCommitLeavesItUnsent() throws Exception {
        for (String reason : STOPS) {
            newServer();
            TransferRecord r = azure(file(2 * MIB), MIB);
            List<String> ids = PartsXml.blockIds(r.id, 2 * MIB, MIB, 2);
            r.parts.put(1, ids.get(0));
            r.parts.put(2, ids.get(1));
            Bytes.Recorder p = new Bytes.Recorder();
            // Asked at the report of the blocks stored, before the commit's own stop check.
            p.stopAt = 2 * MIB - 1;
            p.stopWith = reason;
            UploaderTest.expect(reason, () -> adapter(r, 0).run(r, p));
            assertFalse(reason, r.committing);
            assertEquals(reason + ": " + server.log, Arrays.asList("list 0"), server.log);
            assertEquals(2 * MIB, adapter(r, 0).run(r, new Bytes.Recorder()));
            assertTrue(reason, server.committed);
            assertEquals(reason, Arrays.asList("list 0", "list 0", "commit "), trim(server.log));
        }
    }

    /** The log with the commit's length left off (it depends on the block ids). */
    private static List<String> trim(List<String> log) {
        List<String> out = new ArrayList<>();
        synchronized (log) {
            for (String l : log) out.add(l.startsWith("commit ") ? "commit " : l);
        }
        return out;
    }

    @Test
    public void aStalledInMemoryBodyEndsAsADroppedConnection() throws Exception {
        Http.stallMillis = 1000;
        server.stallCount.set(1);
        server.stallAfter = MIB;
        Stopper p = new Stopper();
        long start = System.currentTimeMillis();
        UploaderTest.expect(TransferException.Reason.NETWORK, () ->
            Http.send("POST", server.url("/complete"), null, "application/xml", null, 0, 0, new byte[BODY], p, null, null, "complete")
        );
        long took = System.currentTimeMillis() - start;
        assertTrue("ended after " + took + " ms", took >= 1000 && took < 10_000);
        assertFalse(server.committed);
    }

    @Test
    public void aStalledCommitEndsAsADroppedConnectionAndTheNextRunIsSessionClosed() throws Exception {
        Http.stallMillis = 1000;
        server.stallCount.set(1);
        server.stallAfter = MIB;
        TransferRecord r = s3WithLongCompletion(BODY);
        long start = System.currentTimeMillis();
        UploaderTest.expect(TransferException.Reason.NETWORK, () -> adapter(r, 0).run(r, new Stopper()));
        long took = System.currentTimeMillis() - start;
        assertTrue("ended after " + took + " ms", took >= 1000 && took < 10_000);
        assertTrue("the commit may have landed", r.committing);
        assertFalse(server.committed);
        UploaderTest.expect(TransferException.Reason.SESSION_CLOSED, () -> adapter(r, 0).run(r, new Stopper()));
        assertEquals("nothing sent again: " + server.log, 1, server.log.size());
    }

    // ---- A request with no body ----

    @Test
    public void aStopWhileTheBlockListIsAwaitedIsReportedOnceItIsAnswered() throws Exception {
        for (String reason : STOPS) {
            newServer();
            server.slowOnly = "list";
            server.holdMillis = 500;
            TransferRecord r = azure(file(2 * MIB), MIB);
            Stopper p = new Stopper();
            Object[] out = new Object[1];
            long started = System.currentTimeMillis();
            Thread t = start(r, p, out);
            waitUntil("the block list asked for", () -> !server.log.isEmpty());
            p.stop = reason;
            t.join(10_000);
            long took = System.currentTimeMillis() - started;
            assertTrue(reason + ": " + out[0], out[0] instanceof TransferException);
            assertEquals(reason, reason, ((TransferException) out[0]).reason);
            assertTrue(reason + ": ended " + took + " ms in, before the answer", took >= 500);
            assertEquals(reason, Arrays.asList("list 0"), server.log);
        }
    }

    // ---- A part, block or whole-file body ----

    @Test
    public void aStopDuringAPartBlockOrPutEndsItWithinTwoSeconds() throws Exception {
        for (String reason : STOPS) {
            for (String protocol : Arrays.asList(UploadAdapters.PUT, UploadAdapters.S3_MULTIPART, UploadAdapters.AZURE_BLOCKS)) {
                String what = protocol + ", " + reason;
                newServer();
                server.bytesPerSecond = 128 * KIB; // 1 Mbit/s
                File f = file(8 * MIB);
                TransferRecord r = UploadAdapters.S3_MULTIPART.equals(protocol)
                    ? s3(f, 8 * MIB)
                    : UploadAdapters.AZURE_BLOCKS.equals(protocol)
                      ? azure(f, 8 * MIB)
                      : record(protocol, f);
                Stopper p = new Stopper();
                Object[] out = new Object[1];
                Thread t = start(r, p, out);
                waitUntil("256 KiB read", () -> server.read >= 256 * KIB);
                long asked = System.currentTimeMillis();
                p.stop = reason;
                t.join(10_000);
                long took = System.currentTimeMillis() - asked;
                assertTrue(what + ": " + out[0], out[0] instanceof TransferException);
                assertEquals(what, reason, ((TransferException) out[0]).reason);
                assertTrue(what + " ended " + took + " ms after the stop", took < 2000);
                assertTrue(what + ": nothing arrived whole: " + server.whole, server.whole.isEmpty());
                assertFalse(what, server.committed);
                if (UploadAdapters.PUT.equals(protocol)) {
                    server.bytesPerSecond = 0;
                    assertEquals(what, f.length(), adapter(r, 0).run(r, new Stopper()));
                    assertEquals(what + ": sent again from the first byte", Arrays.asList("put " + f.length()), server.whole);
                }
            }
        }
    }

    @Test
    public void aStopWhileAPutsLastPieceIsReportedEndsAsTheAnswerSays() throws Exception {
        for (String reason : STOPS) {
            newServer();
            File f = file(256 * KIB);
            TransferRecord r = record(UploadAdapters.PUT, f);
            long last = f.length() - 1;
            // The report after the last piece is written takes 300 ms (a slow save), with a stop asked at its start.
            Stopper p = new Stopper() {
                @Override
                public void onBytes(long bytes, long total) {
                    super.onBytes(bytes, total);
                    if (bytes == last && stop == null) {
                        stop = reason;
                        try {
                            Thread.sleep(300);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            };
            assertEquals(reason, f.length(), adapter(r, 0).run(r, p));
            assertEquals("the stop came during the request", reason, p.stop);
            assertEquals(reason, Arrays.asList("put " + f.length()), server.whole);
        }
    }

    @Test
    public void aSystemStopDuringAPartOrBlockResumesFromWhatIsStored() throws Exception {
        for (String protocol : Arrays.asList(UploadAdapters.S3_MULTIPART, UploadAdapters.AZURE_BLOCKS)) {
            newServer();
            boolean s3 = UploadAdapters.S3_MULTIPART.equals(protocol);
            // Three parts or blocks: 8 MiB, 8 MiB at 1 Mbit/s, 1000 bytes.
            File f = file(16 * MIB + 1000);
            TransferRecord r = s3 ? s3(f, 8 * MIB) : azure(f, 8 * MIB);
            String second = s3 ? "part2" : "block2";
            server.slowOnly = second;
            server.bytesPerSecond = 128 * KIB;
            Stopper p = new Stopper();
            Object[] out = new Object[1];
            Thread t = start(r, p, out);
            waitUntil("256 KiB of the second", () -> server.read >= 8 * MIB + 256 * KIB);
            long asked = System.currentTimeMillis();
            p.stop = TransferException.Reason.STOPPED_BY_SYSTEM;
            t.join(10_000);
            long took = System.currentTimeMillis() - asked;
            assertTrue(protocol + ": " + out[0], out[0] instanceof TransferException);
            assertEquals(protocol, TransferException.Reason.STOPPED_BY_SYSTEM, ((TransferException) out[0]).reason);
            assertTrue(protocol + " ended " + took + " ms after the stop", took < 2000);
            assertEquals(protocol, Arrays.asList(1), new ArrayList<>(r.parts.keySet()));
            server.slowOnly = null;
            server.bytesPerSecond = 0;
            assertEquals(f.length(), adapter(r, 0).run(r, new Stopper()));
            assertTrue(protocol, server.committed);
            String first = s3 ? "part1" : "block1";
            String third = s3 ? "part3" : "block3";
            assertEquals(protocol + ": " + server.log, 1, server.of(first).size());
            assertEquals(protocol + ": " + server.log, 2, server.of(second).size());
            assertEquals(protocol + ": " + server.log, 1, server.of(third).size());
        }
    }

    @Test
    public void aStopWhileABlocksLastPieceIsReportedKeepsTheBlock() throws Exception {
        long block = 256 * KIB;
        TransferRecord r = azure(file((int) (3 * block)), block);
        // The report after block 2's last piece is written takes 300 ms (a slow save), with a stop asked at its start.
        Progress p = new Progress() {
            volatile String stop;

            @Override
            public void onBytes(long bytes, long total) {
                if (bytes == 2 * block && stop == null) {
                    stop = TransferException.Reason.CANCELLED;
                    try {
                        Thread.sleep(300);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }

            @Override
            public String stopReason() {
                return stop;
            }
        };
        UploaderTest.expect(TransferException.Reason.CANCELLED, () -> adapter(r, 0).run(r, p));
        assertEquals("block 2 was answered and kept", Arrays.asList(1, 2), new ArrayList<>(r.parts.keySet()));
        assertEquals("nothing after block 2: " + server.log, Arrays.asList("list 0", "block1 262144", "block2 262144"), server.log);
    }
}
